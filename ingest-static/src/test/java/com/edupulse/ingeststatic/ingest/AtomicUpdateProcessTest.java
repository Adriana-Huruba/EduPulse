package com.edupulse.ingeststatic.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import com.edupulse.ingeststatic.exception.DocumentParsingException;
import com.edupulse.ingeststatic.exception.StorageException;
import com.edupulse.ingeststatic.pdf.PdfTextExtractor;

/**
 * End-to-end tests for Story 1, Task 2 (Update process):
 * checksum comparison, idempotent re-ingest, atomic replacement of old chunks,
 * mid-update failure rollback, and post-update chunk count verification.
 *
 * <p>Uses a real Spring {@link TransactionTemplate} backed by an in-memory transactional
 * store with snapshot isolation so concurrent-reader visibility, commit atomicity, and
 * rollback behavior are exercised without requiring an external PostgreSQL instance.
 */
class AtomicUpdateProcessTest {

    @TempDir
    Path tempDir;

    private TransactionalVectorStoreFixture store;
    private PdfIngestionService service;

    @BeforeEach
    void setUp() {
        store = new TransactionalVectorStoreFixture();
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
    void unchangedFileIsSkippedByChecksumAndReingestIsIdempotent() throws Exception {
        byte[] pdfV1 = samplePdfV1();

        IngestionResult first = service.ingest("policies/access.pdf", pdfV1);
        assertThat(first.status()).isEqualTo(IngestionStatus.INGESTED);
        assertThat(first.version()).isEqualTo(1);
        int expectedChunks = first.chunks();
        assertThat(expectedChunks).isGreaterThanOrEqualTo(1);
        assertThat(store.addCalls()).isEqualTo(1);

        // Re-ingesting the exact same bytes multiple times must skip without re-embedding or duplicating
        IngestionResult second = service.ingest("policies/access.pdf", pdfV1);
        IngestionResult third = service.ingest("policies/access.pdf", pdfV1);

        assertThat(second.status()).isEqualTo(IngestionStatus.SKIPPED_UNCHANGED);
        assertThat(second.version()).isEqualTo(1);
        assertThat(second.chunks()).isEqualTo(expectedChunks);
        assertThat(third.status()).isEqualTo(IngestionStatus.SKIPPED_UNCHANGED);
        assertThat(store.addCalls()).isEqualTo(1);
        assertThat(store.committedChunks(first.docId())).hasSize(expectedChunks);
    }

    @Test
    void changedFileIsDetectedByChecksumAndChunkCountMatchesExpectedCount() throws Exception {
        byte[] pdfV1 = samplePdfV1();
        byte[] pdfV2Longer = samplePdfV2Longer();
        byte[] pdfV3Shorter = samplePdfV3Shorter();

        IngestionResult v1 = service.ingest("policies/access.pdf", pdfV1);
        assertThat(v1.status()).isEqualTo(IngestionStatus.INGESTED);
        assertThat(store.committedChunks(v1.docId())).hasSize(v1.chunks());

        // Grow: v2 has more chunks than v1
        IngestionResult v2 = service.ingest("policies/access.pdf", pdfV2Longer);
        assertThat(v2.status()).isEqualTo(IngestionStatus.UPDATED);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(v2.docId()).isEqualTo(v1.docId());
        assertThat(v2.checksum()).isEqualTo(DocumentIdentity.sha256(pdfV2Longer));
        assertThat(v2.checksum()).isNotEqualTo(v1.checksum());
        assertThat(v2.chunks()).isGreaterThan(v1.chunks());

        List<ChunkView> afterV2 = store.committedChunks(v1.docId());
        assertThat(afterV2).hasSize(v2.chunks());
        assertThat(afterV2).allSatisfy(c -> {
            assertThat(c.version()).isEqualTo(2);
            assertThat(c.checksum()).isEqualTo(v2.checksum());
        });

        // Re-running v2 unchanged skips
        IngestionResult v2Repeat = service.ingest("policies/access.pdf", pdfV2Longer);
        assertThat(v2Repeat.status()).isEqualTo(IngestionStatus.SKIPPED_UNCHANGED);
        assertThat(v2Repeat.version()).isEqualTo(2);
        assertThat(store.committedChunks(v1.docId())).hasSize(v2.chunks());

        // Shrink: v3 has fewer chunks than v2
        IngestionResult v3 = service.ingest("policies/access.pdf", pdfV3Shorter);
        assertThat(v3.status()).isEqualTo(IngestionStatus.UPDATED);
        assertThat(v3.version()).isEqualTo(3);
        assertThat(v3.chunks()).isLessThan(v2.chunks());

        List<ChunkView> afterV3 = store.committedChunks(v1.docId());
        assertThat(afterV3).hasSize(v3.chunks());
        assertThat(afterV3).allSatisfy(c -> {
            assertThat(c.version()).isEqualTo(3);
            assertThat(c.checksum()).isEqualTo(v3.checksum());
        });
    }

    @Test
    void atomicReplacementNeverExposesMixOfOldAndNewOrEmptyResultToConcurrentReaders() throws Exception {
        byte[] pdfV1 = samplePdfV1();
        byte[] pdfV2 = samplePdfV2Longer();

        IngestionResult v1 = service.ingest("policies/atomic.pdf", pdfV1);
        String docId = v1.docId();

        List<List<ChunkView>> midTransactionSnapshots = new ArrayList<>();
        // Observe the committed snapshot that concurrent readers see right after new chunks are
        // staged (before old ones are deleted) AND right after old ones are deleted (before commit).
        store.onAfterAddInsideTx(() -> midTransactionSnapshots.add(store.committedChunks(docId)));
        store.onAfterDeleteInsideTx(() -> midTransactionSnapshots.add(store.committedChunks(docId)));

        IngestionResult v2 = service.ingest("policies/atomic.pdf", pdfV2);

        assertThat(v2.status()).isEqualTo(IngestionStatus.UPDATED);
        assertThat(midTransactionSnapshots).hasSize(2);
        for (List<ChunkView> snapshot : midTransactionSnapshots) {
            // Concurrent readers must ONLY see the complete v1 snapshot — never empty, never a mix
            assertThat(snapshot).isNotEmpty();
            assertThat(snapshot).hasSize(v1.chunks());
            assertThat(snapshot).allSatisfy(c -> {
                assertThat(c.version()).isEqualTo(1);
                assertThat(c.checksum()).isEqualTo(v1.checksum());
            });
        }

        // Immediately after commit, readers see ONLY the complete v2 snapshot
        List<ChunkView> committedAfter = store.committedChunks(docId);
        assertThat(committedAfter).hasSize(v2.chunks());
        assertThat(committedAfter).allSatisfy(c -> {
            assertThat(c.version()).isEqualTo(2);
            assertThat(c.checksum()).isEqualTo(v2.checksum());
        });
    }

    @Test
    void failureMidWriteRollsBackAndLeavesPreviousVersionIntact() throws Exception {
        byte[] pdfV1 = samplePdfV1();
        byte[] pdfV2 = samplePdfV2Longer();

        IngestionResult v1 = service.ingest("policies/fail-add.pdf", pdfV1);
        List<ChunkView> v1Before = store.committedChunks(v1.docId());

        // Simulate partial write failure inside vectorStore.add (writes 1 chunk then throws)
        store.failAddAfterWritingOneChunk("Simulated Ollama / DB failure mid-batch");

        assertThatThrownBy(() -> service.ingest("policies/fail-add.pdf", pdfV2))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("Simulated Ollama / DB failure mid-batch");

        assertThat(store.rollbackCount()).isEqualTo(1);
        List<ChunkView> afterFailure = store.committedChunks(v1.docId());
        assertThat(afterFailure).isEqualTo(v1Before);
        assertThat(afterFailure).allSatisfy(c -> assertThat(c.version()).isEqualTo(1));
    }

    @Test
    void failureDuringOldChunkDeletionRollsBackNewChunksAndLeavesPreviousVersionIntact() throws Exception {
        byte[] pdfV1 = samplePdfV1();
        byte[] pdfV2 = samplePdfV2Longer();

        IngestionResult v1 = service.ingest("policies/fail-delete.pdf", pdfV1);
        List<ChunkView> v1Before = store.committedChunks(v1.docId());

        // New v2 chunks are written inside the transaction, then deleteOtherVersions fails
        store.failNextDelete("Simulated DB error deleting old version");

        assertThatThrownBy(() -> service.ingest("policies/fail-delete.pdf", pdfV2))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("Simulated DB error deleting old version");

        assertThat(store.rollbackCount()).isEqualTo(1);
        List<ChunkView> afterFailure = store.committedChunks(v1.docId());
        assertThat(afterFailure).isEqualTo(v1Before);
        assertThat(afterFailure).allSatisfy(c -> assertThat(c.version()).isEqualTo(1));
    }

    @Test
    void corruptOrBlankUpdatedPdfFailsBeforeTransactionAndLeavesPreviousVersionIntact() throws Exception {
        byte[] pdfV1 = samplePdfV1();
        IngestionResult v1 = service.ingest("policies/corrupt-update.pdf", pdfV1);
        List<ChunkView> v1Before = store.committedChunks(v1.docId());
        int commitsBefore = store.commitCount();

        assertThatThrownBy(() -> service.ingest("policies/corrupt-update.pdf",
                "%PDF-1.7\ncorrupted-bytes".getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(DocumentParsingException.class);

        assertThatThrownBy(() -> service.ingest("policies/corrupt-update.pdf",
                TestPdfFactory.blankPageDocument()))
                .isInstanceOf(DocumentParsingException.class);

        assertThat(store.commitCount()).isEqualTo(commitsBefore);
        assertThat(store.committedChunks(v1.docId())).isEqualTo(v1Before);
    }

    @Test
    void incompletePreviousVersionIsRepairedAtomicallyWithoutBumpingVersion() throws Exception {
        byte[] pdfV2 = samplePdfV2Longer();
        IngestionResult initial = service.ingest("policies/repair.pdf", pdfV2);
        assertThat(initial.chunks()).isGreaterThanOrEqualTo(2);

        // Remove one chunk directly from committed state to simulate an incomplete prior write
        store.deleteSingleCommittedChunk(initial.docId(), 0);
        DocumentStatusView incompleteStatus = service.getDocumentStatus(initial.docId());
        assertThat(incompleteStatus.complete()).isFalse();
        assertThat(incompleteStatus.storedChunks()).isEqualTo(initial.chunks() - 1);

        // Re-ingesting the same PDF repairs version 1 atomically without creating version 2
        IngestionResult repaired = service.ingest("policies/repair.pdf", pdfV2);
        assertThat(repaired.version()).isEqualTo(1);
        assertThat(repaired.chunks()).isEqualTo(initial.chunks());
        assertThat(store.committedChunks(initial.docId())).hasSize(initial.chunks());
        assertThat(service.getDocumentStatus(initial.docId()).complete()).isTrue();

        // Next run is skipped as unchanged
        IngestionResult next = service.ingest("policies/repair.pdf", pdfV2);
        assertThat(next.status()).isEqualTo(IngestionStatus.SKIPPED_UNCHANGED);
    }

    @Test
    void directoryReingestSkipsUnchangedUpdatesChangedAndPreservesPreviousOnFailure() throws Exception {
        Path unchanged = tempDir.resolve("a-unchanged.pdf");
        Path changed = tempDir.resolve("b-changed.pdf");
        Path willCorrupt = tempDir.resolve("c-corrupt.pdf");

        Files.write(unchanged, samplePdfV1());
        Files.write(changed, samplePdfV1());
        Files.write(willCorrupt, samplePdfV1());

        BatchIngestionResult firstBatch = service.ingestDirectory();
        assertThat(firstBatch.ingested()).isEqualTo(3);
        assertThat(firstBatch.failed()).isZero();

        String corruptDocId = DocumentIdentity.docId("c-corrupt.pdf");
        List<ChunkView> corruptV1Chunks = store.committedChunks(corruptDocId);

        // Modify b-changed.pdf, corrupt c-corrupt.pdf, leave a-unchanged.pdf untouched
        Files.write(changed, samplePdfV2Longer());
        Files.write(willCorrupt, "%PDF-1.7\nbroken".getBytes(StandardCharsets.US_ASCII));

        BatchIngestionResult secondBatch = service.ingestDirectory();
        assertThat(secondBatch.total()).isEqualTo(3);
        assertThat(secondBatch.skipped()).isEqualTo(1);
        assertThat(secondBatch.updated()).isEqualTo(1);
        assertThat(secondBatch.failed()).isEqualTo(1);

        // b-changed.pdf now has version 2 chunks; c-corrupt.pdf kept its version 1 chunks intact
        String changedDocId = DocumentIdentity.docId("b-changed.pdf");
        assertThat(store.committedChunks(changedDocId)).allSatisfy(c -> assertThat(c.version()).isEqualTo(2));
        assertThat(store.committedChunks(corruptDocId)).isEqualTo(corruptV1Chunks);
    }

    private static byte[] samplePdfV1() throws Exception {
        return TestPdfFactory.multiPageDocument("Access Control Policy", List.of(
                List.of("1. Password Rules",
                        "Version one requires passwords of at least twelve characters with multi-factor authentication "
                                + "enabled for all administrative accounts across the university network.")));
    }

    private static byte[] samplePdfV2Longer() throws Exception {
        return TestPdfFactory.multiPageDocument("Access Control Policy", List.of(
                List.of("1. Password and Passkey Rules",
                        "Version two mandates phishing-resistant FIDO2 passkeys for all administrative access and "
                                + "increases minimum password length to sixteen characters for legacy service accounts. "
                                + "Credential rotation is enforced every ninety days with automated breach screening.",
                        "2. Session Management",
                        "Idle administrative sessions expire after fifteen minutes. Privileged elevation requires "
                                + "fresh hardware token verification and generates an immutable audit log entry."),
                List.of("3. Incident Escalation",
                        "Suspected credential compromise must be reported to the security operations center within "
                                + "thirty minutes. Automated playbooks revoke active tokens, isolate affected endpoints, "
                                + "and trigger forensic snapshot capture across all impacted microservices.")));
    }

    private static byte[] samplePdfV3Shorter() throws Exception {
        return TestPdfFactory.multiPageDocument("Access Control Policy", List.of(
                List.of("1. Summary",
                        "Version three consolidates access rules into hardware passkeys only.")));
    }

    /**
     * In-memory transactional vector store + ChunkRepository + Spring PlatformTransactionManager.
     *
     * <p>Committed state lives in {@code committed}. When a Spring transaction starts, all writes
     * go to a per-transaction staging copy {@code staged}. Concurrent readers calling
     * {@link #committedChunks(String)} always read {@code committed} (MVCC snapshot isolation).
     * {@code doCommit} swaps {@code committed} atomically; {@code doRollback} discards {@code staged}.
     */
    private static final class TransactionalVectorStoreFixture {

        private final Map<String, Document> committed = new LinkedHashMap<>();
        private Map<String, Document> staged;
        private final AtomicInteger addCalls = new AtomicInteger();
        private final AtomicInteger commits = new AtomicInteger();
        private final AtomicInteger rollbacks = new AtomicInteger();

        private Runnable afterAddInsideTx;
        private Runnable afterDeleteInsideTx;
        private String failAddMessage;
        private String failDeleteMessage;

        VectorStore vectorStore() {
            return new VectorStore() {
                @Override
                public void add(List<Document> documents) {
                    addCalls.incrementAndGet();
                    Map<String, Document> target = activeMap();
                    if (failAddMessage != null) {
                        String msg = failAddMessage;
                        failAddMessage = null;
                        // Simulate partial write before failing
                        if (!documents.isEmpty()) {
                            target.put(documents.get(0).getId(), documents.get(0));
                        }
                        throw new RuntimeException(msg);
                    }
                    for (Document doc : documents) {
                        target.put(doc.getId(), doc);
                    }
                    if (afterAddInsideTx != null) {
                        afterAddInsideTx.run();
                    }
                }

                @Override
                public void delete(List<String> idList) {
                    Map<String, Document> target = activeMap();
                    idList.forEach(target::remove);
                }

                @Override
                public void delete(Filter.Expression filterExpression) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public List<Document> similaritySearch(SearchRequest request) {
                    return List.copyOf(committed.values());
                }
            };
        }

        ChunkRepository repository() {
            return new ChunkRepository(new JdbcTemplate(), "public", "vector_store") {
                @Override
                public void lockDocument(String docId) {
                    // No-op in single-process test fixture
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
                    if (failDeleteMessage != null) {
                        String msg = failDeleteMessage;
                        failDeleteMessage = null;
                        throw new DataAccessResourceFailureException(msg);
                    }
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
                    if (afterDeleteInsideTx != null) {
                        afterDeleteInsideTx.run();
                    }
                    return toRemove.size();
                }

                @Override
                public int deleteExcessChunks(String docId, int version, int expectedChunks) {
                    Map<String, Document> target = activeMap();
                    List<String> toRemove = target.entrySet().stream()
                            .filter(e -> docId.equals(e.getValue().getMetadata().get(ChunkMetadata.DOC_ID)))
                            .filter(e -> ((Number) e.getValue().getMetadata().get(ChunkMetadata.VERSION)).intValue() == version)
                            .filter(e -> ((Number) e.getValue().getMetadata().get(ChunkMetadata.CHUNK_INDEX)).intValue() >= expectedChunks)
                            .map(Map.Entry::getKey)
                            .toList();
                    toRemove.forEach(target::remove);
                    return toRemove.size();
                }

                @Override
                public long countByDocId(String docId) {
                    return activeMap().values().stream()
                            .filter(d -> docId.equals(d.getMetadata().get(ChunkMetadata.DOC_ID)))
                            .count();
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
                    commits.incrementAndGet();
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                    staged = null;
                    rollbacks.incrementAndGet();
                }
            };
        }

        List<ChunkView> committedChunks(String docId) {
            return toChunkViews(committed, docId);
        }

        void deleteSingleCommittedChunk(String docId, int chunkIndex) {
            committed.entrySet().removeIf(e ->
                    docId.equals(e.getValue().getMetadata().get(ChunkMetadata.DOC_ID))
                            && ((Number) e.getValue().getMetadata().get(ChunkMetadata.CHUNK_INDEX)).intValue() == chunkIndex);
        }

        void onAfterAddInsideTx(Runnable hook) {
            this.afterAddInsideTx = hook;
        }

        void onAfterDeleteInsideTx(Runnable hook) {
            this.afterDeleteInsideTx = hook;
        }

        void failAddAfterWritingOneChunk(String message) {
            this.failAddMessage = message;
        }

        void failNextDelete(String message) {
            this.failDeleteMessage = message;
        }

        int addCalls() {
            return addCalls.get();
        }

        int commitCount() {
            return commits.get();
        }

        int rollbackCount() {
            return rollbacks.get();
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
