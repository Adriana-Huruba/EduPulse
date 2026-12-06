package com.edupulse.ingeststatic.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
import com.edupulse.ingeststatic.exception.InvalidDocumentException;
import com.edupulse.ingeststatic.exception.SourceNotFoundException;
import com.edupulse.ingeststatic.exception.StorageException;
import com.edupulse.ingeststatic.pdf.PdfTextExtractor;

/**
 * Automated tests for Story 1, Task 3 (Delete process):
 * removing all chunks by {@code doc_id}, confirming queries no longer return deleted content,
 * checking for orphaned vectors, safe handling of non-existent documents, and failure rollback.
 */
class DeleteProcessTest {

    @TempDir
    Path tempDir;

    private DeleteStoreFixture store;
    private PdfIngestionService service;

    @BeforeEach
    void setUp() {
        store = new DeleteStoreFixture();
        IngestProperties properties = new IngestProperties(300, 50, tempDir.toString(), "nomic-embed-text", 5_000_000);
        service = new PdfIngestionService(
                new PdfTextExtractor(),
                new StructureAwareChunker(properties),
                store.vectorStore(),
                store.repository(),
                properties,
                new TransactionTemplate(store.transactionManager()));
    }

    @Test
    void deletingByDocIdRemovesAllChunksAndQueryNoLongerReturnsDeletedContent() throws Exception {
        byte[] firewallPdf = TestPdfFactory.multiPageDocument("Firewall Policy", List.of(
                List.of("1. Perimeter Rules",
                        "QuantumFirewallPolicy blocks all unauthenticated ingress traffic across university subnets "
                                + "and logs dropped packets to the central SIEM collector."),
                List.of("2. Exception Process",
                        "Any exception to QuantumFirewallPolicy requires CISO approval and expires after thirty days.")));
        byte[] backupPdf = TestPdfFactory.multiPageDocument("Backup Policy", List.of(
                List.of("1. Retention",
                        "DailyBackupRetention preserves encrypted PostgreSQL snapshots for ninety days offsite.")));

        IngestionResult firewall = service.ingest("policies/firewall.pdf", firewallPdf);
        IngestionResult backup = service.ingest("policies/backup.pdf", backupPdf);

        assertThat(firewall.chunks()).isGreaterThanOrEqualTo(1);
        assertThat(service.searchChunks("QuantumFirewallPolicy", 5))
                .isNotEmpty()
                .allSatisfy(c -> assertThat(c.docId()).isEqualTo(firewall.docId()));

        // Delete firewall.pdf by doc_id
        DeleteResult deleteResult = service.deleteByDocId(firewall.docId());

        assertThat(deleteResult.status()).isEqualTo(DeleteStatus.DELETED);
        assertThat(deleteResult.docId()).isEqualTo(firewall.docId());
        assertThat(deleteResult.deletedChunks()).isEqualTo(firewall.chunks());
        assertThat(deleteResult.remainingChunks()).isZero();
        assertThat(deleteResult.orphanedVectors()).isZero();
        assertThat(deleteResult.message()).contains("Deleted " + firewall.chunks());

        // Querying for the deleted content must no longer return it
        assertThat(service.searchChunks("QuantumFirewallPolicy", 5)).isEmpty();
        assertThat(service.listChunks(firewall.docId())).isEmpty();
        assertThatThrownBy(() -> service.getDocumentStatus(firewall.docId()))
                .isInstanceOf(SourceNotFoundException.class);

        // Unrelated document must remain completely intact and searchable
        assertThat(service.listChunks(backup.docId())).hasSize(backup.chunks());
        assertThat(service.searchChunks("DailyBackupRetention", 5))
                .isNotEmpty()
                .allSatisfy(c -> assertThat(c.docId()).isEqualTo(backup.docId()));

        // Orphan check reports zero leftover vectors
        OrphanCheckResult orphans = service.checkOrphanedVectors();
        assertThat(orphans.clean()).isTrue();
        assertThat(orphans.totalOrphans()).isZero();
    }

