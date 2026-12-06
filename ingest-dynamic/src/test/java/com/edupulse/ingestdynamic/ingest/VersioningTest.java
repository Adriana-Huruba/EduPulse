package com.edupulse.ingestdynamic.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import com.edupulse.ingestdynamic.config.IngestProperties;
import com.edupulse.ingestdynamic.extract.HtmlExtractor;
import com.edupulse.ingestdynamic.extract.PdfExtractor;
import com.edupulse.ingestdynamic.extract.PlainTextExtractor;
import com.edupulse.ingestdynamic.fetch.HttpSourceFetcher;
import com.edupulse.ingestdynamic.search.VersionedSearchService;
import com.edupulse.ingestdynamic.support.InMemoryChunkStore;
import com.edupulse.ingestdynamic.support.StubServer;
import com.edupulse.ingestdynamic.support.TestProperties;

/**
 * Story 2, Task 2: ingesting a changed document keeps the old chunks (flagged
 * {@code is_latest=false}), and search returns the latest version unless asked otherwise.
 */
class VersioningTest {

	private static final String SENTENCE_V1 = "Refunds are paid within 30 days of the request. ";

	private static final String SENTENCE_V2 = "Refunds are paid within 14 days of the request. ";

	private StubServer server;

	private InMemoryChunkStore store;

	private IngestionService service;

	private VersionedSearchService search;

	private String url;

	private String docId;

	@BeforeEach
	void setUp() throws IOException {
		server = StubServer.start();
		store = new InMemoryChunkStore();
		IngestProperties properties = TestProperties.local(1_000_000, 5, 300, 50,
				server.url("/api"), server.url("/raw"), 10);
		HttpSourceFetcher fetcher = new HttpSourceFetcher(properties);
		service = new IngestionService(fetcher, new GitHubRepoResolver(fetcher, properties), new HtmlExtractor(),
				new PdfExtractor(), new PlainTextExtractor(), store, store, properties);
		search = new VersionedSearchService(store);
		url = server.url("/policy.html");
		docId = DocIds.forUrl(url);
	}

	@AfterEach
	void tearDown() {
		server.close();
	}

	private static String page(String sentence, String navText) {
		return """
				<html><head><title>Refund policy</title></head><body>
				<nav>%s</nav>
				<main><h1>Refund policy</h1><p>%s</p><p>%s</p><p>%s</p></main>
				</body></html>
				""".formatted(navText, sentence.repeat(5), sentence.repeat(5), sentence.repeat(5));
	}

	private void publish(String sentence, String navText) {
		server.respond("/policy.html", 200, "text/html; charset=utf-8", page(sentence, navText));
	}

	private SourceResult ingest() {
		return service.ingestAll(List.of(new SourceRequest(url, null))).results().get(0);
	}

	@Test
	void firstIngestionIsVersionOneAndLatest() {
		publish(SENTENCE_V1, "Home");

		SourceResult result = ingest();

		assertThat(result.status()).isEqualTo(SourceResult.Status.OK);
		assertThat(result.version()).isEqualTo(1);
		assertThat(result.documents()).isEqualTo(1);
		assertThat(result.unchanged()).isZero();
		assertThat(store.ofVersion(docId, 1)).hasSize(result.chunks()).hasSizeGreaterThan(1)
				.allSatisfy(chunk -> assertThat(chunk.getMetadata())
						.containsEntry(MetadataKeys.IS_LATEST, true)
						.containsKey(MetadataKeys.VALID_FROM)
						.doesNotContainKey(MetadataKeys.VALID_TO));
	}

	@Test
	void unchangedContentDoesNotCreateAVersion() {
		publish(SENTENCE_V1, "Home");
		ingest();
		int stored = store.all().size();

		SourceResult again = ingest();

		assertThat(again.status()).isEqualTo(SourceResult.Status.OK);
		assertThat(again.version()).isEqualTo(1);
		assertThat(again.unchanged()).isEqualTo(1);
		assertThat(again.documents()).isZero();
		assertThat(again.chunks()).isZero();
		assertThat(store.all()).hasSize(stored);
	}

