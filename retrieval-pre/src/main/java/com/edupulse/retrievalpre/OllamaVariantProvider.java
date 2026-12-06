package com.edupulse.retrievalpre;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class OllamaVariantProvider implements QueryVariantProvider {

    private static final String INSTRUCTION = """
            Rewrite the user query into at most %d short search phrases with different wording.
            Preserve the subject, identifiers, and meaning. Do not answer the query.
            Return a JSON object with a variants array of strings.
            """;
    private static final int TEMPLATE_RESERVE = 64;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private final QueryExpansionProperties config;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newHttpClient();

    OllamaVariantProvider(QueryExpansionProperties config, ObjectMapper json) {
        this.config = config;
        this.json = json;
    }

    @Override
    public Variants expand(String query, Duration timeout) throws IOException, InterruptedException {
        String instruction = INSTRUCTION.formatted(config.variants());
        int promptBytes = instruction.getBytes(StandardCharsets.UTF_8).length
                + query.getBytes(StandardCharsets.UTF_8).length;
        int predictionLimit = Math.min(config.maxOutputTokens(), config.maxTotalTokens() - promptBytes - TEMPLATE_RESERVE);
        if (predictionLimit < 1) {
            return new Variants(List.of(), 0, 0);
        }

        var payload = Map.of(
                "model", config.model(),
                "stream", false,
                "format", "json",
                "messages", List.of(Map.of("role", "system", "content", instruction),
                        Map.of("role", "user", "content", query)),
                "options", Map.of("temperature", 0, "num_predict", predictionLimit));
        var request = HttpRequest.newBuilder(config.baseUrl().resolve("/api/chat"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("Query variant service returned HTTP " + response.statusCode());
            }
            byte[] body = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (body.length > MAX_RESPONSE_BYTES) {
                throw new IOException("Query variant response exceeded the size limit.");
            }
            JsonNode result = json.readTree(body);
            if (!result.path("done").asBoolean(false)) {
                throw new IOException("Query variant response did not complete.");
            }
            int promptTokens = readTokens(result, "prompt_eval_count");
            int outputTokens = readTokens(result, "eval_count");
            List<String> queries = new ArrayList<>();
            if (outputTokens <= predictionLimit && (long) promptTokens + outputTokens <= config.maxTotalTokens()) {
                JsonNode variants = json.readTree(result.path("message").path("content").asText("")).path("variants");
                if (!variants.isArray()) {
                    throw new IOException("Query variant response did not contain a variants array.");
                }
                for (JsonNode candidate : variants) {
                    if (candidate.isString()) {
                        queries.add(candidate.asText());
                    }
                }
            }
            return new Variants(List.copyOf(queries), promptTokens, outputTokens);
        }
    }

    private static int readTokens(JsonNode result, String key) throws IOException {
        JsonNode count = result.path(key);
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < 0) {
            throw new IOException("Query variant response did not report valid token usage.");
        }
        return count.asInt();
    }
}
