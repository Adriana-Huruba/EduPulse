package com.edupulse.ingestdynamic.ingest;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link DocumentVersions} on the shared {@code vector_store} table. The table is created by
 * {@code ingest-static}; this class only reads it and updates chunk metadata.
 */
@Repository
public class JdbcDocumentVersions implements DocumentVersions {

	private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

	private final JdbcTemplate jdbc;

	private final String table;

	public JdbcDocumentVersions(JdbcTemplate jdbc,
			@Value("${spring.ai.vectorstore.pgvector.schema-name:public}") String schema,
			@Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}") String tableName) {
		if (!IDENTIFIER.matcher(schema).matches() || !IDENTIFIER.matcher(tableName).matches()) {
			throw new IllegalArgumentException("Invalid vector store schema or table name: " + schema + "." + tableName);
		}
		this.jdbc = jdbc;
		this.table = schema + "." + tableName;
	}

	@Override
	public Optional<StoredVersion> findLatest(String docId) {
		String sql = "SELECT (metadata->>'version')::int AS version, metadata->>'checksum' AS checksum, "
				+ "COUNT(*) AS stored, MAX((metadata->>'chunk_count')::int) AS expected, "
				+ "bool_or(metadata->>'" + MetadataKeys.IS_LATEST + "' IS DISTINCT FROM 'false') AS live "
				+ "FROM " + table + " WHERE metadata->>'doc_id' = ? "
				+ "GROUP BY 1, 2 ORDER BY 1 DESC LIMIT 1";
		List<StoredVersion> rows = jdbc.query(sql, (rs, i) -> new StoredVersion(
				rs.getInt("version"), rs.getString("checksum"), rs.getInt("stored"), rs.getInt("expected"),
				rs.getBoolean("live")), docId);
		return rows.stream().findFirst();
	}

	@Override
	public int supersedeOlderVersions(String docId, int latestVersion, String validTo) {
		// The column is json (Spring AI's schema), which has no merge operator: go through jsonb.
		String sql = "UPDATE " + table + " SET metadata = (metadata::jsonb || "
				+ "jsonb_build_object('" + MetadataKeys.IS_LATEST + "', false, '" + MetadataKeys.VALID_TO
				+ "', ?::text))::json "
				+ "WHERE metadata->>'doc_id' = ? AND (metadata->>'version')::int < ? "
				+ "AND metadata->>'" + MetadataKeys.IS_LATEST + "' IS DISTINCT FROM 'false'";
		return jdbc.update(sql, validTo, docId, latestVersion);
	}

}