	@Test
	void changedNavigationAloneDoesNotCreateAVersion() {
		publish(SENTENCE_V1, "Home | Products");
		ingest();

		publish(SENTENCE_V1, "Home | Products | Careers | Blog");
		SourceResult again = ingest();

		assertThat(again.unchanged()).isEqualTo(1);
		assertThat(again.version()).isEqualTo(1);
	}

	@Test
	void changedContentKeepsOldChunksMarkedNotLatest() {
		publish(SENTENCE_V1, "Home");
		ingest();
		List<String> oldIds = store.ofVersion(docId, 1).stream().map(Document::getId).toList();

		publish(SENTENCE_V2, "Home");
		SourceResult second = ingest();

		assertThat(second.version()).isEqualTo(2);
		assertThat(second.documents()).isEqualTo(1);
		List<Document> v2 = store.ofVersion(docId, 2);
		assertThat(v2).hasSize(second.chunks())
				.allSatisfy(chunk -> assertThat(chunk.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, true));
		String newValidFrom = (String) v2.get(0).getMetadata().get(MetadataKeys.VALID_FROM);

		List<Document> v1 = store.ofVersion(docId, 1);
		assertThat(v1).extracting(Document::getId).containsExactlyElementsOf(oldIds);
		assertThat(v1).allSatisfy(chunk -> {
			assertThat(chunk.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, false);
			assertThat(chunk.getMetadata()).containsKey(MetadataKeys.VALID_FROM);
			assertThat(chunk.getMetadata()).containsEntry(MetadataKeys.VALID_TO, newValidFrom);
			assertThat(chunk.getText()).contains("30 days").doesNotContain("14 days");
		});
		assertThat(v2).extracting(Document::getId).doesNotContainAnyElementsOf(oldIds);
	}

	@Test
	void defaultSearchReturnsOnlyTheLatestVersionAndAnExplicitVersionReturnsTheOlderContent() {
		publish(SENTENCE_V1, "Home");
		ingest();
		publish(SENTENCE_V2, "Home");
		ingest();

		List<VersionedSearchService.Hit> latest = search.search("refunds", null, null, 50);
		List<VersionedSearchService.Hit> first = search.search("refunds", 1, null, 50);
		List<VersionedSearchService.Hit> second = search.search("refunds", 2, docId, 50);

		assertThat(latest).isNotEmpty().allSatisfy(hit -> {
			assertThat(hit.version()).isEqualTo(2);
			assertThat(hit.isLatest()).isTrue();
			assertThat(hit.content()).contains("14 days").doesNotContain("30 days");
		});
		assertThat(first).isNotEmpty().allSatisfy(hit -> {
			assertThat(hit.version()).isEqualTo(1);
			assertThat(hit.isLatest()).isFalse();
			assertThat(hit.validTo()).isNotNull();
			assertThat(hit.content()).contains("30 days").doesNotContain("14 days");
		});
		assertThat(second).isNotEmpty().allSatisfy(hit -> assertThat(hit.content()).contains("14 days"));
		assertThat(search.search("refunds", 3, null, 50)).isEmpty();
		assertThat(search.search("refunds", null, "0".repeat(32), 50)).isEmpty();
	}

	@Test
	void everyOlderVersionIsKeptAfterSeveralChanges() {
		publish(SENTENCE_V1, "Home");
		ingest();
		publish(SENTENCE_V2, "Home");
		ingest();
		publish("Refunds are paid within 7 days of the request. ", "Home");
		SourceResult third = ingest();

		assertThat(third.version()).isEqualTo(3);
		assertThat(store.ofVersion(docId, 1)).isNotEmpty()
				.allSatisfy(c -> assertThat(c.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, false));
		assertThat(store.ofVersion(docId, 2)).isNotEmpty()
				.allSatisfy(c -> assertThat(c.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, false));
		assertThat(store.ofVersion(docId, 3)).isNotEmpty()
				.allSatisfy(c -> assertThat(c.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, true));
		assertThat(search.search("refunds", null, docId, 50)).allSatisfy(hit -> assertThat(hit.version()).isEqualTo(3));
	}

