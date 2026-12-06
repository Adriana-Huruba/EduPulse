package com.edupulse.ingeststatic.ingest;

/**
 * Result of deleting all chunks for a {@code doc_id} (Story 1, Task 3).
 *
 * @param docId           target document id
 * @param status          {@link DeleteStatus#DELETED} or {@link DeleteStatus#NOT_FOUND}
 * @param deletedChunks   number of chunks removed from the vector store
 * @param remainingChunks chunks still present for this {@code doc_id} after deletion (0 on success)
 * @param orphanedVectors total orphaned vectors reported by the post-delete orphan check
 * @param durationMs      processing time in milliseconds
 * @param message         human-readable summary
 */
public record DeleteResult(
        String docId,
        DeleteStatus status,
        int deletedChunks,
        long remainingChunks,
        long orphanedVectors,
        long durationMs,
        String message) {
}
