package com.edupulse.retrievalpre;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

interface QueryVariantProvider {

    Variants expand(String query, Duration timeout) throws IOException, InterruptedException;

    record Variants(List<String> queries, int promptTokens, int outputTokens) {
        long totalTokens() {
            return (long) promptTokens + outputTokens;
        }
    }
}
