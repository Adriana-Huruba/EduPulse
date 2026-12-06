package com.edupulse.ingeststatic.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.edupulse.ingeststatic.TestPdfFactory;
import com.edupulse.ingeststatic.chunking.StructureAwareChunker;
import com.edupulse.ingeststatic.config.IngestProperties;
import com.edupulse.ingeststatic.exception.SourceNotFoundException;
import com.edupulse.ingeststatic.exception.StorageException;
import com.edupulse.ingeststatic.pdf.PdfTextExtractor;

/**
 * Automated tests for Story 1, Task 4 (Ingestion manifest and re-index support):
 * recording all required manifest fields, zero-drift reconciliation, drift detection,
 * full re-index with a different embedding model on a sample set, and rollback safety.
 */
class ManifestAndReindexTest {

    @TempDir
    Path tempDir;

    private TransactionalManifestFixture store;
    private PdfIngestionService service;

    @BeforeEach
    void setUp() {
        store = new TransactionalManifestFixture();
        IngestProperties properties = new IngestProperties(350, 60, tempDir.toString(), "nomic-embed-text", 5_000_000);
        service = new PdfIngestionService(
                new PdfTextExtractor(),
                new StructureAwareChunker(properties),
                store.vectorStore(),
                store.chunkRepository(),
                store.manifestRepository(),
                properties,
                new TransactionTemplate(store.transactionManager()));
    }

    @Test
    void manifestRecordsDocIdChecksumVersionTimestampEmbeddingModelAndChunkCount() throws Exception {
        byte[] pdfV1 = TestPdfFactory.tableDocument();
        byte[] pdfV2 = TestPdfFactory.twoColumnDocument();

        IngestionResult v1 = service.ingest("reports/benchmarks.pdf", pdfV1);
        ManifestEntry entryV1 = service.getManifestEntry(v1.docId());

        assertThat(entryV1.docId()).isEqualTo(v1.docId());
        assertThat(entryV1.source()).isEqualTo("reports/benchmarks.pdf");
        assertThat(entryV1.checksum()).isEqualTo(DocumentIdentity.sha256(pdfV1));
        assertThat(entryV1.version()).isEqualTo(1);
        assertThat(entryV1.timestamp()).isNotNull().isBeforeOrEqualTo(Instant.now());
        assertThat(entryV1.embeddingModel()).isEqualTo("nomic-embed-text");
        assertThat(entryV1.chunkCount()).isEqualTo(v1.chunks());

        // Update document -> manifest updates atomically
        IngestionResult v2 = service.ingest("reports/benchmarks.pdf", pdfV2);
        ManifestEntry entryV2 = service.getManifestEntry(v1.docId());
        assertThat(entryV2.version()).isEqualTo(2);
        assertThat(entryV2.checksum()).isEqualTo(DocumentIdentity.sha256(pdfV2));
        assertThat(entryV2.chunkCount()).isEqualTo(v2.chunks());
        assertThat(entryV2.embeddingModel()).isEqualTo("nomic-embed-text");
        assertThat(service.reconcileManifest().inSync()).isTrue();

        // Delete document -> manifest entry removed atomically, zero drift
        DeleteResult deleted = service.deleteByDocId(v1.docId());
        assertThat(deleted.status()).isEqualTo(DeleteStatus.DELETED);
        assertThatThrownBy(() -> service.getManifestEntry(v1.docId()))
                .isInstanceOf(SourceNotFoundException.class);
        ReconciliationReport afterDelete = service.reconcileManifest();
        assertThat(afterDelete.inSync()).isTrue();
        assertThat(afterDelete.driftCount()).isZero();
    }

