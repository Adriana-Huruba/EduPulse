package com.edupulse.retrievalpre;

import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SearchController {

    private static final Logger log = LoggerFactory.getLogger(SearchController.class);
    private static final Set<String> PARAMETERS = Set.of("q", "filter", "filterMode", "expand");

    private final QueryNormalizer normalizer;
    private final QuerySearchService searchService;

    SearchController(QueryNormalizer normalizer, QuerySearchService searchService) {
        this.normalizer = normalizer;
        this.searchService = searchService;
    }

    @GetMapping("/search")
    SearchResponse search(@RequestParam MultiValueMap<String, String> parameters) {
        if (!PARAMETERS.containsAll(parameters.keySet())) {
            throw new MetadataFilter.InvalidFilter("Unknown parameter. Use q, filter, filterMode or expand.");
        }
        String original = single(parameters.get("q"));
        MetadataFilter filter = MetadataFilter.parse(parameters.get("filter"), filterMode(parameters.get("filterMode")));
        String normalized = normalizer.normalize(original);
        log.info("Search query=\"{}\", filterCount={}", QueryNormalizer.logValue(original), filter.conditions().size());
        return new SearchResponse(normalized, searchService.search(normalized, filter, expand(parameters.get("expand"))));
    }

    @GetMapping("/search/candidates")
    CandidateBatch candidates(@RequestParam MultiValueMap<String, String> parameters) {
        SearchResponse result = search(parameters);
        return new CandidateBatch(result.normalizedQuery(), result.results());
    }

    @ExceptionHandler(MetadataFilter.InvalidFilter.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    FilterError invalidFilter(MetadataFilter.InvalidFilter error) {
        log.warn("Rejected metadata filter: {}", error.getMessage());
        return new FilterError("invalid_filter", error.getMessage(), List.of(MetadataFilter.VALID_FIELDS.split(", ")));
    }

    @ExceptionHandler(QueryNormalizer.InvalidQuery.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    QueryError invalidQuery(QueryNormalizer.InvalidQuery error) {
        log.warn("Rejected search query: {}", error.getMessage());
        return new QueryError("invalid_query", error.getMessage());
    }

    private static String single(List<String> queries) {
        if (queries == null || queries.size() != 1) {
            throw new QueryNormalizer.InvalidQuery("Provide q exactly once.");
        }
        return queries.getFirst();
    }

    private static boolean expand(List<String> values) {
        if (values == null) {
            return true;
        }
        if (values.size() != 1 || !Set.of("true", "false").contains(values.getFirst())) {
            throw new QueryNormalizer.InvalidQuery("expand must be true or false and appear at most once.");
        }
        return Boolean.parseBoolean(values.getFirst());
    }

    private static String filterMode(List<String> modes) {
        if (modes == null) {
            return null;
        }
        if (modes.size() != 1) {
            throw new MetadataFilter.InvalidFilter("Provide filterMode at most once.");
        }
        return modes.getFirst();
    }

    record SearchResponse(String normalizedQuery, List<ChunkSearchRepository.Chunk> results) {}

    record CandidateBatch(String query, List<ChunkSearchRepository.Chunk> candidates) {}

    record FilterError(String code, String message, List<String> validFields) {}

    record QueryError(String code, String message) {}
}
