package com.edupulse.ingestdynamic.ingest;

/**
 * Outcome for one requested source.
 *
 * @param url the requested URL
 * @param status OK, PARTIAL (some files of a repository failed) or FAILED
 * @param documents number of documents for which a new version was stored (a repository can yield several)
 * @param unchanged number of documents skipped because their content has not changed since the stored version
 * @param chunks number of chunks stored
 * @param version the version now stored, for a single-document source; null for a repository
 * @param error what went wrong, or null
 */
public record SourceResult(String url, Status status, int documents, int unchanged, int chunks, Integer version,
		String error) {

	public enum Status {
		OK, PARTIAL, FAILED
	}

	public static SourceResult failed(String url, String error) {
		return new SourceResult(url, Status.FAILED, 0, 0, 0, null, error);
	}

}
