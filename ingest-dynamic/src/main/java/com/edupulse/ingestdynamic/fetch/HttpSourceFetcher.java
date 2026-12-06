package com.edupulse.ingestdynamic.fetch;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.edupulse.ingestdynamic.config.IngestProperties;

/**
 * Downloads resources with the JDK HTTP client, under these controls:
 * <ul>
 * <li>{@link UrlPolicy} (HTTPS-only, domain allowlist, no local or private addresses) is applied
 * to the first URL and again to every redirect target. Redirects are followed by hand, never
 * by the client, up to {@value #MAX_REDIRECTS}.</li>
 * <li>One deadline of {@code app.ingest.timeout-seconds} covers the whole fetch, headers and
 * body, so a server that sends the body slowly cannot hold the worker.</li>
 * <li>A response larger than {@code app.ingest.max-bytes} is refused: at once when its
 * Content-Length says so, and while streaming otherwise (reading stops as soon as the limit is
 * crossed, so no more than the limit is held in memory). Bodies of redirects and error
 * responses are not read.</li>
 * <li>The Content-Type must be on the allowlist. A generic binary type is accepted only if the
 * bytes are a PDF.</li>
 * </ul>
 */
@Component
public class HttpSourceFetcher implements SourceFetcher {

	private static final Logger log = LoggerFactory.getLogger(HttpSourceFetcher.class);

	static final int MAX_REDIRECTS = 5;

	private static final Set<String> JSON_TYPES = Set.of("application/json");

	private static final Set<String> GENERIC_BINARY_TYPES = Set.of("application/octet-stream", "binary/octet-stream");

