package com.edupulse.ingeststatic.ingest;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read and housekeeping queries on the Spring AI {@code vector_store} table, keyed by the chunk
 * metadata. Writes of new chunks (with embeddings) go through Spring AI's {@code VectorStore}.
 */
@Repository
public class ChunkRepository {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private static final String CHUNK_COLUMNS = """
            id::text AS id, content,
            metadata->>'doc_id' AS doc_id,
            (metadata->>'version')::int AS version,
            metadata->>'source' AS source,
            (metadata->>'page')::int AS page,
            (metadata->>'page_end')::int AS page_end,
            (metadata->>'chunk_index')::int AS chunk_index,
            metadata->>'section' AS section,
            metadata->>'checksum' AS checksum,
            metadata->>'embedding_model' AS embedding_model
            """;

    private final JdbcTemplate jdbc;
    private final String table;

    public ChunkRepository(JdbcTemplate jdbc,
                           @Value("${spring.ai.vectorstore.pgvector.schema-name:public}") String schema,
                           @Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}") String tableName) {
        if (!IDENTIFIER.matcher(schema).matches() || !IDENTIFIER.matcher(tableName).matches()) {
            throw new IllegalArgumentException("Invalid vector store schema or table name: " + schema + "." + tableName);
        }
        this.jdbc = jdbc;
        this.table = schema + "." + tableName;
    }

    /**
     * Latest stored version of a document.
     *
     * @param version        highest version found
     * @param checksum       checksum of that version
     * @param storedChunks   chunks of that version actually present
     * @param expectedChunks chunk count recorded in the metadata when the version was written
     * @param embeddingModel embedding model recorded in the metadata (may be null for legacy chunks)
     */
    public record StoredVersion(int version, String checksum, int storedChunks, int expectedChunks,
                                String embeddingModel) {

        public StoredVersion(int version, String checksum, int storedChunks, int expectedChunks) {
            this(version, checksum, storedChunks, expectedChunks, null);
        }

        /** False when a previous ingestion stopped before all chunks were written. */
        public boolean isComplete() {
            return storedChunks > 0 && storedChunks == expectedChunks;
        }
    }

    /**
     * Aggregated view of one static document in {@code vector_store}, used for manifest reconciliation.
     */
    public record VectorDocumentSummary(
            String docId,
            String source,
            String checksum,
            int version,
            String embeddingModel,
            int chunkCount) {
    }

    public Optional<StoredVersion> findLatestVersion(String docId) {
        String sql = "SELECT (metadata->>'version')::int AS version, metadata->>'checksum' AS checksum, "
                + "COUNT(*) AS stored, MAX((metadata->>'chunk_count')::int) AS expected, "
                + "MAX(metadata->>'embedding_model') AS embedding_model "
                + "FROM " + table + " WHERE metadata->>'doc_id' = ? "
                + "GROUP BY 1, 2 ORDER BY 1 DESC LIMIT 1";
        List<StoredVersion> rows = jdbc.query(sql, (rs, i) -> new StoredVersion(
                rs.getInt("version"), rs.getString("checksum"), rs.getInt("stored"), rs.getInt("expected"),
                rs.getString("embedding_model")), docId);
        return rows.stream().findFirst();
    }

    /**
     * Summarizes all static documents (rows without {@code is_latest}) currently stored in
     * {@code vector_store}, grouped by {@code doc_id}, for reconciliation against the manifest.
     */
    public List<VectorDocumentSummary> findStaticDocumentSummaries() {
        String sql = "SELECT metadata->>'doc_id' AS doc_id, "
                + "MAX(metadata->>'source') AS source, "
                + "MAX(metadata->>'checksum') AS checksum, "
                + "MAX((metadata->>'version')::int) AS version, "
                + "MAX(metadata->>'embedding_model') AS embedding_model, "
                + "COUNT(*) AS chunk_count "
                + "FROM " + table + " "
                + "WHERE metadata->>'doc_id' IS NOT NULL "
                + "AND btrim(metadata->>'doc_id') <> '' "
                + "AND metadata->>'is_latest' IS NULL "
                + "GROUP BY metadata->>'doc_id' "
                + "ORDER BY metadata->>'doc_id'";
        return jdbc.query(sql, (rs, i) -> new VectorDocumentSummary(
                rs.getString("doc_id"),
                rs.getString("source"),
                rs.getString("checksum"),
                rs.getInt("version"),
                rs.getString("embedding_model"),
                rs.getInt("chunk_count")));
    }

    /**
     * Acquires a PostgreSQL transaction-scoped advisory lock for {@code docId}.
     *
     * <p>Must be called inside an active database transaction. Serializes concurrent updates to the
     * same document even across multiple service instances, and is automatically released when the
     * transaction commits or rolls back.
     */
    public void lockDocument(String docId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?))", Object.class, docId);
    }

    /**
     * Removes every chunk of the document whose version differs from {@code keepVersion}
     * (including any corrupted rows missing a version field).
     */
    public int deleteOtherVersions(String docId, int keepVersion) {
        return jdbc.update("DELETE FROM " + table
                + " WHERE metadata->>'doc_id' = ? AND (metadata->>'version')::int IS DISTINCT FROM ?",
                docId, keepVersion);
    }

    /**
     * Removes any chunks of {@code version} with {@code chunk_index >= expectedChunks}.
     * Used when repairing an incomplete version whose chunk count changed.
     */
    public int deleteExcessChunks(String docId, int version, int expectedChunks) {
        return jdbc.update("DELETE FROM " + table
                + " WHERE metadata->>'doc_id' = ? AND (metadata->>'version')::int = ? "
                + "AND (metadata->>'chunk_index')::int >= ?",
                docId, version, expectedChunks);
    }

    /** Removes every chunk belonging to {@code docId}. Returns the number of rows deleted. */
    public int deleteByDocId(String docId) {
        return jdbc.update("DELETE FROM " + table + " WHERE metadata->>'doc_id' = ?", docId);
    }

    /**
     * Checks the {@code vector_store} table for orphaned vectors:
     * rows without a valid {@code doc_id}, rows with a {@code NULL} embedding, or stale
     * older-version chunks belonging to static documents (rows without {@code is_latest}).
     */
    public OrphanCheckResult checkOrphanedVectors() {
        long missingDocId = queryCount("SELECT COUNT(*) FROM " + table
                + " WHERE metadata IS NULL OR metadata->>'doc_id' IS NULL OR btrim(metadata->>'doc_id') = ''");
        long missingEmbedding = queryCount("SELECT COUNT(*) FROM " + table + " WHERE embedding IS NULL");
        long staleStaticVersions = queryCount("SELECT COUNT(*) FROM " + table + " v "
                + "WHERE v.metadata->>'doc_id' IS NOT NULL AND btrim(v.metadata->>'doc_id') <> '' "
                + "AND v.metadata->>'is_latest' IS NULL "
                + "AND v.metadata->>'version' ~ '^[0-9]+$' "
                + "AND (v.metadata->>'version')::int < ("
                + "SELECT MAX((v2.metadata->>'version')::int) FROM " + table + " v2 "
                + "WHERE v2.metadata->>'doc_id' = v.metadata->>'doc_id' "
                + "AND v2.metadata->>'is_latest' IS NULL "
                + "AND v2.metadata->>'version' ~ '^[0-9]+$')");
        return OrphanCheckResult.of(missingDocId, missingEmbedding, staleStaticVersions);
    }

    public long countByDocId(String docId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE metadata->>'doc_id' = ?", Long.class, docId);
        return count == null ? 0 : count;
    }

    private long queryCount(String sql) {
        Long count = jdbc.queryForObject(sql, Long.class);
        return count == null ? 0 : count;
    }

    public List<ChunkView> findByDocId(String docId) {
        return jdbc.query("SELECT " + CHUNK_COLUMNS + " FROM " + table
                        + " WHERE metadata->>'doc_id' = ? ORDER BY version, chunk_index",
                ChunkRepository::mapChunk, docId);
    }

    public List<ChunkView> randomSample(int size) {
        return jdbc.query("SELECT " + CHUNK_COLUMNS + " FROM " + table + " ORDER BY random() LIMIT ?",
                ChunkRepository::mapChunk, size);
    }

    private static ChunkView mapChunk(ResultSet rs, int rowNum) throws SQLException {
        String content = rs.getString("content");
        return new ChunkView(
                rs.getString("id"),
                rs.getString("doc_id"),
                rs.getObject("version", Integer.class),
                rs.getString("source"),
                rs.getObject("page", Integer.class),
                rs.getObject("page_end", Integer.class),
                rs.getObject("chunk_index", Integer.class),
                rs.getString("section"),
                rs.getString("checksum"),
                rs.getString("embedding_model"),
                content == null ? 0 : content.length(),
                content);
    }
}
