package com.edupulse.ingestdynamic.fetch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.edupulse.ingestdynamic.support.LogCapture;
import com.edupulse.ingestdynamic.support.TestProperties;

import ch.qos.logback.classic.Level;

/**
 * Story 2, Task 4: the URL rules, one negative test per rule. The resolver is replaced so the
 * tests need no DNS; IP literals are parsed for real.
 */
class UrlPolicyTest {

	private static final Pattern LITERAL = Pattern.compile("[0-9a-fA-F:.]+");

	private static final Map<String, String> DNS = Map.of(
			"docs.example.com", "93.184.216.34",
			"example.com", "93.184.216.34",
			"evil.example.net", "10.1.2.3",
			"rebind.example.net", "169.254.169.254",
			"loopback.example.net", "127.0.0.1");

	private static UrlPolicy.AddressResolver resolver() {
		return host -> {
			if (DNS.containsKey(host)) {
				return new InetAddress[] { InetAddress.getByName(DNS.get(host)) };
			}
			if (host.equals("mixed.example.net")) {
				return new InetAddress[] { InetAddress.getByName("93.184.216.34"), InetAddress.getByName("192.168.0.9") };
			}
			if (LITERAL.matcher(host).matches()) {
				return InetAddress.getAllByName(host);
			}
			throw new UnknownHostException(host);
		};
	}

	private static UrlPolicy policy(List<String> allowed, boolean blockPrivate, boolean requireHttps) {
		return new UrlPolicy(TestProperties.policy(allowed, blockPrivate, requireHttps, 1000, 5), resolver());
	}

	private static UrlPolicy strict() {
		return policy(List.of(), true, true);
	}

	// --- private networks -------------------------------------------------------------------

