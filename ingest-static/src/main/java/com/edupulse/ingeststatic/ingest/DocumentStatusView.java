package com.edupulse.ingeststatic.ingest;

/**
 * Current stored state of a document in the vector store.
 *
 * @param docId          stable document identifier
 * @param version        latest stored version number
 * @param checksum       SHA-256 checksum of the latest stored version
 * @param storedChunks   number of chunks currently stored for this document
 * @param expectedChunks chunk count recorded in metadata when the version was written
 * @param complete       true when {@code storedChunks == expectedChunks} and at least one chunk exists
 */
public record DocumentStatusView(
        String docId,
        int version,
        String checksum,
        int storedChunks,
        int expectedChunks,
        boolean complete) {

    public static DocumentStatusView of(String docId, ChunkRepository.StoredVersion stored) {
        return new DocumentStatusView(
                docId,
                stored.version(),
                stored.checksum(),
                stored.storedChunks(),
                stored.expectedChunks(),
                stored.isComplete());
    }
}
