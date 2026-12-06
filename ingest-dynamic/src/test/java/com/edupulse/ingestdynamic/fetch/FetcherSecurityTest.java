package com.edupulse.ingestdynamic.fetch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.edupulse.ingestdynamic.config.IngestProperties;
import com.edupulse.ingestdynamic.support.StubServer;
import com.edupulse.ingestdynamic.support.TestProperties;

/**
 * Story 2, Task 4: the controls of {@link HttpSourceFetcher} against a real (local) HTTP server:
 * network and scheme rules at every redirect hop, the timeout, the size limit and the content
 * type check. Each test is a negative case with, where it matters, a matching success case.
 */
class FetcherSecurityTest {

	private StubServer server;

	@BeforeEach
	void setUp() throws IOException {
		server = StubServer.start();
	}

	@AfterEach
	void tearDown() {
		server.close();
	}

	/** Loopback is reachable (the stub lives there) but the other rules apply as in production. */
	private HttpSourceFetcher fetcher(long maxBytes, int timeoutSeconds) {
		IngestProperties properties = TestProperties.policy(List.of(), false, false, maxBytes, timeoutSeconds);
		return new HttpSourceFetcher(properties, new UrlPolicy(properties));
	}

	/** Every stub URL passes; every other URL goes through the real rules, so redirects away from the stub are judged. */
	private HttpSourceFetcher fetcherWhereOnlyTheStubIsExempt(int timeoutSeconds) {
		IngestProperties properties = TestProperties.policy(List.of(), true, false, 10_000, timeoutSeconds);
		UrlPolicy policy = new UrlPolicy(properties) {
			@Override
			public void check(URI uri) {
				if (uri.getPort() != server.port()) {
					super.check(uri);
				}
			}
		};
		return new HttpSourceFetcher(properties, policy);
	}

	// --- network rules ----------------------------------------------------------------------

