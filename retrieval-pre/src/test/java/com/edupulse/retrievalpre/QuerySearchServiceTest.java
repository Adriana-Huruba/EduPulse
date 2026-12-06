package com.edupulse.retrievalpre;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import com.edupulse.retrievalpre.ChunkSearchRepository.Chunk;
import com.edupulse.retrievalpre.QueryVariantProvider.Variants;

class QuerySearchServiceTest {

    private final ChunkSearchRepository repository = mock(ChunkSearchRepository.class);
    private final TermDictionary dictionary = new TermDictionary(new ClassPathResource("acronyms.yml"));
    private final MetadataFilter filter = MetadataFilter.parse(List.of("source:eq:guide.pdf"), null);
    private QuerySearchService service;

    @AfterEach
    void stopWorkers() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void fusesDistinctVariantsAndAppliesTheOriginalFilterToEachSearch() {
        Chunk a = chunk("a");
        Chunk b = chunk("b");
        Chunk c = chunk("c");
        when(repository.search("audit", filter)).thenReturn(List.of(a, b));
        when(repository.search(eq(List.of(List.of("security review"))), eq(filter), any(Duration.class)))
                .thenReturn(List.of(b, c));
        when(repository.search(eq(List.of(List.of("access review"))), eq(filter), any(Duration.class)))
                .thenReturn(List.of(c, b));
        service = service((query, timeout) -> new Variants(
                List.of("AUDIT", "Please, security review??", "security review", "access review", "not searched"), 35, 29),
                Duration.ofSeconds(2), 2);

        assertThat(service.search("audit", filter, true)).containsExactly(b, c, a);
        verify(repository).search("audit", filter);
        verify(repository, times(2)).search(any(List.class), eq(filter), any(Duration.class));
        verifyNoMoreInteractions(repository);
    }

    @Test
    void keepsTheBaselineWhenTheProviderFailsOrExceedsTheTokenBudget() {
        Chunk baseline = chunk("a");
        when(repository.search("audit", filter)).thenReturn(List.of(baseline));
        service = service((query, timeout) -> { throw new IOException("provider offline"); }, Duration.ofSeconds(1), 3);
        assertThat(service.search("audit", filter, true)).containsExactly(baseline);
        service.shutdown();

        service = service((query, timeout) -> new Variants(List.of("unused"), 470, 80), Duration.ofSeconds(1), 3);
        assertThat(service.search("audit", filter, true)).containsExactly(baseline);

        verify(repository, times(2)).search("audit", filter);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void fallsBackWhenAnExtraDatabaseSearchFails() {
        Chunk baseline = chunk("a");
        when(repository.search("audit", filter)).thenReturn(List.of(baseline));
        when(repository.search(eq(List.of(List.of("security review"))), eq(filter), any(Duration.class)))
                .thenThrow(new IllegalStateException("Extra search failed"));
        service = service((query, timeout) -> new Variants(List.of("security review"), 35, 12),
                Duration.ofSeconds(1), 3);

        assertThat(service.search("audit", filter, true)).containsExactly(baseline);
    }

    @Test
    void returnsTheBaselineWithoutWaitingForASlowProvider() {
        Chunk baseline = chunk("a");
        when(repository.search("audit", filter)).thenReturn(List.of(baseline));
        service = service((query, timeout) -> {
            Thread.sleep(Duration.ofSeconds(5));
            return new Variants(List.of("late variant"), 35, 12);
        }, Duration.ofMillis(80), 3);

        assertTimeout(Duration.ofSeconds(1),
                () -> assertThat(service.search("audit", filter, true)).containsExactly(baseline));
    }

    @Test
    void disablingMultiQueryStillAppliesTheDictionary() {
        var provider = mock(QueryVariantProvider.class);
        var terms = dictionary.expand("MFA");
        when(repository.search(terms, filter, null)).thenReturn(List.of(chunk("a")));
        service = service(provider, Duration.ofSeconds(1), 3);

        assertThat(service.search("MFA", filter, false)).containsExactly(chunk("a"));
        verifyNoInteractions(provider);
    }

    private QuerySearchService service(QueryVariantProvider provider, Duration timeout, int variants) {
        var config = new QueryExpansionProperties(true, variants, timeout, 96, 512,
                URI.create("http://localhost:11434"), "fixture");
        return new QuerySearchService(repository, dictionary, new QueryNormalizer(), provider, config);
    }

    private static Chunk chunk(String id) {
        return new Chunk(id, id, id, "guide.pdf", 1, 1, 0);
    }
}