    @Test
    void reconciliationReportsZeroDriftWhenInSyncAndDetectsMissingOrMismatchedEntries() throws Exception {
        writeSampleSet();
        BatchIngestionResult batch = service.ingestDirectory();
        assertThat(batch.ingested()).isEqualTo(3);

        ReconciliationReport clean = service.reconcileManifest();
        assertThat(clean.inSync()).isTrue();
        assertThat(clean.driftCount()).isZero();
        assertThat(clean.manifestCount()).isEqualTo(3);
        assertThat(clean.vectorStoreDocCount()).isEqualTo(3);

        // Drift 1: remove a document directly from vector_store while keeping its manifest row
        String docA = DocumentIdentity.docId("guide.pdf");
        store.removeVectorDocDirectly(docA);

        // Drift 2: insert a static chunk directly in vector_store with no manifest row
        String unrecordedDoc = DocumentIdentity.docId("rogue.pdf");
        store.putVectorDocDirectly(Document.builder()
                .id(DocumentIdentity.chunkId(unrecordedDoc, 1, 0))
                .text("rogue chunk")
                .metadata(Map.of(
                        ChunkMetadata.DOC_ID, unrecordedDoc,
                        ChunkMetadata.SOURCE, "rogue.pdf",
                        ChunkMetadata.VERSION, 1,
                        ChunkMetadata.CHECKSUM, "abc",
                        ChunkMetadata.EMBEDDING_MODEL, "nomic-embed-text",
                        ChunkMetadata.CHUNK_COUNT, 1,
                        ChunkMetadata.CHUNK_INDEX, 0,
                        ChunkMetadata.PAGE, 1,
                        ChunkMetadata.PAGE_END, 1))
                .build());

        // Drift 3: mutate manifest's embedding_model and chunk_count for tables.pdf
        String docB = DocumentIdentity.docId("tables.pdf");
        ManifestEntry origB = service.getManifestEntry(docB);
        store.putManifestDirectly(new ManifestEntry(
                origB.docId(), origB.source(), origB.checksum(), origB.version(),
                origB.timestamp(), "outdated-model", origB.chunkCount() + 5));

        ReconciliationReport drifted = service.reconcileManifest();
        assertThat(drifted.inSync()).isFalse();
        assertThat(drifted.missingInVectorStore()).containsExactly(docA);
        assertThat(drifted.missingInManifest()).containsExactly(unrecordedDoc);
        assertThat(drifted.mismatchedEntries())
                .extracting(ReconciliationReport.DriftDetail::field)
                .contains("chunk_count", "embedding_model");
        assertThat(drifted.driftCount()).isEqualTo(4);
    }

    @Test
    void fullReindexWithDifferentEmbeddingModelWorksOnSampleSetWithZeroDrift() throws Exception {
        writeSampleSet();

        BatchIngestionResult initial = service.ingestDirectory();
        assertThat(initial.ingested()).isEqualTo(3);
        assertThat(service.listManifest())
                .hasSize(3)
                .allSatisfy(m -> {
                    assertThat(m.version()).isEqualTo(1);
                    assertThat(m.embeddingModel()).isEqualTo("nomic-embed-text");
                });

        // Full re-index with a different embedding model
        ReindexResult reindex = service.reindexDirectory("mxbai-embed-large");

        assertThat(reindex.total()).isEqualTo(3);
        assertThat(reindex.reindexed()).isEqualTo(3);
        assertThat(reindex.failed()).isZero();
        assertThat(reindex.embeddingModel()).isEqualTo("mxbai-embed-large");
        assertThat(reindex.reconciled()).isTrue();
        assertThat(reindex.driftCount()).isZero();

        // Verify every manifest entry and every stored vector chunk now carries the new model & version 2
        List<ManifestEntry> manifestAfter = service.listManifest();
        assertThat(manifestAfter).hasSize(3).allSatisfy(entry -> {
            assertThat(entry.version()).isEqualTo(2);
            assertThat(entry.embeddingModel()).isEqualTo("mxbai-embed-large");
            List<ChunkView> chunks = service.listChunks(entry.docId());
            assertThat(chunks).hasSize(entry.chunkCount());
            assertThat(chunks).allSatisfy(c -> {
                assertThat(c.version()).isEqualTo(2);
                assertThat(c.embeddingModel()).isEqualTo("mxbai-embed-large");
            });
        });

        ReconciliationReport report = service.reconcileManifest();
        assertThat(report.inSync()).isTrue();
        assertThat(report.driftCount()).isZero();
    }

