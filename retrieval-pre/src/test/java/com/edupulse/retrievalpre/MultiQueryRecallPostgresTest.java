package com.edupulse.retrievalpre;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import com.edupulse.retrievalpre.QueryVariantProvider.Variants;

@EnabledIfEnvironmentVariable(named = "RETRIEVAL_TEST_DB_URL", matches = ".+")
class MultiQueryRecallPostgresTest {

    private static final int K = 5;
    private static final List<Question> QUESTIONS = List.of(
            new Question("MFA registration", "mfa", "multifactor authentication registration"),
            new Question("urgent incident", "incident", "incident reports"),
            new Question("privilege review", "privilege", "least privilege review"),
            new Question("supplier approval", "supplier", "vendors approval"),
            new Question("account termination", "offboarding", "offboarding access"));

    @Test
    void reportsRecallForTheSameQuestionsWithAndWithoutMultiQuery() {
        var dataSource = new SingleConnectionDataSource(
                System.getenv("RETRIEVAL_TEST_DB_URL"), "postgres", System.getenv("RETRIEVAL_TEST_DB_PASSWORD"), true);
        var jdbc = new JdbcTemplate(dataSource);
        var dictionary = new TermDictionary(new ClassPathResource("acronyms.yml"));
        var config = new QueryExpansionProperties(true, 3, Duration.ofSeconds(3), 96, 512,
                URI.create("http://localhost:11434"), "fixture");
        Map<String, String> corpus = Map.of(
                "mfa", "Multi-factor authentication registration is mandatory.",
                "incident", "Security incident reports reach the response team.",
                "privilege", "Least privilege review is quarterly.",
                "supplier", "Vendors require approval before acquiring credentials.",
                "offboarding", "Offboarding revokes access immediately.",
                "irrelevant", "Quarterly backups require verified encryption.");
        var repository = new ChunkSearchRepository(jdbc);
        var filter = MetadataFilter.parse(null, null);
        var service = new QuerySearchService(repository, dictionary, new QueryNormalizer(),
                (query, timeout) -> new Variants(QUESTIONS.stream().filter(question -> question.query().equals(query))
                        .map(Question::variant).toList(), 40, 15), config);
        try {
            jdbc.execute("CREATE TEMP TABLE vector_store (id text, content text, metadata json)");
            corpus.forEach((id, content) -> jdbc.update(
                    "INSERT INTO vector_store (id, content, metadata) VALUES (?, ?, '{}'::json)", id, content));

            double baseline = recall(service, filter, false);
            double expanded = recall(service, filter, true);

            System.out.printf("Recall@%d across %d fixed cases: baseline=%.2f, multiQuery=%.2f%n",
                    K, QUESTIONS.size(), baseline, expanded);
            assertThat(baseline).isEqualTo(0.40);
            assertThat(expanded).isEqualTo(1.00);
        } finally {
            service.shutdown();
            dataSource.destroy();
        }
    }

    private static double recall(QuerySearchService service, MetadataFilter filter, boolean expand) {
        long found = QUESTIONS.stream().filter(question ->
                service.search(question.query(), filter, expand).stream().limit(K)
                        .anyMatch(chunk -> chunk.id().equals(question.relevantChunk()))).count();
        return found / (double) QUESTIONS.size();
    }

    private record Question(String query, String relevantChunk, String variant) {}
}
