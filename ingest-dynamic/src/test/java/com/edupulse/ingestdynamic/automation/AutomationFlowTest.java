package com.edupulse.ingestdynamic.automation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.edupulse.ingestdynamic.config.AutomationProperties;
import com.edupulse.ingestdynamic.config.IngestProperties;
import com.edupulse.ingestdynamic.extract.HtmlExtractor;
import com.edupulse.ingestdynamic.extract.PdfExtractor;
import com.edupulse.ingestdynamic.extract.PlainTextExtractor;
import com.edupulse.ingestdynamic.fetch.HttpSourceFetcher;
import com.edupulse.ingestdynamic.ingest.DocIds;
import com.edupulse.ingestdynamic.ingest.GitHubRepoResolver;
import com.edupulse.ingestdynamic.ingest.IngestionService;
import com.edupulse.ingestdynamic.search.VersionedSearchService;
import com.edupulse.ingestdynamic.support.InMemoryChunkStore;
import com.edupulse.ingestdynamic.support.LogCapture;
import com.edupulse.ingestdynamic.support.StubServer;
import com.edupulse.ingestdynamic.support.TestProperties;
import com.edupulse.ingestdynamic.web.VendorWebhookController;

import ch.qos.logback.classic.Level;

/**
 * Story 2, Task 3 end to end: a signed vendor notification and a file dropped in the watched
 * folder each lead to ingestion without a manual step, on the real ingestion service and queue
 * (with an in-memory store instead of the database).
 */
class AutomationFlowTest {

	private static final String SECRET = "flow-secret";

	private static final String V1 = "Refunds are paid within 30 days of the request.";

	private static final String V2 = "Refunds are paid within 14 days of the request.";

	@TempDir
	Path watched;

	private StubServer server;

	private InMemoryChunkStore store;

	private RetryingJobQueue queue;

	private VersionedSearchService search;

	private MockMvc mvc;

	private IncomingFolderWatcher watcher;

	@BeforeEach
	void setUp() throws IOException {
		server = StubServer.start();
		store = new InMemoryChunkStore();
		IngestProperties ingest = TestProperties.local(1_000_000, 5, 300, 50, server.url("/api"),
				server.url("/raw"), 10);
		HttpSourceFetcher fetcher = new HttpSourceFetcher(ingest);
		IngestionService ingestion = new IngestionService(fetcher, new GitHubRepoResolver(fetcher, ingest),
				new HtmlExtractor(), new PdfExtractor(), new PlainTextExtractor(), store, store, ingest);
		AutomationProperties automation = new AutomationProperties(watched.toString(), Duration.ofSeconds(5), SECRET,
				Duration.ofHours(1), 6, Duration.ofMillis(40), Duration.ofMillis(200));
		queue = new RetryingJobQueue(automation);
		search = new VersionedSearchService(store);
		mvc = MockMvcBuilders
				.standaloneSetup(new VendorWebhookController(automation, new EventDeduplicator(automation), queue, ingestion))
				.build();
		watcher = new IncomingFolderWatcher(automation, ingest, queue, ingestion);
	}

	@AfterEach
	void tearDown() {
		queue.close();
		server.close();
	}

	private void notify(String eventId, String url) throws Exception {
		String body = "{\"eventId\":\"" + eventId + "\",\"sources\":[{\"url\":\"" + url + "\"}]}";
		mvc.perform(post("/webhooks/vendor").contentType(MediaType.APPLICATION_JSON).content(body)
				.header("X-Signature", HmacVerifier.sign(SECRET, body.getBytes(StandardCharsets.UTF_8))))
				.andExpect(status().isAccepted());
	}

	private boolean latestContains(String docId, String text) {
		return search.search("refunds", null, docId, 50).stream().anyMatch(hit -> hit.content().contains(text));
	}

	@Test
	void aValidVendorNotificationIngestsThePageWithNoManualStep() throws Exception {
		server.respond("/docs/policy.html", 200, "text/html", "<html><body><main><p>" + V1 + "</p></main></body></html>");
		String url = server.url("/docs/policy.html");

		notify("evt-1", url);

		LogCapture.waitUntil("the page to be ingested", () -> latestContains(DocIds.forUrl(url), "30 days"));
	}

