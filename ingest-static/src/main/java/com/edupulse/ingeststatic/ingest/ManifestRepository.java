package com.edupulse.ingeststatic.ingest;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Persistence layer for the {@code ingestion_manifest} table (Story 1, Task 4).
 *
 * <p>Uses the same {@link JdbcTemplate} / {@code DataSource} as {@link ChunkRepository} and
 * {@code PgVectorStore}, so manifest upserts and deletes participate in the exact same
 * PostgreSQL transaction as chunk writes and deletes.
 */
@Repository
public class ManifestRepository {

    private static final Logger log = LoggerFactory.getLogger(ManifestRepository.class);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private final JdbcTemplate jdbc;
    private final String table;

    public ManifestRepository(JdbcTemplate jdbc,
                              @Value("${spring.ai.vectorstore.pgvector.schema-name:public}") String schema,
                              @Value("${app.ingest.manifest-table:ingestion_manifest}") String tableName) {
        if (!IDENTIFIER.matcher(schema).matches() || !IDENTIFIER.matcher(tableName).matches()) {
            throw new IllegalArgumentException("Invalid manifest schema or table name: " + schema + "." + tableName);
        }
        this.jdbc = jdbc;
        this.table = schema + "." + tableName;
    }

    /** Creates the {@code ingestion_manifest} table on application startup if it does not exist. */
    @EventListener(ApplicationReadyEvent.class)
    public void ensureSchema() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + table + " ("
                + "doc_id VARCHAR(64) PRIMARY KEY, "
                + "source TEXT NOT NULL, "
                + "checksum VARCHAR(64) NOT NULL, "
                + "version INTEGER NOT NULL, "
                + "ingested_at TIMESTAMPTZ NOT NULL, "
                + "embedding_model VARCHAR(128) NOT NULL, "
                + "chunk_count INTEGER NOT NULL"
                + ")");
        log.info("Ingestion manifest table ensured: {}", table);
    }

    /** Inserts or updates the manifest entry for a document. */
    public void upsert(ManifestEntry entry) {
        jdbc.update("INSERT INTO " + table
                        + " (doc_id, source, checksum, version, ingested_at, embedding_model, chunk_count) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (doc_id) DO UPDATE SET "
                        + "source = EXCLUDED.source, "
                        + "checksum = EXCLUDED.checksum, "
                        + "version = EXCLUDED.version, "
                        + "ingested_at = EXCLUDED.ingested_at, "
                        + "embedding_model = EXCLUDED.embedding_model, "
                        + "chunk_count = EXCLUDED.chunk_count",
                entry.docId(),
                entry.source(),
                entry.checksum(),
                entry.version(),
                Timestamp.from(entry.timestamp()),
                entry.embeddingModel(),
                entry.chunkCount());
    }

    /** Removes the manifest entry for {@code docId}. Returns the number of deleted rows (0 or 1). */
    public int deleteByDocId(String docId) {
        return jdbc.update("DELETE FROM " + table + " WHERE doc_id = ?", docId);
    }

    public Optional<ManifestEntry> findByDocId(String docId) {
        List<ManifestEntry> rows = jdbc.query(
                "SELECT doc_id, source, checksum, version, ingested_at, embedding_model, chunk_count FROM " + table
                        + " WHERE doc_id = ?",
                ManifestRepository::mapEntry, docId);
        return rows.stream().findFirst();
    }

    public List<ManifestEntry> findAll() {
        return jdbc.query(
                "SELECT doc_id, source, checksum, version, ingested_at, embedding_model, chunk_count FROM " + table
                        + " ORDER BY ingested_at DESC, doc_id",
                ManifestRepository::mapEntry);
    }

    private static ManifestEntry mapEntry(ResultSet rs, int rowNum) throws SQLException {
        Timestamp ts = rs.getTimestamp("ingested_at");
        Instant instant = ts == null ? Instant.EPOCH : ts.toInstant();
        return new ManifestEntry(
                rs.getString("doc_id"),
                rs.getString("source"),
                rs.getString("checksum"),
                rs.getInt("version"),
                instant,
                rs.getString("embedding_model"),
                rs.getInt("chunk_count"));
    }
}
