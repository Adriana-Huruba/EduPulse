package com.edupulse.ingeststatic.ingest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import com.edupulse.ingeststatic.chunking.StructureAwareChunker;
import com.edupulse.ingeststatic.chunking.TextChunk;
import com.edupulse.ingeststatic.config.IngestProperties;
import com.edupulse.ingeststatic.exception.DocumentParsingException;
import com.edupulse.ingeststatic.exception.IngestionException;
import com.edupulse.ingeststatic.exception.InvalidDocumentException;
import com.edupulse.ingeststatic.exception.SourceNotFoundException;
import com.edupulse.ingeststatic.exception.StorageException;
import com.edupulse.ingeststatic.ingest.ChunkRepository.StoredVersion;
import com.edupulse.ingeststatic.ingest.ChunkRepository.VectorDocumentSummary;
import com.edupulse.ingeststatic.pdf.PageText;
import com.edupulse.ingeststatic.pdf.PdfTextExtractor;
import com.edupulse.ingeststatic.pdf.TextCleaner;

/**
 * PDF ingestion and atomic update pipeline (Story 1, Tasks 1 &amp; 2): parse, clean,
 * structure-aware chunking with overlap, embed and store every chunk with the metadata schema
 * and a stable {@code doc_id}.
 *
 * <p>Idempotency and checksum comparison: the {@code doc_id} comes from the source path and chunk
 * ids from {@code doc_id + version + chunk_index}. When the stored version has the same SHA-256
 * checksum and is complete, the file is skipped without re-parsing, re-embedding, or writing.
 *
 * <p>Atomic replacement: when content changes (different checksum), the new chunks are inserted
 * and the previous version's chunks are deleted inside a single database transaction protected by
 * a per-document lock. Concurrent queries see either the complete old version or the complete new
 * version (never a mix and never empty), and any failure mid-update rolls back the transaction so
 * the previous version remains intact.
 */
@Service
public class PdfIngestionService {

    private static final Logger log = LoggerFactory.getLogger(PdfIngestionService.class);
    private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    /** The PDF header may be preceded by some garbage bytes, readers accept it within the first KB. */
    private static final int PDF_MAGIC_SEARCH_WINDOW = 1024;

    private final PdfTextExtractor extractor;
    private final StructureAwareChunker chunker;
    private final VectorStore vectorStore;
    private final ChunkRepository repository;
    private final ManifestRepository manifestRepository;
    private final IngestProperties properties;
    private final TransactionOperations transactionOperations;
    private final ConcurrentHashMap<String, Object> documentLocks = new ConcurrentHashMap<>();

    @Autowired
    public PdfIngestionService(PdfTextExtractor extractor, StructureAwareChunker chunker, VectorStore vectorStore,
                               ChunkRepository repository, ManifestRepository manifestRepository,
                               IngestProperties properties, TransactionOperations transactionOperations) {
        this.extractor = extractor;
        this.chunker = chunker;
        this.vectorStore = vectorStore;
        this.repository = repository;
        this.manifestRepository = manifestRepository;
        this.properties = properties;
        this.transactionOperations = transactionOperations;
    }

    PdfIngestionService(PdfTextExtractor extractor, StructureAwareChunker chunker, VectorStore vectorStore,
                        ChunkRepository repository, IngestProperties properties,
                        TransactionOperations transactionOperations) {
        this(extractor, chunker, vectorStore, repository, null, properties, transactionOperations);
    }

    PdfIngestionService(PdfTextExtractor extractor, StructureAwareChunker chunker, VectorStore vectorStore,
                        ChunkRepository repository, IngestProperties properties) {
        this(extractor, chunker, vectorStore, repository, null, properties, TransactionOperations.withoutTransaction());
    }

    /**
     * Ingests one PDF.
     *
     * @param source  logical source path (relative to the PDF directory, or the upload file name);
     *                it determines the {@code doc_id}
     * @param content PDF bytes
     */
    public IngestionResult ingest(String source, byte[] content) {
        return ingestInternal(source, content, false, null);
    }

    private IngestionResult ingestInternal(String source, byte[] content, boolean forceReindex,
                                           String embeddingModelOverride) {
        long start = System.nanoTime();
        String normalizedSource = validateSource(source);
        validateContent(normalizedSource, content);
        String docId = DocumentIdentity.docId(normalizedSource);
        synchronized (documentLocks.computeIfAbsent(docId, k -> new Object())) {
            return doIngest(normalizedSource, docId, content, start, forceReindex, embeddingModelOverride);
        }
    }

