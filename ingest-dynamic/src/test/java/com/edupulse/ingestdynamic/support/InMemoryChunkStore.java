package com.edupulse.ingestdynamic.support;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import com.edupulse.ingestdynamic.ingest.DocumentVersions;
import com.edupulse.ingestdynamic.ingest.MetadataKeys;

/**
 * A stand-in for the pgvector table that behaves like it for what versioning needs: chunk
 * upserts by id, metadata filters on search, and the version bookkeeping queries. There are
 * no embeddings, so a search returns the chunks that pass the filter in insertion order.
 */
public class InMemoryChunkStore implements VectorStore, DocumentVersions {

	private final Map<String, Document> chunks = new LinkedHashMap<>();

	private final Map<String, Map<String, Object>> metadata = new HashMap<>();

	private boolean failNextAdd;

	private boolean failNextSupersede;

	/** The next {@code add} throws, as a database or embedding outage would. */
	public void failNextAdd() {
		failNextAdd = true;
	}

	/** The next {@code supersedeOlderVersions} throws. */
	public void failNextSupersede() {
		failNextSupersede = true;
	}

	/** Simulates a version that was only partly written. */
	public synchronized void remove(String id) {
		chunks.remove(id);
		metadata.remove(id);
	}

	public synchronized List<Document> all() {
		return chunks.values().stream().map(this::current).toList();
	}

	public synchronized List<Document> ofVersion(String docId, int version) {
		return all().stream()
				.filter(d -> docId.equals(d.getMetadata().get(MetadataKeys.DOC_ID)))
				.filter(d -> Integer.valueOf(version).equals(d.getMetadata().get(MetadataKeys.VERSION)))
				.toList();
	}

	@Override
	public synchronized void add(List<Document> documents) {
		if (failNextAdd) {
			failNextAdd = false;
			throw new IllegalStateException("simulated vector store outage");
		}
		for (Document document : documents) {
			chunks.put(document.getId(), document);
			metadata.put(document.getId(), new HashMap<>(document.getMetadata()));
		}
	}

	@Override
	public void delete(List<String> idList) {
		idList.forEach(this::remove);
	}

	@Override
	public void delete(Filter.Expression filterExpression) {
		throw new UnsupportedOperationException();
	}

	@Override
	public synchronized List<Document> similaritySearch(SearchRequest request) {
		List<Document> hits = new ArrayList<>();
		for (Document stored : chunks.values()) {
			Document document = current(stored);
			if (request.getFilterExpression() == null || matches(request.getFilterExpression(), document.getMetadata())) {
				hits.add(document);
			}
		}
		return hits.size() > request.getTopK() ? hits.subList(0, request.getTopK()) : hits;
	}

	@Override
	public synchronized Optional<StoredVersion> findLatest(String docId) {
		Map<Integer, List<Map<String, Object>>> byVersion = new HashMap<>();
		for (Map<String, Object> m : metadata.values()) {
			if (docId.equals(m.get(MetadataKeys.DOC_ID))) {
				byVersion.computeIfAbsent((Integer) m.get(MetadataKeys.VERSION), v -> new ArrayList<>()).add(m);
			}
		}
		return byVersion.keySet().stream().max(Integer::compare).map(version -> {
			List<Map<String, Object>> rows = byVersion.get(version);
			Map<String, Object> first = rows.get(0);
			int expected = first.get(MetadataKeys.CHUNK_COUNT) instanceof Integer n ? n : 0;
			boolean live = rows.stream().anyMatch(m -> !Boolean.FALSE.equals(m.get(MetadataKeys.IS_LATEST)));
			return new StoredVersion(version, (String) first.get(MetadataKeys.CHECKSUM), rows.size(), expected, live);
		});
	}

	@Override
	public synchronized int supersedeOlderVersions(String docId, int latestVersion, String validTo) {
		if (failNextSupersede) {
			failNextSupersede = false;
			throw new IllegalStateException("simulated database failure");
		}
		int changed = 0;
		for (Map<String, Object> m : metadata.values()) {
			if (docId.equals(m.get(MetadataKeys.DOC_ID)) && (Integer) m.get(MetadataKeys.VERSION) < latestVersion
					&& !Boolean.FALSE.equals(m.get(MetadataKeys.IS_LATEST))) {
				m.put(MetadataKeys.IS_LATEST, false);
				m.put(MetadataKeys.VALID_TO, validTo);
				changed++;
			}
		}
		return changed;
	}

	@Override
	public String getName() {
		return "in-memory";
	}

	private Document current(Document stored) {
		return Document.builder().id(stored.getId()).text(stored.getText()).metadata(metadata.get(stored.getId())).build();
	}

	private static boolean matches(Filter.Operand operand, Map<String, Object> metadata) {
		if (operand instanceof Filter.Group group) {
			return matches(group.content(), metadata);
		}
		Filter.Expression expression = (Filter.Expression) operand;
		return switch (expression.type()) {
			case AND -> matches(expression.left(), metadata) && matches(expression.right(), metadata);
			case OR -> matches(expression.left(), metadata) || matches(expression.right(), metadata);
			case EQ -> Objects.equals(metadata.get(((Filter.Key) expression.left()).key()),
					((Filter.Value) expression.right()).value());
			case NE -> !Objects.equals(metadata.get(((Filter.Key) expression.left()).key()),
					((Filter.Value) expression.right()).value());
			default -> throw new UnsupportedOperationException("Filter " + expression.type());
		};
	}

}