	@Test
	void failedWriteOfANewVersionLeavesThePreviousVersionLatest() {
		publish(SENTENCE_V1, "Home");
		ingest();

		publish(SENTENCE_V2, "Home");
		store.failNextAdd();
		SourceResult failed = ingest();

		assertThat(failed.status()).isEqualTo(SourceResult.Status.FAILED);
		assertThat(failed.error()).contains("simulated vector store outage");
		assertThat(store.ofVersion(docId, 2)).isEmpty();
		assertThat(search.search("refunds", null, docId, 50)).isNotEmpty()
				.allSatisfy(hit -> assertThat(hit.content()).contains("30 days"));

		// The next attempt succeeds and takes the version number the failed one did not use.
		SourceResult retry = ingest();
		assertThat(retry.status()).isEqualTo(SourceResult.Status.OK);
		assertThat(retry.version()).isEqualTo(2);
	}

	@Test
	void failedFlaggingIsRepairedByTheNextIngestionOfTheSameContent() {
		publish(SENTENCE_V1, "Home");
		ingest();

		publish(SENTENCE_V2, "Home");
		store.failNextSupersede();
		SourceResult failed = ingest();

		assertThat(failed.status()).isEqualTo(SourceResult.Status.FAILED);
		assertThat(failed.error()).contains("Version 2").contains("superseded");
		// Both versions still claim to be latest: the document is never missing, but it is duplicated.
		assertThat(search.search("refunds", null, docId, 50)).extracting(VersionedSearchService.Hit::version)
				.contains(1, 2);

		SourceResult repaired = ingest();

		assertThat(repaired.unchanged()).isEqualTo(1);
		assertThat(repaired.version()).isEqualTo(2);
		assertThat(search.search("refunds", null, docId, 50)).isNotEmpty()
				.allSatisfy(hit -> assertThat(hit.version()).isEqualTo(2));
		assertThat(store.ofVersion(docId, 1)).allSatisfy(
				c -> assertThat(c.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, false));
	}

	@Test
	void partlyWrittenVersionIsCompletedInsteadOfCreatingANewOne() {
		publish(SENTENCE_V1, "Home");
		ingest();
		List<Document> chunks = store.ofVersion(docId, 1);
		store.remove(chunks.get(chunks.size() - 1).getId());

		SourceResult again = ingest();

		assertThat(again.version()).isEqualTo(1);
		assertThat(again.unchanged()).isZero();
		assertThat(store.ofVersion(docId, 1)).hasSize(chunks.size());
		assertThat(store.ofVersion(docId, 2)).isEmpty();
	}

	@Test
	void repositoryFilesAreVersionedIndividually() {
		server.respond("/api/repos/acme/widgets/git/trees/HEAD", 200, "application/json", """
				{"tree":[{"path":"README.md","type":"blob","size":10},{"path":"docs/guide.md","type":"blob","size":10}]}
				""");
		server.respond("/raw/acme/widgets/HEAD/README.md", 200, "text/plain", "Widgets are small.");
		server.respond("/raw/acme/widgets/HEAD/docs/guide.md", 200, "text/plain", "Install with one command.");
		SourceRequest repo = new SourceRequest("https://github.com/acme/widgets", SourceType.GITHUB_REPO);
		service.ingestAll(List.of(repo));

		server.respond("/raw/acme/widgets/HEAD/docs/guide.md", 200, "text/plain", "Install with two commands.");
		SourceResult again = service.ingestAll(List.of(repo)).results().get(0);

		assertThat(again.status()).isEqualTo(SourceResult.Status.OK);
		assertThat(again.documents()).isEqualTo(1);
		assertThat(again.unchanged()).isEqualTo(1);
		String guideId = DocIds.forUrl(server.url("/raw/acme/widgets/HEAD/docs/guide.md"));
		String readmeId = DocIds.forUrl(server.url("/raw/acme/widgets/HEAD/README.md"));
		assertThat(store.ofVersion(guideId, 2)).hasSize(1);
		assertThat(store.ofVersion(guideId, 1)).allSatisfy(
				c -> assertThat(c.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, false));
		assertThat(store.ofVersion(readmeId, 2)).isEmpty();
		assertThat(store.ofVersion(readmeId, 1)).allSatisfy(
				c -> assertThat(c.getMetadata()).containsEntry(MetadataKeys.IS_LATEST, true));
	}

}
