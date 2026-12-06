package com.edupulse.retrievalpre;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class ChunkSearchRepository {

    static final int RESULT_LIMIT = 20;

    private static final String MATCHING_CHUNKS = """
            WITH search AS (SELECT %s AS terms)
            SELECT id, content, metadata->>'doc_id' AS doc_id, metadata->>'source' AS source,
                   metadata->>'version' AS version, metadata->>'page' AS page,
                   metadata->>'chunk_index' AS chunk_index
              FROM vector_store CROSS JOIN search
             WHERE to_tsvector('simple', content) @@ search.terms
            """;

    private final JdbcTemplate jdbc;

    ChunkSearchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Chunk> search(String query, MetadataFilter filter) {
        return search(List.of(List.of(query)), filter, null);
    }

    List<Chunk> search(List<List<String>> groups, MetadataFilter filter, Duration timeout) {
        List<Object> parameters = new ArrayList<>();
        var terms = new StringJoiner(" && ");
        for (List<String> group : groups) {
            var alternatives = new StringJoiner(" || ", "(", ")");
            for (String term : group) {
                alternatives.add("plainto_tsquery('simple', ?)");
                parameters.add(term);
            }
            terms.add(alternatives.toString());
        }
        var sql = new StringBuilder(MATCHING_CHUNKS.formatted(terms));
        boolean historicalFilter = filter.conditions().stream().anyMatch(condition ->
                condition.field() == MetadataFilter.Field.VERSION || condition.field() == MetadataFilter.Field.IS_LATEST);
        if (!historicalFilter) {
            sql.append(" AND metadata->>'is_latest' IS DISTINCT FROM 'false'\n");
        }
        if (!filter.conditions().isEmpty()) {
            var conditions = new StringJoiner(" " + filter.mode().name() + " ", " AND (", ")\n");
            for (MetadataFilter.Condition condition : filter.conditions()) {
                conditions.add("(" + predicate(condition) + ")");
                parameters.add(condition.value());
            }
            sql.append(conditions);
        }
        sql.append(" ORDER BY ts_rank(to_tsvector('simple', content), search.terms) DESC, id LIMIT ").append(RESULT_LIMIT);

        return jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql.toString());
            try {
                if (timeout != null) {
                    statement.setQueryTimeout(Math.toIntExact(timeout.toSeconds() + 1));
                }
                for (int i = 0; i < parameters.size(); i++) {
                    statement.setObject(i + 1, parameters.get(i));
                }
                return statement;
            } catch (SQLException ex) {
                statement.close();
                throw ex;
            }
        }, (row, index) -> new Chunk(row.getString("id"), row.getString("content"), row.getString("doc_id"),
                row.getString("source"), readInteger(row, "version"), readInteger(row, "page"),
                readInteger(row, "chunk_index")));
    }

    private static Integer readInteger(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String predicate(MetadataFilter.Condition condition) {
        MetadataFilter.Field field = condition.field();
        String value = "metadata->'" + field.key + "'";
        String operator = " " + condition.operator().sql + " ";
        return switch (field.type) {
            case TEXT -> "jsonb_typeof((" + value + ")::jsonb) = 'string' AND "
                    + "metadata->>'" + field.key + "'" + operator + "?";
            case INTEGER -> "jsonb_typeof((" + value + ")::jsonb) = 'number' AND "
                    + "(" + value + ")::jsonb" + operator + "to_jsonb(CAST(? AS integer))";
            case BOOLEAN -> "jsonb_typeof((" + value + ")::jsonb) = 'boolean' AND "
                    + "(" + value + ")::jsonb" + operator + "to_jsonb(CAST(? AS boolean))";
        };
    }

    record Chunk(String id, String content, String docId, String source, Integer version, Integer page,
                 Integer chunkIndex) {}
}