    @Test
    void failureUpdatingManifestRollsBackBothVectorStoreAndManifest() throws Exception {
        byte[] pdf = TestPdfFactory.tableDocument();
        IngestionResult v1 = service.ingest("tables.pdf", pdf);
        ManifestEntry manifestBefore = service.getManifestEntry(v1.docId());

        store.failNextManifestUpsert("Simulated manifest DB failure");

        assertThatThrownBy(() -> service.ingest("tables.pdf", TestPdfFactory.twoColumnDocument()))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("Simulated manifest DB failure");

        assertThat(store.rollbackCount()).isEqualTo(1);
        assertThat(service.getManifestEntry(v1.docId())).isEqualTo(manifestBefore);
        assertThat(service.listChunks(v1.docId()))
                .hasSize(v1.chunks())
                .allSatisfy(c -> assertThat(c.version()).isEqualTo(1));
        assertThat(service.reconcileManifest().inSync()).isTrue();
    }

    @Test
    void reindexIsolatesCorruptFileAndReportsFailureWithoutBreakingValidDocuments() throws Exception {
        Files.write(tempDir.resolve("tables.pdf"), TestPdfFactory.tableDocument());
        Files.write(tempDir.resolve("corrupt.pdf"), "%PDF-1.7\nbroken".getBytes(StandardCharsets.US_ASCII));

        ReindexResult result = service.reindexDirectory("mxbai-embed-large");

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.reindexed()).isEqualTo(1);
        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.reconciled()).isTrue();
        assertThat(result.driftCount()).isZero();
        assertThat(service.listManifest()).hasSize(1);
        assertThat(service.listManifest().get(0).embeddingModel()).isEqualTo("mxbai-embed-large");
    }

    private void writeSampleSet() throws Exception {
        Files.write(tempDir.resolve("guide.pdf"), TestPdfFactory.multiPageDocument("Guide", List.of(
                List.of("1. Overview",
                        "EduPulse ingests PDFs, tracks an ingestion manifest, and supports full re-indexing."))));
        Files.write(tempDir.resolve("tables.pdf"), TestPdfFactory.tableDocument());
        Files.write(tempDir.resolve("two-column.pdf"), TestPdfFactory.twoColumnDocument());
    }

    private static final class TransactionalManifestFixture {

        private final Map<String, Document> committedVectors = new LinkedHashMap<>();
        private final Map<String, ManifestEntry> committedManifest = new LinkedHashMap<>();
        private Map<String, Document> stagedVectors;
        private Map<String, ManifestEntry> stagedManifest;
        private final AtomicInteger rollbacks = new AtomicInteger();
        private String failManifestMessage;

        VectorStore vectorStore() {
            return new VectorStore() {
                @Override
                public void add(List<Document> documents) {
                    Map<String, Document> target = activeVectors();
                    for (Document doc : documents) {
                        target.put(doc.getId(), doc);
                    }
                }

                @Override
                public void delete(List<String> idList) {
                    idList.forEach(activeVectors()::remove);
                }

                @Override
                public void delete(Filter.Expression filterExpression) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public List<Document> similaritySearch(SearchRequest request) {
                    return List.copyOf(committedVectors.values());
                }
            };
        }

        ChunkRepository chunkRepository() {
            return new ChunkRepository(new JdbcTemplate(), "public", "vector_store") {
                @Override
                public void lockDocument(String docId) {
                }

                @Override
                public Optional<StoredVersion> findLatestVersion(String docId) {
                    Map<String, Document> target = activeVectors();
                    List<Document> docs = target.values().stream()
                            .filter(d -> docId.equals(d.getMetadata().get(ChunkMetadata.DOC_ID)))
                            .toList();
                    if (docs.isEmpty()) {
                        return Optional.empty();
                    }
                    int maxVersion = docs.stream()
                            .mapToInt(d -> ((Number) d.getMetadata().get(ChunkMetadata.VERSION)).intValue())
                            .max()
                            .orElseThrow();
                    List<Document> latest = docs.stream()
                            .filter(d -> ((Number) d.getMetadata().get(ChunkMetadata.VERSION)).intValue() == maxVersion)
                            .toList();
                    String checksum = Objects.toString(latest.get(0).getMetadata().get(ChunkMetadata.CHECKSUM), null);
                    int expected = latest.stream()
                            .mapToInt(d -> ((Number) d.getMetadata().get(ChunkMetadata.CHUNK_COUNT)).intValue())
                            .max()
                            .orElse(0);
                    String model = Objects.toString(latest.get(0).getMetadata().get(ChunkMetadata.EMBEDDING_MODEL), null);
                    return Optional.of(new StoredVersion(maxVersion, checksum, latest.size(), expected, model));
                }

                @Override
                public int deleteOtherVersions(String docId, int keepVersion) {
                    Map<String, Document> target = activeVectors();
                    List<String> toRemove = target.entrySet().stream()
                            .filter(e -> docId.equals(e.getValue().getMetadata().get(ChunkMetadata.DOC_ID)))
                            .filter(e -> {
                                Object v = e.getValue().getMetadata().get(ChunkMetadata.VERSION);
                                return !(v instanceof Number n && n.intValue() == keepVersion);
                            })
                            .map(Map.Entry::getKey)
                            .toList();
                    toRemove.forEach(target::remove);
                    return toRemove.size();
                }

                @Override
                public int deleteByDocId(String docId) {
                    Map<String, Document> target = activeVectors();
                    List<String> toRemove = target.entrySet().stream()
                            .filter(e -> docId.equals(e.getValue().getMetadata().get(ChunkMetadata.DOC_ID)))
                            .map(Map.Entry::getKey)
                            .toList();
                    toRemove.forEach(target::remove);
                    return toRemove.size();
                }

                @Override
                public long countByDocId(String docId) {
                    return activeVectors().values().stream()
                            .filter(d -> docId.equals(d.getMetadata().get(ChunkMetadata.DOC_ID)))
                            .count();
                }

                @Override
                public OrphanCheckResult checkOrphanedVectors() {
                    return OrphanCheckResult.of(0, 0, 0);
                }

                @Override
                public List<VectorDocumentSummary> findStaticDocumentSummaries() {
                    Map<String, List<Document>> byDoc = new LinkedHashMap<>();
                    for (Document d : activeVectors().values()) {
                        Object docId = d.getMetadata().get(ChunkMetadata.DOC_ID);
                        Object isLatest = d.getMetadata().get("is_latest");
                        if (docId != null && !docId.toString().isBlank() && isLatest == null) {
                            byDoc.computeIfAbsent(docId.toString(), k -> new java.util.ArrayList<>()).add(d);
                        }
                    }
                    return byDoc.entrySet().stream()
                            .sorted(Map.Entry.comparingByKey())
                            .map(e -> {
                                Document first = e.getValue().get(0);
                                int maxVer = e.getValue().stream()
                                        .mapToInt(d -> ((Number) d.getMetadata().get(ChunkMetadata.VERSION)).intValue())
                                        .max().orElse(0);
                                return new VectorDocumentSummary(
                                        e.getKey(),
                                        Objects.toString(first.getMetadata().get(ChunkMetadata.SOURCE), null),
                                        Objects.toString(first.getMetadata().get(ChunkMetadata.CHECKSUM), null),
                                        maxVer,
                                        Objects.toString(first.getMetadata().get(ChunkMetadata.EMBEDDING_MODEL), null),
                                        e.getValue().size());
                            })
                            .toList();
                }

                @Override
                public List<ChunkView> findByDocId(String docId) {
                    return activeVectors().values().stream()
                            .filter(d -> docId.equals(d.getMetadata().get(ChunkMetadata.DOC_ID)))
                            .sorted(Comparator
                                    .comparingInt((Document d) -> ((Number) d.getMetadata().get(ChunkMetadata.VERSION)).intValue())
                                    .thenComparingInt(d -> ((Number) d.getMetadata().get(ChunkMetadata.CHUNK_INDEX)).intValue()))
                            .map(d -> new ChunkView(
                                    d.getId(),
                                    (String) d.getMetadata().get(ChunkMetadata.DOC_ID),
                                    ((Number) d.getMetadata().get(ChunkMetadata.VERSION)).intValue(),
                                    (String) d.getMetadata().get(ChunkMetadata.SOURCE),
                                    ((Number) d.getMetadata().get(ChunkMetadata.PAGE)).intValue(),
                                    ((Number) d.getMetadata().get(ChunkMetadata.PAGE_END)).intValue(),
                                    ((Number) d.getMetadata().get(ChunkMetadata.CHUNK_INDEX)).intValue(),
                                    (String) d.getMetadata().get(ChunkMetadata.SECTION),
                                    (String) d.getMetadata().get(ChunkMetadata.CHECKSUM),
                                    (String) d.getMetadata().get(ChunkMetadata.EMBEDDING_MODEL),
                                    d.getText() == null ? 0 : d.getText().length(),
                                    d.getText()))
                            .toList();
                }
            };
        }

        ManifestRepository manifestRepository() {
            return new ManifestRepository(new JdbcTemplate(), "public", "ingestion_manifest") {
                @Override
                public void upsert(ManifestEntry entry) {
                    if (failManifestMessage != null) {
                        String msg = failManifestMessage;
                        failManifestMessage = null;
                        throw new DataAccessResourceFailureException(msg);
                    }
                    activeManifest().put(entry.docId(), entry);
                }

                @Override
                public int deleteByDocId(String docId) {
                    return activeManifest().remove(docId) == null ? 0 : 1;
                }

                @Override
                public Optional<ManifestEntry> findByDocId(String docId) {
                    return Optional.ofNullable(activeManifest().get(docId));
                }

                @Override
                public List<ManifestEntry> findAll() {
                    return List.copyOf(activeManifest().values());
                }
            };
        }

        AbstractPlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                    stagedVectors = new LinkedHashMap<>(committedVectors);
                    stagedManifest = new LinkedHashMap<>(committedManifest);
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                    committedVectors.clear();
                    committedVectors.putAll(stagedVectors);
                    committedManifest.clear();
                    committedManifest.putAll(stagedManifest);
                    stagedVectors = null;
                    stagedManifest = null;
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                    stagedVectors = null;
                    stagedManifest = null;
                    rollbacks.incrementAndGet();
                }
            };
        }

        void removeVectorDocDirectly(String docId) {
            committedVectors.entrySet().removeIf(e -> docId.equals(e.getValue().getMetadata().get(ChunkMetadata.DOC_ID)));
        }

        void putVectorDocDirectly(Document doc) {
            committedVectors.put(doc.getId(), doc);
        }

        void putManifestDirectly(ManifestEntry entry) {
            committedManifest.put(entry.docId(), entry);
        }

        void failNextManifestUpsert(String message) {
            this.failManifestMessage = message;
        }

        int rollbackCount() {
            return rollbacks.get();
        }

        private Map<String, Document> activeVectors() {
            return stagedVectors != null ? stagedVectors : committedVectors;
        }

        private Map<String, ManifestEntry> activeManifest() {
            return stagedManifest != null ? stagedManifest : committedManifest;
        }
    }
}