	private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.ISO_8859_1);

	private final HttpClient client;

	private final UrlPolicy policy;

	private final Duration timeout;

	private final long maxBytes;

	private final Set<String> documentTypes;

	@Autowired
	public HttpSourceFetcher(IngestProperties properties, UrlPolicy policy) {
		this.policy = policy;
		this.timeout = Duration.ofSeconds(properties.timeoutSeconds());
		this.maxBytes = properties.maxBytes();
		this.documentTypes = Set.copyOf(properties.allowedContentTypes());
		this.client = HttpClient.newBuilder()
				.followRedirects(HttpClient.Redirect.NEVER)
				.connectTimeout(timeout)
				.build();
	}

	public HttpSourceFetcher(IngestProperties properties) {
		this(properties, new UrlPolicy(properties));
	}

	@Override
	public FetchedResource fetch(String url) {
		return fetch(url, documentTypes);
	}

	@Override
	public FetchedResource fetchJson(String url) {
		return fetch(url, JSON_TYPES);
	}

	private FetchedResource fetch(String url, Set<String> allowedTypes) {
		long deadline = System.nanoTime() + timeout.toNanos();
		URI uri = parse(url);
		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			policy.check(uri);
			HttpRequest request = HttpRequest.newBuilder(uri)
					.timeout(remaining(deadline, uri))
					.header("User-Agent", "EduPulse-Ingest/1.0")
					.header("Accept", "text/html,application/pdf,text/plain,text/markdown;q=0.9,*/*;q=0.5")
					.GET()
					.build();
			HttpResponse<byte[]> response = send(request, uri, deadline);
			int status = response.statusCode();
			if (status >= 300 && status < 400) {
				String location = response.headers().firstValue("Location")
						.orElseThrow(() -> new FetchException("Redirect without Location header from " + request.uri()));
				URI target = request.uri().resolve(location);
				log.debug("Following redirect to {}", UrlPolicy.describe(target));
				uri = target;
				continue;
			}
			if (status < 200 || status >= 300) {
				throw new FetchException("HTTP " + status + " from " + uri);
			}
			if (declaredLength(response.headers()) > maxBytes || response.body().length > maxBytes) {
				throw new FetchException("Response from " + uri + " is larger than the limit of " + maxBytes + " bytes");
			}
			String contentType = response.headers().firstValue("Content-Type").orElse("");
			checkContentType(uri, contentType, response.body(), allowedTypes);
			return new FetchedResource(uri.toString(), response.body(), contentType, Instant.now());
		}
		throw new FetchException("Too many redirects (more than " + MAX_REDIRECTS + ") for " + url);
	}

	/** Reads only what is needed: nothing for redirects, errors or an announced oversize body, else at most the limit. */
	private HttpResponse.BodyHandler<byte[]> bodyHandler(URI uri) {
		return info -> {
			int status = info.statusCode();
			long declared = declaredLength(info.headers());
			if (status < 200 || status >= 300 || declared > maxBytes) {
				return HttpResponse.BodySubscribers.replacing(new byte[0]);
			}
			return new BoundedBody(maxBytes, () -> new FetchException(
					"Response from " + uri + " is larger than the limit of " + maxBytes + " bytes"));
		};
	}

	/** Collects a body, and stops reading and fails as soon as it grows past the limit. */
	private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {

		private final long limit;

		private final java.util.function.Supplier<FetchException> tooLarge;

		private final java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();

		private final CompletableFuture<byte[]> result = new CompletableFuture<>();

		private java.util.concurrent.Flow.Subscription subscription;

		BoundedBody(long limit, java.util.function.Supplier<FetchException> tooLarge) {
			this.limit = limit;
			this.tooLarge = tooLarge;
		}

		@Override
		public java.util.concurrent.CompletionStage<byte[]> getBody() {
			return result;
		}

		@Override
		public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
			this.subscription = subscription;
			subscription.request(Long.MAX_VALUE);
		}

		@Override
		public void onNext(List<java.nio.ByteBuffer> buffers) {
			if (result.isDone()) {
				return;
			}
			for (java.nio.ByteBuffer buffer : buffers) {
				if (collected.size() + (long) buffer.remaining() > limit) {
					subscription.cancel();
					result.completeExceptionally(tooLarge.get());
					return;
				}
				byte[] bytes = new byte[buffer.remaining()];
				buffer.get(bytes);
				collected.write(bytes, 0, bytes.length);
			}
		}

		@Override
		public void onError(Throwable throwable) {
			result.completeExceptionally(throwable);
		}

		@Override
		public void onComplete() {
			result.complete(collected.toByteArray());
		}

	}

	private HttpResponse<byte[]> send(HttpRequest request, URI uri, long deadline) {
		CompletableFuture<HttpResponse<byte[]>> future = client.sendAsync(request, bodyHandler(uri));
		try {
			return future.get(remaining(deadline, uri).toNanos(), TimeUnit.NANOSECONDS);
		}
		catch (TimeoutException ex) {
			future.cancel(true);
			throw new FetchException("Timed out after " + timeout.toSeconds() + " s fetching " + uri, ex);
		}
		catch (InterruptedException ex) {
			future.cancel(true);
			Thread.currentThread().interrupt();
			throw new FetchException("Interrupted while fetching " + uri, ex);
		}
		catch (ExecutionException ex) {
			Throwable cause = ex.getCause() == null ? ex : ex.getCause();
			if (cause instanceof FetchException fetchException) {
				throw fetchException;
			}
			if (cause instanceof HttpTimeoutException) {
				throw new FetchException("Timed out after " + timeout.toSeconds() + " s fetching " + uri, cause);
			}
			String reason = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
			throw new FetchException("Could not fetch " + uri + ": " + reason, cause);
		}
	}

	private Duration remaining(long deadline, URI uri) {
		long left = deadline - System.nanoTime();
		if (left <= 0) {
			throw new FetchException("Timed out after " + timeout.toSeconds() + " s fetching " + uri);
		}
		return Duration.ofNanos(left);
	}

	private void checkContentType(URI uri, String contentType, byte[] body, Set<String> allowedTypes) {
		String mediaType = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
		if (mediaType.isEmpty()) {
			throw new FetchException("Response from " + uri + " has no Content-Type, so it cannot be checked");
		}
		boolean pdfBytes = body.length >= PDF_MAGIC.length
				&& java.util.Arrays.equals(body, 0, PDF_MAGIC.length, PDF_MAGIC, 0, PDF_MAGIC.length);
		boolean allowed = allowedTypes.contains(mediaType)
				|| (allowedTypes.contains("application/pdf") && GENERIC_BINARY_TYPES.contains(mediaType) && pdfBytes);
		if (!allowed) {
			throw new FetchException("Content type '" + mediaType + "' from " + uri + " is not allowed (allowed: "
					+ List.copyOf(allowedTypes).stream().sorted().toList() + ")");
		}
	}

	/** The announced Content-Length, or -1 if absent or malformed. */
	private static long declaredLength(HttpHeaders headers) {
		try {
			return headers.firstValueAsLong("Content-Length").orElse(-1);
		}
		catch (NumberFormatException ex) {
			return -1;
		}
	}

	private static URI parse(String url) {
		try {
			return new URI(url.trim());
		}
		catch (Exception ex) {
			throw new FetchException("Invalid URL: " + url, ex);
		}
	}

}
