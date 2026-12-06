package com.edupulse.ingestdynamic.config;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * Settings for dynamic ingestion, bound from {@code app.ingest.*}.
 *
 * @param allowedDomains hosts that may be fetched, each also covering its subdomains; empty allows any public host
 * @param blockPrivateNetworks refuse localhost, private ranges, link-local and cloud metadata addresses
 * @param maxBytes largest response accepted
 * @param timeoutSeconds time allowed for one fetch, headers and body together
 * @param chunkSize approximate maximum chunk length in characters
 * @param chunkOverlap characters repeated at the start of the next chunk
 * @param githubApiBase base URL of the GitHub REST API (overridable for tests)
 * @param githubRawBase base URL for raw file downloads (overridable for tests)
 * @param repoMaxFiles maximum number of documentation files ingested per repository
 * @param requireHttps refuse plain http URLs, including redirects to them
 * @param allowedContentTypes media types accepted from a server; empty means the defaults
 */
@Validated
@ConfigurationProperties("app.ingest")
public record IngestProperties(
		@DefaultValue List<String> allowedDomains,
		@DefaultValue("true") boolean blockPrivateNetworks,
		@DefaultValue("10485760") @Min(1) long maxBytes,
		@DefaultValue("15") @Min(1) int timeoutSeconds,
		@DefaultValue("800") @Min(1) int chunkSize,
		@DefaultValue("100") @Min(0) int chunkOverlap,
		@DefaultValue("https://api.github.com") @NotBlank String githubApiBase,
		@DefaultValue("https://raw.githubusercontent.com") @NotBlank String githubRawBase,
		@DefaultValue("25") @Min(1) int repoMaxFiles,
		@DefaultValue("true") boolean requireHttps,
		@DefaultValue List<String> allowedContentTypes) {

	/** Media types of pages, PDFs and text files; what ingestion can read. */
	public static final List<String> DEFAULT_CONTENT_TYPES = List.of("text/html", "application/xhtml+xml",
			"application/pdf", "text/plain", "text/markdown", "text/x-markdown");

	public IngestProperties {
		if (chunkOverlap >= chunkSize) {
			throw new IllegalArgumentException(
					"app.ingest.chunk-overlap (" + chunkOverlap + ") must be smaller than app.ingest.chunk-size ("
							+ chunkSize + ")");
		}
		List<String> types = allowedContentTypes == null ? List.of() : allowedContentTypes.stream()
				.map(type -> type.trim().toLowerCase(java.util.Locale.ROOT))
				.filter(type -> !type.isEmpty())
				.toList();
		allowedContentTypes = types.isEmpty() ? DEFAULT_CONTENT_TYPES : types;
	}

}
