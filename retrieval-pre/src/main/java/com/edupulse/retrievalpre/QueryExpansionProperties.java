package com.edupulse.retrievalpre;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.query-expansion")
record QueryExpansionProperties(boolean enabled, int variants, Duration maxAddedLatency,
                                int maxOutputTokens, int maxTotalTokens, URI baseUrl, String model) {

    QueryExpansionProperties {
        if (variants < 1 || variants > 6) {
            throw new IllegalArgumentException("Query expansion requires 1 to 6 variants.");
        }
        if (maxAddedLatency == null || maxAddedLatency.isNegative() || maxAddedLatency.isZero()
                || maxAddedLatency.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Query expansion latency must be positive and at most 30 seconds.");
        }
        if (maxOutputTokens < 1 || maxTotalTokens <= maxOutputTokens || maxTotalTokens > 8192) {
            throw new IllegalArgumentException("Query expansion requires 0 < output tokens < total tokens <= 8192.");
        }
        if (baseUrl == null || baseUrl.getHost() == null
                || !("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))
                || model == null || model.isBlank()) {
            throw new IllegalArgumentException("Query expansion requires an HTTP base URL and a model name.");
        }
    }
}
