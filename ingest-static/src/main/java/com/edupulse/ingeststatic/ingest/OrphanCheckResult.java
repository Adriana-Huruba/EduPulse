package com.edupulse.ingeststatic.ingest;

/**
 * Report from checking the {@code vector_store} table for orphaned vectors (Story 1, Task 3).
 *
 * @param totalOrphans            sum of all orphaned vector categories
 * @param missingDocIdCount       rows missing a non-blank {@code metadata.doc_id}
 * @param missingEmbeddingCount   rows with a {@code NULL} embedding vector
 * @param staleStaticVersionCount rows belonging to static documents (no {@code is_latest} flag)
 *                                whose version is older than the document's latest version
 * @param clean                   true when {@code totalOrphans == 0}
 * @param message                 human-readable summary
 */
public record OrphanCheckResult(
        long totalOrphans,
        long missingDocIdCount,
        long missingEmbeddingCount,
        long staleStaticVersionCount,
        boolean clean,
        String message) {

    public static OrphanCheckResult of(long missingDocIdCount, long missingEmbeddingCount, long staleStaticVersionCount) {
        long total = missingDocIdCount + missingEmbeddingCount + staleStaticVersionCount;
        boolean clean = total == 0;
        String message = clean
                ? "Orphan check passed: 0 leftover vectors found"
                : "Orphan check detected " + total + " leftover vector(s) (missingDocId=" + missingDocIdCount
                        + ", missingEmbedding=" + missingEmbeddingCount
                        + ", staleStaticVersion=" + staleStaticVersionCount + ")";
        return new OrphanCheckResult(total, missingDocIdCount, missingEmbeddingCount, staleStaticVersionCount,
                clean, message);
    }
}
