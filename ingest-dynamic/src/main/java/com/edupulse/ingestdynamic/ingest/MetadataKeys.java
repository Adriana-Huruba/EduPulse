package com.edupulse.ingestdynamic.ingest;

/**
 * Metadata keys attached to every chunk stored in the vector store.
 *
 * The first six are the shared schema from Story 1 and must stay identical across all
 * services, because retrieval filters on them. The rest are specific to Story 2.
 */
public final class MetadataKeys {

	public static final String DOC_ID = "doc_id";
	public static final String VERSION = "version";
	public static final String SOURCE = "source";
	public static final String PAGE = "page";
	public static final String CHUNK_INDEX = "chunk_index";
	public static final String CHECKSUM = "checksum";

	/** Story 2: the URL the content was fetched from. */
	public static final String SOURCE_URL = "source_url";
	/** Story 2: ISO-8601 instant at which the content was fetched. */
	public static final String FETCH_DATE = "fetch_date";

	/** Story 2, versioning: true on the newest version of a document, false on older ones. */
	public static final String IS_LATEST = "is_latest";
	/** Story 2, versioning: ISO-8601 instant from which this version is the valid one (its fetch date). */
	public static final String VALID_FROM = "valid_from";
	/** Story 2, versioning: ISO-8601 instant at which a newer version replaced this one. Absent on the latest. */
	public static final String VALID_TO = "valid_to";
	/** Number of chunks in this version of the document; detects a version that was only partly written. */
	public static final String CHUNK_COUNT = "chunk_count";

	private MetadataKeys() {
	}

}
