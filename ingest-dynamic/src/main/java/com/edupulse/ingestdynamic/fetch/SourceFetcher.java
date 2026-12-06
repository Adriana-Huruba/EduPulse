package com.edupulse.ingestdynamic.fetch;

/**
 * The single place where ingestion makes outbound HTTP requests. Every security control on
 * fetching (URL policy, size, timeout, content type) lives behind this interface, and tests
 * can swap it.
 */
public interface SourceFetcher {

	/**
	 * Downloads a document: a page, PDF or text file. The response must have one of the
	 * configured document content types.
	 *
	 * @throws FetchException if the resource cannot be fetched or is not allowed
	 */
	FetchedResource fetch(String url);

	/**
	 * Downloads a JSON API response (the GitHub file list). Same URL policy, size and time
	 * limits as {@link #fetch}, but the response must be {@code application/json}.
	 *
	 * @throws FetchException if the resource cannot be fetched or is not allowed
	 */
	FetchedResource fetchJson(String url);

}