	@ParameterizedTest
	@ValueSource(strings = {
			"https://127.0.0.1/", "https://127.1.2.3/x", "https://0.0.0.0/",
			"https://10.0.0.1/", "https://10.255.255.255/", "https://172.16.0.1/", "https://172.31.255.255/",
			"https://192.168.1.1/", "https://100.64.0.1/", "https://198.18.0.1/", "https://224.0.0.1/",
			"https://255.255.255.255/" })
	void blocksLoopbackPrivateAndReservedIpv4(String url) {
		assertThatThrownBy(() -> strict().check(URI.create(url)))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("internal address");
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"https://169.254.169.254/latest/meta-data/", "https://169.254.169.254/computeMetadata/v1/",
			"https://169.254.0.1/", "https://[fd00:ec2::254]/latest/meta-data/", "https://[fe80::1]/" })
	void blocksCloudMetadataAddresses(String url) {
		assertThatThrownBy(() -> strict().check(URI.create(url)))
				.isInstanceOf(UrlBlockedException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"https://[::1]/", "https://[::]/", "https://[fc00::1]/", "https://[fd12:3456::1]/", "https://[ff02::1]/",
			"https://[::ffff:127.0.0.1]/", "https://[::ffff:169.254.169.254]/", "https://[::ffff:10.0.0.1]/",
			"https://[64:ff9b::7f00:1]/", "https://[2002:7f00:1::]/" })
	void blocksLoopbackAndInternalIpv6IncludingEmbeddedIpv4(String url) {
		assertThatThrownBy(() -> strict().check(URI.create(url)))
				.isInstanceOf(UrlBlockedException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"https://localhost/", "https://LOCALHOST:8443/", "https://localhost./", "https://app.localhost/",
			"https://printer.local/", "https://metadata.google.internal/computeMetadata/v1/",
			"https://nas.home.arpa/", "https://intranet/", "https://2130706433/", "https://0x7f000001/",
			"https://127.1/" })
	void blocksLocalAndInternalNames(String url) {
		assertThatThrownBy(() -> strict().check(URI.create(url)))
				.isInstanceOf(UrlBlockedException.class);
	}

	@Test
	void blocksANameThatResolvesToAPrivateAddress() {
		assertThatThrownBy(() -> strict().check(URI.create("https://evil.example.net/")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("resolves to 10.1.2.3");
		assertThatThrownBy(() -> strict().check(URI.create("https://rebind.example.net/")))
				.hasMessageContaining("169.254.169.254");
		assertThatThrownBy(() -> strict().check(URI.create("https://loopback.example.net/")))
				.hasMessageContaining("127.0.0.1");
	}

	@Test
	void blocksANameWhenAnyOfItsAddressesIsPrivate() {
		assertThatThrownBy(() -> strict().check(URI.create("https://mixed.example.net/")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("192.168.0.9");
	}

	@Test
	void blocksANameThatDoesNotResolve() {
		assertThatThrownBy(() -> strict().check(URI.create("https://no-such-host.example.org/")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("Could not resolve");
	}

	@Test
	void allowsPublicHostsAndPublicIpLiterals() {
		assertThatCode(() -> {
			strict().check(URI.create("https://docs.example.com/guide?page=2"));
			strict().check(URI.create("https://93.184.216.34/"));
			strict().check(URI.create("https://8.8.8.8/"));
			strict().check(URI.create("https://[2606:2800:220:1:248:1893:25c8:1946]/"));
		}).doesNotThrowAnyException();
	}

	@Test
	void privateNetworkBlockingCanBeSwitchedOffForLocalDevelopment() {
		UrlPolicy open = policy(List.of(), false, false);

		assertThatCode(() -> {
			open.check(URI.create("http://127.0.0.1:8080/"));
			open.check(URI.create("http://localhost/"));
			open.check(URI.create("http://169.254.169.254/"));
		}).doesNotThrowAnyException();
	}

	// --- scheme -----------------------------------------------------------------------------

	@ParameterizedTest
	@ValueSource(strings = { "ftp://example.com/file", "file:///etc/passwd", "gopher://example.com/", "jar:https://example.com!/a",
			"data:text/html,hello", "javascript:alert(1)" })
	void blocksSchemesOtherThanHttp(String url) {
		assertThatThrownBy(() -> policy(List.of(), false, false).check(URI.create(url)))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("Unsupported URL scheme");
	}

	@Test
	void httpIsRefusedWhenHttpsIsRequired() {
		assertThatThrownBy(() -> strict().check(URI.create("http://docs.example.com/guide")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("Only https URLs are allowed");
	}

	@Test
	void httpIsAllowedWhenHttpsIsNotRequired() {
		assertThatCode(() -> policy(List.of(), true, false).check(URI.create("http://docs.example.com/guide")))
				.doesNotThrowAnyException();
	}

	@Test
	void blocksUrlsWithCredentialsAndUrlsWithoutAHost() {
		assertThatThrownBy(() -> strict().check(URI.create("https://user:secret@docs.example.com/")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("credentials");
		assertThatThrownBy(() -> strict().check(URI.create("https:///path")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("no host");
	}

	// --- allowlist --------------------------------------------------------------------------

	@Test
	void anAllowlistRefusesHostsOutsideIt() {
		UrlPolicy allowlisted = policy(List.of("example.com"), true, true);

		assertThatThrownBy(() -> allowlisted.check(URI.create("https://evil.example.net/")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("not in the allowed domains");
	}

	@ParameterizedTest
	@ValueSource(strings = { "https://notexample.com/", "https://example.com.evil.example.net/",
			"https://example.com@evil.example.net/", "https://evilexample.com/", "https://example.org/" })
	void lookAlikeHostsDoNotMatchTheAllowlist(String url) {
		UrlPolicy allowlisted = policy(List.of("example.com"), true, true);

		assertThatThrownBy(() -> allowlisted.check(URI.create(url))).isInstanceOf(UrlBlockedException.class);
	}

	@Test
	void anAllowlistAcceptsTheDomainAndItsSubdomainsIgnoringCaseAndWildcards() {
		UrlPolicy allowlisted = policy(List.of(" *.Example.COM ", ""), true, true);

		assertThatCode(() -> {
			allowlisted.check(URI.create("https://example.com/"));
			allowlisted.check(URI.create("https://docs.example.com/a"));
			allowlisted.check(URI.create("https://DOCS.EXAMPLE.COM./a"));
		}).doesNotThrowAnyException();
	}

	@Test
	void theAllowlistDoesNotLiftTheNetworkBlock() {
		UrlPolicy allowlisted = policy(List.of("example.net"), true, true);

		// The name is on the allowlist but points inside the network.
		assertThatThrownBy(() -> allowlisted.check(URI.create("https://evil.example.net/")))
				.isInstanceOf(UrlBlockedException.class)
				.hasMessageContaining("10.1.2.3");
	}

	// --- logging ----------------------------------------------------------------------------

	@Test
	void aBlockedRequestIsLoggedWithoutCredentialsOrQueryString() {
		try (LogCapture logs = new LogCapture(UrlPolicy.class)) {
			assertThatThrownBy(() -> strict().check(URI.create("https://user:topsecret@127.0.0.1/admin?token=abc123")))
					.isInstanceOf(UrlBlockedException.class);

			assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
					.contains("Blocked outbound request", "127.0.0.1/admin")
					.doesNotContain("topsecret", "abc123", "token"));
		}
	}

	@Test
	void switchingProtectionsOffIsLoggedAtStartup() {
		try (LogCapture logs = new LogCapture(UrlPolicy.class)) {
			policy(List.of(), false, false);

			assertThat(logs.messages(Level.WARN)).anyMatch(m -> m.contains("No domain allowlist"))
					.anyMatch(m -> m.contains("Private network blocking is OFF"))
					.anyMatch(m -> m.contains("HTTPS-only is OFF"));
		}
	}

}
