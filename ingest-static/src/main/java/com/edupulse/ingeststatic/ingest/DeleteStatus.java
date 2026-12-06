package com.edupulse.ingeststatic.ingest;

/** Outcome of deleting a document by {@code doc_id}. */
public enum DeleteStatus {
    /** All chunks belonging to the {@code doc_id} were removed. */
    DELETED,
    /** No chunks existed for the {@code doc_id}; the operation completed safely with no changes. */
    NOT_FOUND
}