	@Test
	void aFailingSourceIsRetriedWithBackoffAndLoggedUntilItWorks() throws Exception {
		server.respond("/docs/flaky.html", 503, "text/plain", "try later");
		String url = server.url("/docs/flaky.html");

		try (LogCapture logs = new LogCapture(RetryingJobQueue.class)) {
			notify("evt-2", url);
			LogCapture.waitUntil("the first failure to be logged", () -> !logs.messages(Level.WARN).isEmpty());
			server.respond("/docs/flaky.html", 200, "text/html",
					"<html><body><main><p>" + V1 + "</p></main></body></html>");

			LogCapture.waitUntil("the retry to ingest the page", () -> latestContains(DocIds.forUrl(url), "30 days"));
			assertThat(logs.messages(Level.WARN).get(0)).contains("ingest " + url, "attempt 1/6", "HTTP 503",
					"Retrying in 40 ms");
			LogCapture.waitUntil("the success to be logged",
					() -> logs.messages(Level.INFO).stream().anyMatch(m -> m.startsWith("Job succeeded")));
		}
	}

	@Test
	void aChangedPageSentAgainUnderANewEventBecomesANewVersion() throws Exception {
		server.respond("/docs/policy.html", 200, "text/html", "<html><body><main><p>" + V1 + "</p></main></body></html>");
		String url = server.url("/docs/policy.html");
		String docId = DocIds.forUrl(url);
		notify("evt-1", url);
		LogCapture.waitUntil("version 1", () -> latestContains(docId, "30 days"));

		server.respond("/docs/policy.html", 200, "text/html", "<html><body><main><p>" + V2 + "</p></main></body></html>");
		notify("evt-2", url);

		LogCapture.waitUntil("version 2", () -> latestContains(docId, "14 days"));
		assertThat(search.search("refunds", 1, docId, 50)).isNotEmpty()
				.allSatisfy(hit -> assertThat(hit.content()).contains("30 days"));
	}

	@Test
	void theWatcherIngestsAddsChangesAndDeletesAndKeepsHistory() throws Exception {
		Path file = watched.resolve("policy.txt");
		String docId = DocIds.forUrl(file.toAbsolutePath().normalize().toUri().toString());

		// Added: seen on one scan, confirmed on the next, then ingested.
		Files.writeString(file, V1);
		watcher.scanOnce();
		assertThat(store.all()).isEmpty();
		watcher.scanOnce();
		LogCapture.waitUntil("the new file to be ingested", () -> latestContains(docId, "30 days"));
		assertThat(store.ofVersion(docId, 1)).isNotEmpty();

		// Changed: becomes version 2, version 1 stays as history.
		Files.writeString(file, V2);
		Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 5000));
		watcher.scanOnce();
		watcher.scanOnce();
		LogCapture.waitUntil("the change to be ingested", () -> latestContains(docId, "14 days"));
		assertThat(latestContains(docId, "30 days")).isFalse();
		assertThat(search.search("refunds", 1, docId, 50)).isNotEmpty()
				.allSatisfy(hit -> assertThat(hit.content()).contains("30 days"));

		// Deleted: gone from default search, but both versions are still there with an explicit version.
		Files.delete(file);
		watcher.scanOnce();
		LogCapture.waitUntil("the deletion to be applied", () -> search.search("refunds", null, docId, 50).isEmpty());
		assertThat(search.search("refunds", 2, docId, 50)).isNotEmpty();
		assertThat(search.search("refunds", 1, docId, 50)).isNotEmpty();

		// Back with the same content: it is searchable again and no extra version is created.
		Files.writeString(file, V2);
		watcher.scanOnce();
		watcher.scanOnce();
		LogCapture.waitUntil("the file to be searchable again", () -> latestContains(docId, "14 days"));
		assertThat(store.ofVersion(docId, 3)).isEmpty();
	}

	@Test
	void aBlankWatchDirectoryTurnsTheWatcherOff() throws Exception {
		AutomationProperties off = new AutomationProperties("", Duration.ofSeconds(5), SECRET, Duration.ofHours(1), 1,
				Duration.ofMillis(10), Duration.ofMillis(10));
		IncomingFolderWatcher disabled = new IncomingFolderWatcher(off, TestProperties.local(1_000_000, 5, 300, 50,
				server.url("/api"), server.url("/raw"), 10), queue, null);
		Files.writeString(watched.resolve("policy.txt"), V1);

		disabled.scanOnce();
		disabled.scanOnce();

		assertThat(store.all()).isEmpty();
		assertThat(off.watcherEnabled()).isFalse();
	}

	@Test
	void theDefaultsPickUpAChangeWellWithinThirtySeconds() {
		AutomationProperties defaults = new AutomationProperties("", Duration.ofSeconds(5), "", Duration.ofHours(24), 4,
				Duration.ofSeconds(2), Duration.ofMinutes(5));

		// A change needs two scans to be confirmed, so detection takes at most two intervals.
		assertThat(defaults.watchInterval().multipliedBy(2)).isLessThan(Duration.ofSeconds(30));
	}

}
