package com.edupulse.ingestdynamic.search;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;

import com.edupulse.ingestdynamic.ingest.MetadataKeys;

/**
 * Similarity search that is aware of document versions. By default only the latest version
 * of every document is searched; an explicit version returns that version's content instead.
 */
@Service
public class VersionedSearchService {

	private static final Logger log = LoggerFactory.getLogger(VersionedSearchService.class);

	/** One matching chunk. {@code validTo} is null on the latest version. */
	public record Hit(String id, String content, Double score, String docId, Integer version, Boolean isLatest,
			String validFrom, String validTo, String sourceUrl) {

		static Hit of(Document document) {
			var metadata = document.getMetadata();
			return new Hit(document.getId(), document.getText(), document.getScore(),
					text(metadata.get(MetadataKeys.DOC_ID)), number(metadata.get(MetadataKeys.VERSION)),
					metadata.get(MetadataKeys.IS_LATEST) instanceof Boolean b ? b : null,
					text(metadata.get(MetadataKeys.VALID_FROM)), text(metadata.get(MetadataKeys.VALID_TO)),
					text(metadata.get(MetadataKeys.SOURCE_URL)));
		}

		private static String text(Object value) {
			return value == null ? null : value.toString();
		}

		private static Integer number(Object value) {
			return value instanceof Number n ? n.intValue() : null;
		}

	}

	private final VectorStore vectorStore;

	public VersionedSearchService(VectorStore vectorStore) {
		this.vectorStore = vectorStore;
	}

	/**
	 * @param version the version to search; null means the latest version of each document
	 * @param docId restricts the search to one document; null searches all of them
	 */
	public List<Hit> search(String query, Integer version, String docId, int topK) {
		FilterExpressionBuilder b = new FilterExpressionBuilder();
		FilterExpressionBuilder.Op versionFilter = version == null ? b.eq(MetadataKeys.IS_LATEST, true)
				: b.eq(MetadataKeys.VERSION, version);
		Filter.Expression filter = (docId == null ? versionFilter : b.and(b.eq(MetadataKeys.DOC_ID, docId), versionFilter))
				.build();

		List<Document> documents = vectorStore
				.similaritySearch(SearchRequest.builder().query(query).topK(topK).filterExpression(filter).build());
		log.info("Search returned {} chunks (version={}, docId={}, topK={})", documents.size(),
				version == null ? "latest" : version, docId, topK);
		return documents.stream().map(Hit::of).toList();
	}

}
