package com.edupulse.ingestdynamic.ingest;

import java.util.Optional;

/**
 * Version bookkeeping on the chunks already stored for a document. New chunks are written
 * through the Spring AI {@code VectorStore}; this is the part it cannot do: finding what
 * version is stored and flagging older versions as no longer the latest.
 */
public interface DocumentVersions {

	/**
	 * The highest stored version of a document.
	 *
	 * @param version highest version found
	 * @param checksum checksum of the content of that version
	 * @param storedChunks chunks of that version actually present
	 * @param expectedChunks chunk count recorded when the version was written, 0 if unknown
	 * @param live false when the version was retired (the source was deleted), so searches skip it
	 */
	record StoredVersion(int version, String checksum, int storedChunks, int expectedChunks, boolean live) {

		/** False when a previous ingestion stopped before all chunks of the version were written. */
		public boolean isComplete() {
			return storedChunks > 0 && (expectedChunks == 0 || storedChunks >= expectedChunks);
		}

	}

	Optional<StoredVersion> findLatest(String docId);

	/**
	 * Marks every chunk of the document older than {@code latestVersion} as
	 * {@code is_latest=false} with a {@code valid_to}. Chunks already marked are left alone, so
	 * calling this again is harmless.
	 *
	 * @return the number of chunks that were newly marked
	 */
	int supersedeOlderVersions(String docId, int latestVersion, String validTo);

	/**
	 * Retires a document whose source was deleted: every version is flagged
	 * {@code is_latest=false}, so default searches no longer return it, but the chunks stay
	 * and can still be found with an explicit version.
	 *
	 * @return the number of chunks that were newly marked
	 */
	default int retireAll(String docId, String validTo) {
		return supersedeOlderVersions(docId, Integer.MAX_VALUE, validTo);
	}

}
