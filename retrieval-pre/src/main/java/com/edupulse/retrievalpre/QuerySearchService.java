package com.edupulse.retrievalpre;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.edupulse.retrievalpre.ChunkSearchRepository.Chunk;
import com.edupulse.retrievalpre.QueryVariantProvider.Variants;

@Service
class QuerySearchService {

    private static final Logger log = LoggerFactory.getLogger(QuerySearchService.class);
    private static final int RRF_CONSTANT = 60;
    private static final int MAX_VARIANT_LENGTH = 300;

    private final ChunkSearchRepository repository;
    private final TermDictionary dictionary;
    private final QueryNormalizer normalizer;
    private final QueryVariantProvider provider;
    private final QueryExpansionProperties config;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofVirtual().name("query-expansion-", 0).factory());

    QuerySearchService(ChunkSearchRepository repository, TermDictionary dictionary, QueryNormalizer normalizer,
                       QueryVariantProvider provider, QueryExpansionProperties config) {
        this.repository = repository;
        this.dictionary = dictionary;
        this.normalizer = normalizer;
        this.provider = provider;
        this.config = config;
    }

    List<Chunk> search(String query, MetadataFilter filter, boolean expand) {
        List<List<String>> originalTerms = dictionary.expand(query);
        List<Chunk> baseline = originalTerms.equals(List.of(List.of(query)))
                ? repository.search(query, filter) : repository.search(originalTerms, filter, null);
        if (!expand || !config.enabled()) {
            return baseline;
        }

        long started = System.nanoTime();
        long deadline = started + config.maxAddedLatency().toNanos();
        var usage = new AtomicReference<Variants>();
        Future<Expansion> pending;
        try {
            pending = executor.submit(() -> addVariants(query, originalTerms, filter, baseline, deadline, usage));
        } catch (RejectedExecutionException ex) {
            logExpansion("busy", started, 0, null);
            return baseline;
        }
        try {
            Expansion result = pending.get(remaining(deadline).toNanos(), TimeUnit.NANOSECONDS);
            logExpansion(result.status(), started, result.count(), usage.get());
            return result.chunks();
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            logExpansion("interrupted", started, 0, usage.get());
        } catch (TimeoutException ex) {
            pending.cancel(true);
            logExpansion("timeout", started, 0, usage.get());
        } catch (ExecutionException ex) {
            String status = ex.getCause() instanceof TimeoutException
                    || ex.getCause() instanceof java.net.http.HttpTimeoutException ? "timeout" : "failed";
            logExpansion(status, started, 0, usage.get());
        }
        return baseline;
    }

    private Expansion addVariants(String query, List<List<String>> originalTerms, MetadataFilter filter,
                                  List<Chunk> baseline, long deadline, AtomicReference<Variants> usage)
            throws IOException, InterruptedException, TimeoutException {
        Variants generated = provider.expand(query, remaining(deadline));
        usage.set(generated);
        if (generated.totalTokens() > config.maxTotalTokens() || generated.outputTokens() > config.maxOutputTokens()) {
            return new Expansion(baseline, "token_limit", 0);
        }
        if (generated.totalTokens() == 0) {
            return new Expansion(baseline, "token_budget_skipped", 0);
        }
        var seen = new HashSet<List<List<String>>>();
        seen.add(canonical(originalTerms));
        var rankings = new ArrayList<List<Chunk>>();
        rankings.add(baseline);
        for (String candidate : generated.queries()) {
            if (rankings.size() > config.variants()) {
                break;
            }
            if (candidate == null || candidate.length() > MAX_VARIANT_LENGTH) {
                continue;
            }
            List<List<String>> terms;
            try {
                terms = dictionary.expand(normalizer.normalize(candidate));
            } catch (QueryNormalizer.InvalidQuery ex) {
                continue;
            }
            if (seen.add(canonical(terms))) {
                rankings.add(repository.search(terms, filter, remaining(deadline)));
            }
        }
        if (rankings.size() == 1) {
            return new Expansion(baseline, "no_variants", 0);
        }
        return new Expansion(fuse(rankings), "applied", rankings.size() - 1);
    }

    private static List<List<String>> canonical(List<List<String>> terms) {
        return terms.stream().map(group -> group.stream()
                .map(term -> term.toLowerCase(Locale.ROOT)).toList()).toList();
    }

    private static List<Chunk> fuse(List<List<Chunk>> rankings) {
        var scores = new LinkedHashMap<String, ScoredChunk>();
        for (List<Chunk> ranking : rankings) {
            for (int i = 0; i < ranking.size(); i++) {
                Chunk chunk = ranking.get(i);
                double contribution = 1.0 / (RRF_CONSTANT + i + 1);
                scores.merge(chunk.id(), new ScoredChunk(chunk, contribution),
                        (a, b) -> new ScoredChunk(a.chunk(), a.score() + b.score()));
            }
        }
        return scores.values().stream()
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .map(ScoredChunk::chunk)
                .limit(ChunkSearchRepository.RESULT_LIMIT)
                .toList();
    }

    private static Duration remaining(long deadline) throws TimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) {
            throw new TimeoutException("Query expansion deadline exceeded.");
        }
        return Duration.ofNanos(nanos);
    }

    private static void logExpansion(String status, long started, int variants, Variants usage) {
        log.info("Query expansion status={}, addedMs={}, variants={}, promptTokens={}, outputTokens={}, totalTokens={}",
                status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), variants,
                usage == null ? null : usage.promptTokens(), usage == null ? null : usage.outputTokens(),
                usage == null ? null : usage.totalTokens());
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private record Expansion(List<Chunk> chunks, String status, int count) {}

    private record ScoredChunk(Chunk chunk, double score) {}
}