    /** Ingests an uploaded file. Only the file name is kept as source, any client-side path is dropped. */
    public IngestionResult ingestUpload(String originalFilename, byte[] content) {
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new InvalidDocumentException("The uploaded file has no name");
        }
        String name = originalFilename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).strip();
        if (name.isEmpty()) {
            throw new InvalidDocumentException("The uploaded file has no name");
        }
        return ingest(name, content);
    }

    /** Ingests one file of the configured PDF directory, given by its path relative to that directory. */
    public IngestionResult ingestFile(String relativePath) {
        return ingestFileInternal(relativePath, false, null);
    }

    private IngestionResult ingestFileInternal(String relativePath, boolean forceReindex,
                                               String embeddingModelOverride) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new InvalidDocumentException("The 'path' parameter is required");
        }
        Path base = baseDirectory();
        Path file;
        try {
            file = base.resolve(relativePath.strip()).normalize();
        } catch (InvalidPathException e) {
            throw new InvalidDocumentException("Invalid path: " + relativePath);
        }
        if (!file.startsWith(base)) {
            throw new InvalidDocumentException("The path must stay inside the PDF directory");
        }
        if (!Files.isRegularFile(file)) {
            throw new SourceNotFoundException("File not found in the PDF directory: " + relativePath);
        }
        if (!isPdfFileName(file)) {
            throw new InvalidDocumentException("Only .pdf files can be ingested: " + relativePath);
        }
        try {
            if (!file.toRealPath().startsWith(base.toRealPath())) {
                throw new InvalidDocumentException("The path must stay inside the PDF directory");
            }
            long size = Files.size(file);
            if (size > properties.maxFileSizeBytes()) {
                throw new InvalidDocumentException("File is larger than the limit of "
                        + properties.maxFileSizeBytes() + " bytes: " + relativePath);
            }
            String source = base.relativize(file).toString().replace('\\', '/');
            return ingestInternal(source, Files.readAllBytes(file), forceReindex, embeddingModelOverride);
        } catch (IOException e) {
            throw new IngestionException("Could not read " + relativePath + ": " + e.getMessage(), e);
        }
    }

    /**
     * Ingests every PDF of the configured directory (recursively). A failing file is logged and
     * reported, the remaining files are still processed.
     */
    public BatchIngestionResult ingestDirectory() {
        long start = System.nanoTime();
        Path base = baseDirectory();
        if (!Files.isDirectory(base)) {
            throw new SourceNotFoundException("PDF directory does not exist: " + base);
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(base)) {
            files = walk.filter(Files::isRegularFile).filter(PdfIngestionService::isPdfFileName).sorted().toList();
        } catch (IOException e) {
            throw new IngestionException("Could not list PDF directory " + base + ": " + e.getMessage(), e);
        }
        log.info("Directory ingestion started: {} PDF file(s) in {}", files.size(), base);

        List<IngestionResult> results = new ArrayList<>(files.size());
        for (Path file : files) {
            String relative = base.relativize(file).toString().replace('\\', '/');
            long fileStart = System.nanoTime();
            try {
                results.add(ingestFile(relative));
            } catch (IngestionException e) {
                log.error("Ingestion of '{}' failed: {}", relative, e.getMessage());
                results.add(IngestionResult.failed(relative, e.getMessage(), elapsedMs(fileStart)));
            } catch (RuntimeException e) {
                log.error("Ingestion of '{}' failed unexpectedly", relative, e);
                results.add(IngestionResult.failed(relative, "Unexpected error: " + e.getMessage(), elapsedMs(fileStart)));
            }
        }
        BatchIngestionResult batch = BatchIngestionResult.of(base.toString(), results, elapsedMs(start));
        log.info("Directory ingestion finished in {} ms: {} ingested, {} updated, {} unchanged, {} failed",
                batch.durationMs(), batch.ingested(), batch.updated(), batch.skipped(), batch.failed());
        return batch;
    }

    public List<ChunkView> listChunks(String docId) {
        try {
            return repository.findByDocId(docId);
        } catch (DataAccessException e) {
            throw new StorageException("Could not read chunks from the vector store", e);
        }
    }

    public List<ChunkView> sampleChunks(int size) {
        try {
            return repository.randomSample(size);
        } catch (DataAccessException e) {
            throw new StorageException("Could not read chunks from the vector store", e);
        }
    }

    public DocumentStatusView getDocumentStatus(String docId) {
        StoredVersion stored = findLatestVersion(docId)
                .orElseThrow(() -> new SourceNotFoundException("Document not found: " + docId));
        return DocumentStatusView.of(docId, stored);
    }

    /**
     * Deletes every chunk belonging to {@code docId} inside a single database transaction and
     * verifies that zero leftover chunks or orphaned vectors remain (Story 1, Task 3).
     *
     * <p>Deleting a non-existent {@code docId} is safe and returns {@link DeleteStatus#NOT_FOUND}
     * with a clear message instead of failing.
     */
    public DeleteResult deleteByDocId(String docId) {
        if (docId == null || docId.isBlank()) {
            throw new InvalidDocumentException("A non-blank 'docId' is required");
        }
        String targetDocId = docId.strip();
        long start = System.nanoTime();
        synchronized (documentLocks.computeIfAbsent(targetDocId, k -> new Object())) {
            AtomicDeleteOutcome outcome;
            try {
                outcome = transactionOperations.execute(txStatus -> {
                    repository.lockDocument(targetDocId);
                    int deleted = repository.deleteByDocId(targetDocId);
                    long remaining = repository.countByDocId(targetDocId);
                    if (remaining > 0) {
                        throw new IllegalStateException("Delete verification failed: " + remaining
                                + " leftover chunk(s) remain for doc_id=" + targetDocId);
                    }
                    if (manifestRepository != null) {
                        manifestRepository.deleteByDocId(targetDocId);
                    }
                    OrphanCheckResult orphans = repository.checkOrphanedVectors();
                    return new AtomicDeleteOutcome(deleted, remaining, orphans);
                });
            } catch (RuntimeException e) {
                log.error("Delete of doc_id={} failed and was rolled back: {}", targetDocId, rootCauseMessage(e));
                throw new StorageException("Could not delete chunks for doc_id '" + targetDocId + "': "
                        + rootCauseMessage(e), e);
            }

            if (outcome == null) {
                throw new StorageException("Delete transaction completed without an outcome for doc_id '"
                        + targetDocId + "'", null);
            }
            long duration = elapsedMs(start);
            long orphanCount = outcome.orphans() == null ? 0 : outcome.orphans().totalOrphans();
            if (outcome.orphans() != null && !outcome.orphans().clean()) {
                log.warn("Post-delete orphan check for doc_id={} reported issues: {}",
                        targetDocId, outcome.orphans().message());
            }

            if (outcome.deletedChunks() == 0) {
                log.info("Delete requested for non-existent doc_id={}: nothing removed (orphaned vectors={}, {} ms)",
                        targetDocId, orphanCount, duration);
                return new DeleteResult(
                        targetDocId,
                        DeleteStatus.NOT_FOUND,
                        0,
                        outcome.remainingChunks(),
                        orphanCount,
                        duration,
                        "Document '" + targetDocId + "' was not found in the vector store; nothing deleted");
            }

            log.info("Deleted doc_id={}: {} chunk(s) removed, {} remaining, {} orphaned vector(s), {} ms",
                    targetDocId, outcome.deletedChunks(), outcome.remainingChunks(), orphanCount, duration);
            return new DeleteResult(
                    targetDocId,
                    DeleteStatus.DELETED,
                    outcome.deletedChunks(),
                    outcome.remainingChunks(),
                    orphanCount,
                    duration,
                    "Deleted " + outcome.deletedChunks() + " chunk(s) for doc_id=" + targetDocId
                            + "; orphan check reported " + orphanCount + " leftover vector(s)");
        }
    }

    /** Runs an orphan check across {@code vector_store} and reports any leftover vectors. */
    public OrphanCheckResult checkOrphanedVectors() {
        try {
            OrphanCheckResult result = repository.checkOrphanedVectors();
            if (result.clean()) {
                log.info("{}", result.message());
            } else {
                log.warn("{}", result.message());
            }
            return result;
        } catch (DataAccessException e) {
            throw new StorageException("Could not run orphan vector check: " + rootCauseMessage(e), e);
        }
    }

    /** Runs a similarity search against the vector store to verify retrieval of stored (or deleted) content. */
    public List<ChunkView> searchChunks(String query, int topK) {
        if (query == null || query.isBlank()) {
            throw new InvalidDocumentException("A non-blank 'q' query parameter is required");
        }
        if (topK < 1 || topK > 50) {
            throw new InvalidDocumentException("topK must be between 1 and 50, got " + topK);
        }
        try {
            List<Document> matches = vectorStore.similaritySearch(
                    SearchRequest.builder().query(query.strip()).topK(topK).build());
            if (matches == null || matches.isEmpty()) {
                return List.of();
            }
            return matches.stream().map(PdfIngestionService::toChunkView).toList();
        } catch (RuntimeException e) {
            throw new StorageException("Vector similarity search failed: " + rootCauseMessage(e), e);
        }
    }

    /** Returns all entries recorded in the ingestion manifest (Story 1, Task 4). */
    public List<ManifestEntry> listManifest() {
        if (manifestRepository == null) {
            return List.of();
        }
        try {
            return manifestRepository.findAll();
        } catch (DataAccessException e) {
            throw new StorageException("Could not read the ingestion manifest: " + rootCauseMessage(e), e);
        }
    }

    /** Returns the manifest entry for a single {@code doc_id}, or throws 404 if not recorded. */
    public ManifestEntry getManifestEntry(String docId) {
        if (docId == null || docId.isBlank()) {
            throw new InvalidDocumentException("A non-blank 'docId' is required");
        }
        if (manifestRepository == null) {
            throw new SourceNotFoundException("Manifest entry not found for doc_id: " + docId);
        }
        try {
            return manifestRepository.findByDocId(docId.strip())
                    .orElseThrow(() -> new SourceNotFoundException("Manifest entry not found for doc_id: " + docId));
        } catch (DataAccessException e) {
            throw new StorageException("Could not read the ingestion manifest: " + rootCauseMessage(e), e);
        }
    }

    /**
     * Reconciles {@code ingestion_manifest} against static documents in {@code vector_store}
     * (Story 1, Task 4) and reports any missing or mismatched entries.
     */
    public ReconciliationReport reconcileManifest() {
        List<ManifestEntry> manifestEntries = listManifest();
        List<VectorDocumentSummary> vectorSummaries;
        try {
            vectorSummaries = repository.findStaticDocumentSummaries();
        } catch (DataAccessException e) {
            throw new StorageException("Could not read vector store summaries for reconciliation: "
                    + rootCauseMessage(e), e);
        }

        Map<String, ManifestEntry> manifestById = new LinkedHashMap<>();
        for (ManifestEntry entry : manifestEntries) {
            manifestById.put(entry.docId(), entry);
        }
        Map<String, VectorDocumentSummary> vectorById = new LinkedHashMap<>();
        for (VectorDocumentSummary summary : vectorSummaries) {
            vectorById.put(summary.docId(), summary);
        }

        List<String> missingInVectorStore = new ArrayList<>();
        List<String> missingInManifest = new ArrayList<>();
        List<ReconciliationReport.DriftDetail> mismatched = new ArrayList<>();

        for (ManifestEntry m : manifestEntries) {
            VectorDocumentSummary v = vectorById.get(m.docId());
            if (v == null) {
                missingInVectorStore.add(m.docId());
                continue;
            }
            if (m.chunkCount() != v.chunkCount()) {
                mismatched.add(new ReconciliationReport.DriftDetail(
                        m.docId(), "chunk_count", String.valueOf(m.chunkCount()), String.valueOf(v.chunkCount())));
            }
            if (m.version() != v.version()) {
                mismatched.add(new ReconciliationReport.DriftDetail(
                        m.docId(), "version", String.valueOf(m.version()), String.valueOf(v.version())));
            }
            if (!Objects.equals(m.checksum(), v.checksum())) {
                mismatched.add(new ReconciliationReport.DriftDetail(
                        m.docId(), "checksum", m.checksum(), v.checksum()));
            }
            if (!Objects.equals(m.embeddingModel(), v.embeddingModel())) {
                mismatched.add(new ReconciliationReport.DriftDetail(
                        m.docId(), "embedding_model", m.embeddingModel(), v.embeddingModel()));
            }
        }
        for (VectorDocumentSummary v : vectorSummaries) {
            if (!manifestById.containsKey(v.docId())) {
                missingInManifest.add(v.docId());
            }
        }

        ReconciliationReport report = ReconciliationReport.of(
                manifestEntries.size(), vectorSummaries.size(), missingInVectorStore, missingInManifest, mismatched);
        if (report.inSync()) {
            log.info("{}", report.message());
        } else {
            log.warn("{}", report.message());
        }
        return report;
    }

    /**
     * Forces a full re-index of every PDF in the configured directory (Story 1, Task 4),
     * re-embedding and atomically replacing all chunks even when file checksums are unchanged,
     * updating the manifest with the target embedding model, and verifying zero drift afterwards.
     *
     * @param embeddingModelOverride optional model name; defaults to {@code app.ingest.embedding-model}
     */
    public ReindexResult reindexDirectory(String embeddingModelOverride) {
        long start = System.nanoTime();
        String targetModel = (embeddingModelOverride == null || embeddingModelOverride.isBlank())
                ? properties.embeddingModel()
                : embeddingModelOverride.strip();
        Path base = baseDirectory();
        if (!Files.isDirectory(base)) {
            throw new SourceNotFoundException("PDF directory does not exist: " + base);
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(base)) {
            files = walk.filter(Files::isRegularFile).filter(PdfIngestionService::isPdfFileName).sorted().toList();
        } catch (IOException e) {
            throw new IngestionException("Could not list PDF directory " + base + ": " + e.getMessage(), e);
        }
        log.info("Full re-index started: {} PDF file(s) in {} with embedding model '{}'",
                files.size(), base, targetModel);

        List<IngestionResult> results = new ArrayList<>(files.size());
        int reindexed = 0;
        int failed = 0;
        for (Path file : files) {
            String relative = base.relativize(file).toString().replace('\\', '/');
            long fileStart = System.nanoTime();
            try {
                IngestionResult r = ingestFileInternal(relative, true, targetModel);
                results.add(r);
                if (r.status() == IngestionStatus.INGESTED || r.status() == IngestionStatus.UPDATED) {
                    reindexed++;
                }
            } catch (IngestionException e) {
                log.error("Re-index of '{}' failed: {}", relative, e.getMessage());
                results.add(IngestionResult.failed(relative, e.getMessage(), elapsedMs(fileStart)));
                failed++;
            } catch (RuntimeException e) {
                log.error("Re-index of '{}' failed unexpectedly", relative, e);
                results.add(IngestionResult.failed(relative, "Unexpected error: " + e.getMessage(), elapsedMs(fileStart)));
                failed++;
            }
        }

        ReconciliationReport reconciliation = reconcileManifest();
        long duration = elapsedMs(start);
        log.info("Full re-index finished in {} ms: {} re-indexed, {} failed, model='{}', drift={}",
                duration, reindexed, failed, targetModel, reconciliation.driftCount());
        return new ReindexResult(
                base.toString(),
                targetModel,
                files.size(),
                reindexed,
                failed,
                duration,
                reconciliation.inSync(),
                reconciliation.driftCount(),
                List.copyOf(results));
    }

    private IngestionResult doIngest(String source, String docId, byte[] content, long start,
                                     boolean forceReindex, String embeddingModelOverride) {
        String activeModel = (embeddingModelOverride == null || embeddingModelOverride.isBlank())
                ? properties.embeddingModel()
                : embeddingModelOverride.strip();
        String checksum = DocumentIdentity.sha256(content);
        Optional<StoredVersion> stored = findLatestVersion(docId);

        if (!forceReindex && stored.isPresent() && isUpToDate(stored.get(), checksum, activeModel)) {
            StoredVersion s = stored.get();
            log.info("Skipped '{}' (doc_id={}): unchanged, version {} with {} chunks already stored (model={})",
                    source, docId, s.version(), s.storedChunks(), activeModel);
            return skippedResult(docId, source, s.version(), checksum, s.storedChunks(), start);
        }

        // Parse, clean, and chunk outside the database transaction so corrupt or blank PDFs
        // fail fast without touching or locking the previously stored version.
        List<PageText> pages = TextCleaner.cleanPages(extractor.extract(content, source));
        List<TextChunk> chunks = chunker.chunk(pages);
        if (chunks.isEmpty()) {
            throw new DocumentParsingException("PDF '" + source + "' contains no extractable text "
                    + "(scanned pages need OCR, which is not supported)");
        }

        AtomicUpdateOutcome outcome;
        try {
            outcome = transactionOperations.execute(txStatus -> {
                repository.lockDocument(docId);

                // Re-check inside the transaction under the advisory lock to keep updates
                // idempotent even under concurrent requests across service instances.
                Optional<StoredVersion> current = repository.findLatestVersion(docId);
                if (!forceReindex && current.isPresent() && isUpToDate(current.get(), checksum, activeModel)) {
                    StoredVersion s = current.get();
                    return AtomicUpdateOutcome.skipped(s.version(), s.storedChunks());
                }

                boolean sameModel = current.isPresent()
                        && (current.get().embeddingModel() == null
                                || current.get().embeddingModel().equals(activeModel));
                boolean repairing = !forceReindex
                        && current.isPresent()
                        && current.get().checksum().equals(checksum)
                        && !current.get().isComplete()
                        && sameModel;
                int targetVersion = current.map(s -> repairing ? s.version() : s.version() + 1).orElse(1);
                if (repairing) {
                    log.warn("'{}' (doc_id={}) version {} is incomplete ({} of {} chunks), repairing atomically",
                            source, docId, targetVersion, current.get().storedChunks(), current.get().expectedChunks());
                }

                Instant ingestedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
                List<Document> documents = toDocuments(docId, targetVersion, source, checksum, chunks,
                        activeModel, ingestedAt);
                vectorStore.add(documents);

                int removed = 0;
                if (current.isPresent()) {
                    removed += repository.deleteOtherVersions(docId, targetVersion);
                    if (repairing) {
                        removed += repository.deleteExcessChunks(docId, targetVersion, documents.size());
                    }
                }

                if (manifestRepository != null) {
                    manifestRepository.upsert(new ManifestEntry(
                            docId, source, checksum, targetVersion, ingestedAt, activeModel, documents.size()));
                }

                return AtomicUpdateOutcome.written(targetVersion, documents.size(), removed);
            });
        } catch (RuntimeException e) {
            log.error("Atomic {} of '{}' (doc_id={}) failed and was rolled back; previous version remains intact: {}",
                    stored.isPresent() ? "update" : "ingestion", source, docId, rootCauseMessage(e));
            throw new StorageException("Embedding or storing the chunks of '" + source + "' failed: "
                    + rootCauseMessage(e), e);
        }

        if (outcome == null) {
            throw new StorageException("Transaction completed without an outcome for '" + source + "'", null);
        }
        if (outcome.skipped()) {
            log.info("Skipped '{}' (doc_id={}): unchanged after acquiring lock, version {} with {} chunks",
                    source, docId, outcome.version(), outcome.storedChunks());
            return skippedResult(docId, source, outcome.version(), checksum, outcome.storedChunks(), start);
        }

        IngestionStatus status = outcome.version() == 1 ? IngestionStatus.INGESTED : IngestionStatus.UPDATED;
        long duration = elapsedMs(start);
        log.info("{} '{}' (doc_id={}, version={}): {} page(s), {} chunk(s), {} old chunk(s) removed, "
                        + "model={}, {} ms", status == IngestionStatus.INGESTED ? "Ingested" : "Updated",
                source, docId, outcome.version(), pages.size(), outcome.storedChunks(), outcome.removedChunks(),
                activeModel, duration);
        return new IngestionResult(docId, source, status, outcome.version(), checksum, pages.size(),
                outcome.storedChunks(), duration,
                status == IngestionStatus.INGESTED
                        ? "Ingested " + outcome.storedChunks() + " chunks"
                        : "Updated to version " + outcome.version() + " with " + outcome.storedChunks() + " chunks");
    }

    private static boolean isUpToDate(StoredVersion stored, String checksum, String activeModel) {
        boolean sameModel = stored.embeddingModel() == null || stored.embeddingModel().equals(activeModel);
        return stored.checksum().equals(checksum) && stored.isComplete() && sameModel;
    }

    private static IngestionResult skippedResult(String docId, String source, int version, String checksum,
                                                 int storedChunks, long start) {
        return new IngestionResult(docId, source, IngestionStatus.SKIPPED_UNCHANGED, version, checksum,
                0, storedChunks, elapsedMs(start),
                "Unchanged since version " + version + ", nothing re-embedded");
    }

    private record AtomicUpdateOutcome(boolean skipped, int version, int storedChunks, int removedChunks) {

        static AtomicUpdateOutcome skipped(int version, int storedChunks) {
            return new AtomicUpdateOutcome(true, version, storedChunks, 0);
        }

        static AtomicUpdateOutcome written(int version, int storedChunks, int removedChunks) {
            return new AtomicUpdateOutcome(false, version, storedChunks, removedChunks);
        }
    }

    private record AtomicDeleteOutcome(int deletedChunks, long remainingChunks, OrphanCheckResult orphans) {
    }

    private static ChunkView toChunkView(Document doc) {
        var meta = doc.getMetadata();
        String text = doc.getText();
        return new ChunkView(
                doc.getId(),
                metadataString(meta.get(ChunkMetadata.DOC_ID)),
                metadataInt(meta.get(ChunkMetadata.VERSION)),
                metadataString(meta.get(ChunkMetadata.SOURCE)),
                metadataInt(meta.get(ChunkMetadata.PAGE)),
                metadataInt(meta.get(ChunkMetadata.PAGE_END)),
                metadataInt(meta.get(ChunkMetadata.CHUNK_INDEX)),
                metadataString(meta.get(ChunkMetadata.SECTION)),
                metadataString(meta.get(ChunkMetadata.CHECKSUM)),
                metadataString(meta.get(ChunkMetadata.EMBEDDING_MODEL)),
                text == null ? 0 : text.length(),
                text);
    }

    private static String metadataString(Object value) {
        return value == null ? null : value.toString();
    }

    private static Integer metadataInt(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.valueOf(s);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    List<Document> toDocuments(String docId, int version, String source, String checksum, List<TextChunk> chunks) {
        return toDocuments(docId, version, source, checksum, chunks,
                properties.embeddingModel(), Instant.now().truncatedTo(ChronoUnit.SECONDS));
    }

    List<Document> toDocuments(String docId, int version, String source, String checksum, List<TextChunk> chunks,
                               String embeddingModel, Instant ingestedAt) {
        String ingestedAtIso = ingestedAt.toString();
        List<Document> documents = new ArrayList<>(chunks.size());
        for (TextChunk chunk : chunks) {
            ChunkMetadata metadata = new ChunkMetadata(docId, version, source, chunk.pageStart(), chunk.pageEnd(),
                    chunk.index(), chunks.size(), checksum, chunk.section(), embeddingModel, ingestedAtIso);
            documents.add(Document.builder()
                    .id(DocumentIdentity.chunkId(docId, version, chunk.index()))
                    .text(chunk.text())
                    .metadata(metadata.toMap())
                    .build());
        }
        return documents;
    }

    private Optional<StoredVersion> findLatestVersion(String docId) {
        try {
            return repository.findLatestVersion(docId);
        } catch (DataAccessException e) {
            throw new StorageException("Could not read the vector store: " + rootCauseMessage(e), e);
        }
    }

    private String validateSource(String source) {
        try {
            return DocumentIdentity.normalizeSource(source);
        } catch (IllegalArgumentException e) {
            throw new InvalidDocumentException("A source name is required");
        }
    }

    private void validateContent(String source, byte[] content) {
        if (content == null || content.length == 0) {
            throw new InvalidDocumentException("File '" + source + "' is empty");
        }
        if (content.length > properties.maxFileSizeBytes()) {
            throw new InvalidDocumentException("File '" + source + "' is larger than the limit of "
                    + properties.maxFileSizeBytes() + " bytes");
        }
        if (!hasPdfHeader(content)) {
            throw new InvalidDocumentException("File '" + source + "' is not a PDF (missing %PDF- header)");
        }
    }

    static boolean hasPdfHeader(byte[] content) {
        int limit = Math.min(content.length, PDF_MAGIC_SEARCH_WINDOW) - PDF_MAGIC.length;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < PDF_MAGIC.length; j++) {
                if (content[i + j] != PDF_MAGIC[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private Path baseDirectory() {
        return Paths.get(properties.pdfDir()).toAbsolutePath().normalize();
    }

    private static boolean isPdfFileName(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    private static long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static String rootCauseMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }
}
