package com.edupulse.ingeststatic.ingest;

import java.util.List;

/**
 * Result of a full directory re-index (Story 1, Task 4).
 */
public record ReindexResult(
        String directory,
        String embeddingModel,
        int total,
        int reindexed,
        int failed,
        long durationMs,
        boolean reconciled,
        int driftCount,
        List<IngestionResult> results) {
}
