package com.edupulse.ingeststatic.ingest;

import java.time.Instant;

/**
 * Single record in the {@code ingestion_manifest} table (Story 1, Task 4):
 * logs what was ingested, when, and with which embedding model version.
 */
public record ManifestEntry(
        String docId,
        String source,
        String checksum,
        int version,
        Instant timestamp,
        String embeddingModel,
        int chunkCount) {
}
