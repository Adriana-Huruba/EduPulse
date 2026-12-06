package com.edupulse.ingestdynamic.support;

import java.util.List;

import com.edupulse.ingestdynamic.config.IngestProperties;

/** Builders for {@link IngestProperties} in tests. */
public final class TestProperties {

	private TestProperties() {
	}

	/**
	 * Settings for tests that fetch from a stub server on this machine: private-network blocking
	 * and HTTPS-only are off, because the stub is plain http on 127.0.0.1. Tests of the security
	 * controls use {@link #secure} instead.
	 */
	public static IngestProperties local(long maxBytes, int timeoutSeconds, int chunkSize, int chunkOverlap,
			String githubApiBase, String githubRawBase, int repoMaxFiles) {
		return new IngestProperties(List.of(), false, maxBytes, timeoutSeconds, chunkSize, chunkOverlap, githubApiBase,
				githubRawBase, repoMaxFiles, false, List.of());
	}

	/** Chosen security switches with otherwise ordinary settings, for tests of one control at a time. */
	public static IngestProperties policy(List<String> allowedDomains, boolean blockPrivateNetworks, boolean requireHttps,
			long maxBytes, int timeoutSeconds) {
		return new IngestProperties(allowedDomains, blockPrivateNetworks, maxBytes, timeoutSeconds, 800, 100,
				"https://api.github.com", "https://raw.githubusercontent.com", 25, requireHttps, List.of());
	}

	/** The production defaults for the security controls, with the given allowlist and limits. */
	public static IngestProperties secure(List<String> allowedDomains, long maxBytes, int timeoutSeconds) {
		return new IngestProperties(allowedDomains, true, maxBytes, timeoutSeconds, 800, 100, "https://api.github.com",
				"https://raw.githubusercontent.com", 25, true, List.of());
	}

}