	@Test
	void aLoopbackUrlIsRefusedAndNeverContacted() {
		server.respond("/secret", 200, "text/plain", "internal data");
		IngestProperties properties = TestProperties.policy(List.of(), true, false, 10_000, 5);
		HttpSourceFetcher strict = new HttpSourceFetcher(properties);

		assertThatThrownBy(() -> strict.fetch(server.url("/secret")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("127.0.0.1");
		assertThat(server.requests()).isZero();
	}

	@Test
	void plainHttpIsRefusedWhenHttpsIsRequiredAndNeverContacted() {
		server.respond("/page", 200, "text/plain", "hello");
		IngestProperties properties = TestProperties.policy(List.of(), false, true, 10_000, 5);
		HttpSourceFetcher httpsOnly = new HttpSourceFetcher(properties);

		assertThatThrownBy(() -> httpsOnly.fetch(server.url("/page")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("Only https");
		assertThat(server.requests()).isZero();
	}

	@Test
	void aHostOutsideTheAllowlistIsRefusedAndNeverContacted() {
		server.respond("/page", 200, "text/plain", "hello");
		IngestProperties properties = TestProperties.policy(List.of("docs.example.com"), false, false, 10_000, 5);
		HttpSourceFetcher allowlisted = new HttpSourceFetcher(properties);

		assertThatThrownBy(() -> allowlisted.fetch(server.url("/page")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("not in the allowed domains");
		assertThat(server.requests()).isZero();
	}

	@Test
	void anAllowedHostIsFetched() {
		server.respond("/page", 200, "text/plain", "hello");
		IngestProperties properties = TestProperties.policy(List.of("127.0.0.1"), false, false, 10_000, 5);

		FetchedResource resource = new HttpSourceFetcher(properties).fetch(server.url("/page"));

		assertThat(new String(resource.body(), StandardCharsets.UTF_8)).isEqualTo("hello");
	}

	@Test
	void aRedirectToTheCloudMetadataAddressIsRefused() {
		server.redirect("/go", "http://169.254.169.254/latest/meta-data/iam/security-credentials/");

		assertThatThrownBy(() -> fetcherWhereOnlyTheStubIsExempt(5).fetch(server.url("/go")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("169.254.169.254");
	}

	@Test
	void aRedirectToLocalhostOrAPrivateAddressIsRefused() {
		server.redirect("/to-localhost", "http://localhost:9/admin");
		server.redirect("/to-private", "http://10.0.0.5/internal");
		server.redirect("/to-ipv6", "http://[::1]/");

		HttpSourceFetcher fetcher = fetcherWhereOnlyTheStubIsExempt(5);

		assertThatThrownBy(() -> fetcher.fetch(server.url("/to-localhost"))).isInstanceOf(UrlBlockedException.class);
		assertThatThrownBy(() -> fetcher.fetch(server.url("/to-private"))).isInstanceOf(UrlBlockedException.class);
		assertThatThrownBy(() -> fetcher.fetch(server.url("/to-ipv6"))).isInstanceOf(UrlBlockedException.class);
	}

	@Test
	void aRedirectToAnotherSchemeIsRefused() {
		server.redirect("/to-file", "file:///etc/passwd");
		server.redirect("/to-ftp", "ftp://example.com/x");

		HttpSourceFetcher fetcher = fetcherWhereOnlyTheStubIsExempt(5);

		assertThatThrownBy(() -> fetcher.fetch(server.url("/to-file")))
				.isInstanceOf(UrlBlockedException.class).hasMessageContaining("Unsupported URL scheme");
		assertThatThrownBy(() -> fetcher.fetch(server.url("/to-ftp")))
				.isInstanceOf(UrlBlockedException.class).hasMessageContaining("Unsupported URL scheme");
	}

	@Test
	void aRedirectOutOfTheAllowlistIsRefused() {
		server.redirect("/go", "http://evil.example.net/page");
		IngestProperties properties = TestProperties.policy(List.of("127.0.0.1"), false, false, 10_000, 5);

		assertThatThrownBy(() -> new HttpSourceFetcher(properties).fetch(server.url("/go")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("evil.example.net");
	}

	@Test
	void aRedirectStayingInsideThePolicyIsFollowed() {
		server.respond("/final", 200, "text/plain", "arrived");
		server.redirect("/old", "/final");

		FetchedResource resource = fetcherWhereOnlyTheStubIsExempt(5).fetch(server.url("/old"));

		assertThat(new String(resource.body(), StandardCharsets.UTF_8)).isEqualTo("arrived");
	}

	@Test
	void theGithubJsonCallsGoThroughTheSameRules() {
		IngestProperties properties = TestProperties.policy(List.of(), true, true, 10_000, 5);
		HttpSourceFetcher strict = new HttpSourceFetcher(properties);

		assertThatThrownBy(() -> strict.fetchJson("http://169.254.169.254/repos/a/b/git/trees/HEAD"))
				.isInstanceOf(UrlBlockedException.class);
	}

	// --- timeout ----------------------------------------------------------------------------

	@Test
	void aServerThatNeverAnswersIsGivenUpOnAtTheTimeout() {
		server.respondAfter("/slow", 6000, "text/plain", "too late");
		HttpSourceFetcher fetcher = fetcher(10_000, 1);

		long start = System.nanoTime();
		assertThatThrownBy(() -> fetcher.fetch(server.url("/slow")))
				.isInstanceOf(FetchException.class)
				.hasMessageContaining("Timed out after 1 s");

		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
	}

	@Test
	void aServerThatDripsItsBodyIsCutOffAtTheTimeoutNotAtEveryByte() {
		// Headers arrive at once, then the body stalls: a per-read timeout would never fire.
		server.respondThenStall("/drip", "text/plain", 1000, 8000);
		HttpSourceFetcher fetcher = fetcher(10_000, 1);

		long start = System.nanoTime();
		assertThatThrownBy(() -> fetcher.fetch(server.url("/drip")))
				.isInstanceOf(FetchException.class)
				.hasMessageContaining("Timed out");

		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
	}

	@Test
	void aResponseWithinTheTimeoutSucceeds() {
		server.respondAfter("/ok", 200, "text/plain", "in time");

		FetchedResource resource = fetcher(10_000, 3).fetch(server.url("/ok"));

		assertThat(new String(resource.body(), StandardCharsets.UTF_8)).isEqualTo("in time");
	}

	// --- size limit -------------------------------------------------------------------------

	@Test
	void anAnnouncedOversizeBodyIsRefused() {
		server.respond("/big", 200, "text/plain", "x".repeat(5000));

		assertThatThrownBy(() -> fetcher(1000, 5).fetch(server.url("/big")))
				.isInstanceOf(FetchException.class)
				.hasMessageContaining("larger than the limit of 1000 bytes");
	}

	@Test
	void anOversizeBodyWithNoContentLengthIsCutOffWhileStreaming() {
		server.respondChunked("/stream", "text/plain", "y".repeat(50_000).getBytes(StandardCharsets.UTF_8));

		assertThatThrownBy(() -> fetcher(1000, 5).fetch(server.url("/stream")))
				.isInstanceOf(FetchException.class)
				.hasMessageContaining("larger than the limit of 1000 bytes");
	}

	@Test
	void aBodyExactlyAtTheLimitIsAccepted() {
		server.respond("/exact", 200, "text/plain", "z".repeat(1000));

		FetchedResource resource = fetcher(1000, 5).fetch(server.url("/exact"));

		assertThat(resource.body()).hasSize(1000);
	}

	// --- content type -----------------------------------------------------------------------

	@Test
	void contentTypesOutsideTheAllowlistAreRefused() {
		server.respond("/image", 200, "image/png", new byte[] { (byte) 0x89, 'P', 'N', 'G' });
		server.respond("/script", 200, "application/javascript", "alert(1)");
		server.respond("/exe", 200, "application/x-msdownload", new byte[] { 'M', 'Z', 1, 2 });
		server.respond("/zip", 200, "application/zip", new byte[] { 'P', 'K', 3, 4 });
		server.respond("/json", 200, "application/json", "{}");
		HttpSourceFetcher fetcher = fetcher(10_000, 5);

		for (String path : List.of("/image", "/script", "/exe", "/zip", "/json")) {
			assertThatThrownBy(() -> fetcher.fetch(server.url(path)))
					.as(path)
					.isInstanceOf(FetchException.class)
					.hasMessageContaining("is not allowed");
		}
	}

	@Test
	void aGenericBinaryTypeIsRefusedUnlessTheBytesAreAPdf() {
		server.respond("/blob", 200, "application/octet-stream", new byte[] { 1, 2, 3, 4, 5, 6 });
		server.respond("/disguised.pdf", 200, "application/octet-stream", "MZ not a pdf at all".getBytes(StandardCharsets.UTF_8));
		server.respond("/real.pdf", 200, "application/octet-stream", "%PDF-1.7 minimal".getBytes(StandardCharsets.UTF_8));
		HttpSourceFetcher fetcher = fetcher(10_000, 5);

		assertThatThrownBy(() -> fetcher.fetch(server.url("/blob"))).isInstanceOf(FetchException.class);
		assertThatThrownBy(() -> fetcher.fetch(server.url("/disguised.pdf"))).isInstanceOf(FetchException.class);
		assertThat(fetcher.fetch(server.url("/real.pdf")).body()).isNotEmpty();
	}

	@Test
	void aResponseWithoutAContentTypeIsRefused() {
		server.respondWithoutContentType("/untyped", "<html>who knows</html>");

		assertThatThrownBy(() -> fetcher(10_000, 5).fetch(server.url("/untyped")))
				.isInstanceOf(FetchException.class)
				.hasMessageContaining("no Content-Type");
	}

	@Test
	void allowedTypesAreAcceptedWithParametersAndAnyCase() {
		server.respond("/html", 200, "Text/HTML; charset=UTF-8", "<p>x</p>");
		server.respond("/pdf", 200, "application/pdf", "%PDF-1.4");
		server.respond("/md", 200, "text/markdown", "# x");
		HttpSourceFetcher fetcher = fetcher(10_000, 5);

		assertThat(fetcher.fetch(server.url("/html")).body()).isNotEmpty();
		assertThat(fetcher.fetch(server.url("/pdf")).body()).isNotEmpty();
		assertThat(fetcher.fetch(server.url("/md")).body()).isNotEmpty();
	}

	@Test
	void theContentTypeAllowlistIsConfigurable() {
		server.respond("/csv", 200, "text/csv", "a,b");
		IngestProperties onlyCsv = new IngestProperties(List.of(), false, 10_000, 5, 800, 100, "https://api.github.com",
				"https://raw.githubusercontent.com", 25, false, List.of("text/csv"));
		HttpSourceFetcher fetcher = new HttpSourceFetcher(onlyCsv);
		server.respond("/html", 200, "text/html", "<p>x</p>");

		assertThat(fetcher.fetch(server.url("/csv")).body()).isNotEmpty();
		assertThatThrownBy(() -> fetcher.fetch(server.url("/html"))).isInstanceOf(FetchException.class);
	}

	@Test
	void theJsonCallsAcceptOnlyJson() {
		server.respond("/api.json", 200, "application/json; charset=utf-8", "{\"tree\":[]}");
		server.respond("/api.html", 200, "text/html", "<html></html>");
		HttpSourceFetcher fetcher = fetcher(10_000, 5);

		assertThat(fetcher.fetchJson(server.url("/api.json")).body()).isNotEmpty();
		assertThatThrownBy(() -> fetcher.fetchJson(server.url("/api.html")))
				.isInstanceOf(FetchException.class)
				.hasMessageContaining("is not allowed");
	}

}
