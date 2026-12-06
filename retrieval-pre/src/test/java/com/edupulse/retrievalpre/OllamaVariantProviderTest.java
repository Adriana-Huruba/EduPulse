package com.edupulse.retrievalpre;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OllamaVariantProviderTest {

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void sendsABoundedNonStreamingRequestAndReadsActualTokenUsage() throws Exception {
        var captured = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", exchange -> {
            try (exchange) {
                captured.set(json.readTree(exchange.getRequestBody()));
                byte[] response = json.writeValueAsBytes(Map.of("done", true, "prompt_eval_count", 45,
                        "eval_count", 16, "message", Map.of("content", json.writeValueAsString(
                                Map.of("variants", List.of("account review", "access audit"))))));
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var provider = provider("http://127.0.0.1:" + server.getAddress().getPort());
            var result = provider.expand("Who reviews access?", Duration.ofSeconds(3));

            assertThat(result.queries()).containsExactly("account review", "access audit");
            assertThat(result.promptTokens()).isEqualTo(45);
            assertThat(result.totalTokens()).isEqualTo(61);
            assertThat(captured.get().path("options").path("num_predict").asInt()).isBetween(1, 96);
            assertThat(captured.get().path("stream").asBoolean()).isFalse();
            assertThat(captured.get().path("messages").get(1).path("content").asText()).isEqualTo("Who reviews access?");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void skipsTheRequestWhenThePromptDoesNotFitTheBudget() throws Exception {
        var result = provider("http://127.0.0.1:1").expand("x".repeat(1000), Duration.ofSeconds(1));

        assertThat(result.queries()).isEmpty();
        assertThat(result.totalTokens()).isZero();
    }

    private OllamaVariantProvider provider(String baseUrl) {
        var config = new QueryExpansionProperties(true, 3, Duration.ofSeconds(3), 96, 512,
                URI.create(baseUrl), "fixture");
        return new OllamaVariantProvider(config, json);
    }
}