    @Test
    void deletingNonExistentOrAlreadyDeletedDocumentIsSafeAndReturnsClearMessage() throws Exception {
        String missingId = "00000000-0000-0000-0000-000000000000";

        DeleteResult missing = service.deleteByDocId(missingId);
        assertThat(missing.status()).isEqualTo(DeleteStatus.NOT_FOUND);
        assertThat(missing.deletedChunks()).isZero();
        assertThat(missing.remainingChunks()).isZero();
        assertThat(missing.orphanedVectors()).isZero();
        assertThat(missing.message()).contains(missingId).containsIgnoringCase("not found");

        // Ingest, delete once, then delete again (idempotent & safe)
        byte[] pdf = TestPdfFactory.tableDocument();
        IngestionResult ingested = service.ingest("tables.pdf", pdf);

        DeleteResult firstDelete = service.deleteByDocId(ingested.docId());
        assertThat(firstDelete.status()).isEqualTo(DeleteStatus.DELETED);
        assertThat(firstDelete.deletedChunks()).isEqualTo(ingested.chunks());

        DeleteResult secondDelete = service.deleteByDocId(ingested.docId());
        assertThat(secondDelete.status()).isEqualTo(DeleteStatus.NOT_FOUND);
        assertThat(secondDelete.deletedChunks()).isZero();
        assertThat(secondDelete.message()).containsIgnoringCase("not found");
    }

    @Test
    void orphanCheckDetectsLeftoverVectorsAndIgnoresDynamicVersionHistory() throws Exception {
        byte[] pdf = TestPdfFactory.tableDocument();
        IngestionResult ingested = service.ingest("tables.pdf", pdf);
        assertThat(service.checkOrphanedVectors().clean()).isTrue();

        // Add intentional multi-version dynamic rows (is_latest set) -> must NOT be flagged as orphans
        store.putRawDocument(Document.builder()
                .id("dyn-v1")
                .text("old dynamic version")
                .metadata(Map.of("doc_id", "dyn-doc", "version", 1, "is_latest", false))
                .build());
        store.putRawDocument(Document.builder()
                .id("dyn-v2")
                .text("latest dynamic version")
                .metadata(Map.of("doc_id", "dyn-doc", "version", 2, "is_latest", true))
                .build());
        assertThat(service.checkOrphanedVectors().clean()).isTrue();

        // Inject an orphaned vector with missing doc_id and a stale static older-version chunk
        store.putRawDocument(Document.builder()
                .id("orphan-no-docid")
                .text("dangling chunk")
                .metadata(Map.of("source", "unknown.pdf"))
                .build());
        store.putRawDocument(Document.builder()
                .id("orphan-stale-static")
                .text("stale v0 chunk")
                .metadata(Map.of("doc_id", ingested.docId(), "version", 0))
                .build());

        OrphanCheckResult result = service.checkOrphanedVectors();
        assertThat(result.clean()).isFalse();
        assertThat(result.missingDocIdCount()).isEqualTo(1);
        assertThat(result.staleStaticVersionCount()).isEqualTo(1);
        assertThat(result.totalOrphans()).isEqualTo(2);
    }

    @Test
    void failureDuringDeleteRollsBackAndLeavesDocumentIntact() throws Exception {
        byte[] pdf = TestPdfFactory.tableDocument();
        IngestionResult ingested = service.ingest("tables.pdf", pdf);
        List<ChunkView> before = store.committedChunks(ingested.docId());

        store.failNextDelete("Simulated PostgreSQL connection drop");

        assertThatThrownBy(() -> service.deleteByDocId(ingested.docId()))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("Simulated PostgreSQL connection drop");

        assertThat(store.rollbackCount()).isEqualTo(1);
        assertThat(store.committedChunks(ingested.docId())).isEqualTo(before);
    }

    @Test
    void postDeleteVerificationFailureRollsBackAndThrowsStorageException() throws Exception {
        byte[] pdf = TestPdfFactory.tableDocument();
        IngestionResult ingested = service.ingest("tables.pdf", pdf);
        store.simulateLeftoverCountAfterDelete(1);

        assertThatThrownBy(() -> service.deleteByDocId(ingested.docId()))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("leftover chunk");

        assertThat(store.rollbackCount()).isEqualTo(1);
        assertThat(store.committedChunks(ingested.docId())).hasSize(ingested.chunks());
    }

    @Test
    void rejectsBlankDocIdAndInvalidSearchParameters() {
        assertThatThrownBy(() -> service.deleteByDocId("   "))
                .isInstanceOf(InvalidDocumentException.class);
        assertThatThrownBy(() -> service.searchChunks("  ", 5))
                .isInstanceOf(InvalidDocumentException.class);
        assertThatThrownBy(() -> service.searchChunks("policy", 0))
                .isInstanceOf(InvalidDocumentException.class);
    }

    private static final class DeleteStoreFixture {

        private final Map<String, Document> committed = new LinkedHashMap<>();
        private Map<String, Document> staged;
        private final AtomicInteger rollbacks = new AtomicInteger();
        private String failDeleteMessage;
        private Long forcedRemainingCount;

