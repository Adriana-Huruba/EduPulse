package com.edupulse.ingestdynamic.web;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.edupulse.ingestdynamic.search.VersionedSearchService;

@RestController
@RequestMapping("/documents")
public class DocumentSearchController {

	private static final Logger log = LoggerFactory.getLogger(DocumentSearchController.class);

	static final int DEFAULT_TOP_K = 5;

	static final int MAX_TOP_K = 50;

	private static final int MAX_QUERY_LENGTH = 1000;

	private static final Pattern DOC_ID = Pattern.compile("[0-9a-f]{32}");

	private final VersionedSearchService searchService;

	public DocumentSearchController(VersionedSearchService searchService) {
		this.searchService = searchService;
	}

	/**
	 * Searches ingested chunks. Without {@code version} only the latest version of each
	 * document is searched; with it, that exact version is.
	 */
	@GetMapping("/search")
	public List<VersionedSearchService.Hit> search(@RequestParam("q") String query,
			@RequestParam(required = false) Integer version, @RequestParam(required = false) String docId,
			@RequestParam(defaultValue = "" + DEFAULT_TOP_K) int topK) {
		if (query.isBlank() || query.length() > MAX_QUERY_LENGTH) {
			throw new IllegalArgumentException("q must be 1 to " + MAX_QUERY_LENGTH + " characters");
		}
		if (version != null && version < 1) {
			throw new IllegalArgumentException("version must be 1 or higher");
		}
		if (docId != null && !DOC_ID.matcher(docId).matches()) {
			throw new IllegalArgumentException("docId must be 32 lowercase hex characters, as returned at ingestion");
		}
		if (topK < 1 || topK > MAX_TOP_K) {
			throw new IllegalArgumentException("topK must be between 1 and " + MAX_TOP_K);
		}
		return searchService.search(query.strip(), version, docId, topK);
	}

	@ExceptionHandler(IllegalArgumentException.class)
	@ResponseStatus(HttpStatus.BAD_REQUEST)
	public Map<String, String> invalidRequest(IllegalArgumentException ex) {
		log.warn("Rejected search request: {}", ex.getMessage());
		return Map.of("error", ex.getMessage());
	}

}