        VectorStore vectorStore() {
            return new VectorStore() {
                @Override
                public void add(List<Document> documents) {
                    Map<String, Document> target = activeMap();
                    for (Document doc : documents) {
                        target.put(doc.getId(), doc);
                    }
                }

                @Override
                public void delete(List<String> idList) {
                    idList.forEach(activeMap()::remove);
                }

                @Override
                public void delete(Filter.Expression filterExpression) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public List<Document> similaritySearch(SearchRequest request) {
                    String q = request.getQuery().toLowerCase(Locale.ROOT);
                    return committed.values().stream()
                            .filter(d -> d.getText() != null && d.getText().toLowerCase(Locale.ROOT).contains(q))
                            .limit(request.getTopK())
                            .toList();
                }
            };
        }

        ChunkRepository repository() {
            return new ChunkRepository(new JdbcTemplate(), "public", "vector_store") {
                @Override
                public void lockDocument(String docId) {
                    // No-op in test fixture
                }

                @Override
                public Optional<StoredVersion> findLatestVersion(String docId) {
                    Map<String, Document> target = activeMap();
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
                    return Optional.of(new StoredVersion(maxVersion, checksum, latest.size(), expected));
                }

                @Override
                public int deleteOtherVersions(String docId, int keepVersion) {
                    Map<String, Document> target = activeMap();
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
                    if (failDeleteMessage != null) {
                        String msg = failDeleteMessage;
                        failDeleteMessage = null;
                        throw new DataAccessResourceFailureException(msg);
                    }
                    Map<String, Document> target = activeMap();
                    List<String> toRemove = target.entrySet().stream()
                            .filter(e -> docId.equals(e.getValue().getMetadata().get(ChunkMetadata.DOC_ID)))
                            .map(Map.Entry::getKey)
                            .toList();
                    toRemove.forEach(target::remove);
                    return toRemove.size();
                }

                @Override
                public long countByDocId(String docId) {
                    if (forcedRemainingCount != null) {
                        long val = forcedRemainingCount;
                        forcedRemainingCount = null;
                        return val;
                    }
                    return activeMap().values().stream()
                            .filter(d -> docId.equals(d.getMetadata().get(ChunkMetadata.DOC_ID)))
                            .count();
                }

                @Override
                public OrphanCheckResult checkOrphanedVectors() {
                    Map<String, Document> target = activeMap();
                    long missingDocId = target.values().stream()
                            .filter(d -> {
                                Object id = d.getMetadata().get(ChunkMetadata.DOC_ID);
                                return id == null || id.toString().isBlank();
                            })
                            .count();

                    Map<String, Integer> maxStaticVersionByDoc = new LinkedHashMap<>();
                    for (Document d : target.values()) {
                        Object idObj = d.getMetadata().get(ChunkMetadata.DOC_ID);
                        Object isLatest = d.getMetadata().get("is_latest");
                        Object verObj = d.getMetadata().get(ChunkMetadata.VERSION);
                        if (idObj != null && !idObj.toString().isBlank() && isLatest == null
                                && verObj instanceof Number n) {
                            maxStaticVersionByDoc.merge(idObj.toString(), n.intValue(), Math::max);
                        }
                    }

                    long staleStatic = target.values().stream()
                            .filter(d -> {
                                Object idObj = d.getMetadata().get(ChunkMetadata.DOC_ID);
                                Object isLatest = d.getMetadata().get("is_latest");
                                Object verObj = d.getMetadata().get(ChunkMetadata.VERSION);
                                if (idObj == null || idObj.toString().isBlank() || isLatest != null
                                        || !(verObj instanceof Number n)) {
                                    return false;
                                }
                                Integer max = maxStaticVersionByDoc.get(idObj.toString());
                                return max != null && n.intValue() < max;
                            })
                            .count();

                    return OrphanCheckResult.of(missingDocId, 0, staleStatic);
                }

                @Override
                public List<ChunkView> findByDocId(String docId) {
                    return toChunkViews(activeMap(), docId);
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
                    staged = new LinkedHashMap<>(committed);
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                    committed.clear();
                    committed.putAll(staged);
                    staged = null;
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                    staged = null;
                    rollbacks.incrementAndGet();
                }
            };
        }

        void putRawDocument(Document doc) {
            committed.put(doc.getId(), doc);
        }

        void failNextDelete(String message) {
            this.failDeleteMessage = message;
        }

        void simulateLeftoverCountAfterDelete(long count) {
            this.forcedRemainingCount = count;
        }

        int rollbackCount() {
            return rollbacks.get();
        }

        List<ChunkView> committedChunks(String docId) {
            return toChunkViews(committed, docId);
        }

        private Map<String, Document> activeMap() {
            return staged != null ? staged : committed;
        }

        private static List<ChunkView> toChunkViews(Map<String, Document> source, String docId) {
            return source.values().stream()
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
    }
}
