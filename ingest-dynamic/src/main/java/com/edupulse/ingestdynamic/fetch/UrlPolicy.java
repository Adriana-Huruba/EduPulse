package com.edupulse.ingestdynamic.fetch;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.edupulse.ingestdynamic.config.IngestProperties;

/**
 * Decides whether a URL may be fetched. {@link HttpSourceFetcher} asks before every request,
 * including every redirect hop, so a redirect cannot lead somewhere the first URL could not.
 *
 * <p>The rules, in order: only {@code http(s)} (only {@code https} when
 * {@code app.ingest.require-https} is on); no credentials in the URL; the host must match the
 * allowlist when one is configured; and with {@code app.ingest.block-private-networks} on, the
 * host must not be a local or internal name and must not resolve to a loopback, private,
 * link-local (cloud metadata, 169.254.169.254), carrier-grade NAT, multicast or otherwise
 * reserved address. Every address the name resolves to is checked, not just the first.
 *
 * <p>Limit: the check resolves the name, and the HTTP client resolves it again when it connects.
 * A DNS server that answers differently the second time (DNS rebinding) can get past the check.
 * Pinning the connection to the checked address needs a different HTTP client.
 */
@Component
public class UrlPolicy {

	/** Resolves a host name to all its addresses; replaceable so tests need no DNS. */
	@FunctionalInterface
	public interface AddressResolver {

		InetAddress[] resolve(String host) throws UnknownHostException;

	}

	private static final Logger log = LoggerFactory.getLogger(UrlPolicy.class);

	private static final List<String> INTERNAL_SUFFIXES = List.of(".localhost", ".local", ".internal", ".localdomain",
			".home.arpa");

	private final boolean requireHttps;

	private final boolean blockPrivateNetworks;

	private final List<String> allowedDomains;

	private final AddressResolver resolver;

	@Autowired
	public UrlPolicy(IngestProperties properties) {
		this(properties, InetAddress::getAllByName);
	}

	public UrlPolicy(IngestProperties properties, AddressResolver resolver) {
		this.requireHttps = properties.requireHttps();
		this.blockPrivateNetworks = properties.blockPrivateNetworks();
		this.allowedDomains = properties.allowedDomains().stream()
				.map(UrlPolicy::normalizeDomain)
				.filter(domain -> !domain.isEmpty())
				.toList();
		this.resolver = resolver;
		log.info("URL policy: https only={}, block private networks={}, allowed domains={}", requireHttps,
				blockPrivateNetworks, allowedDomains.isEmpty() ? "any public host" : allowedDomains);
		if (allowedDomains.isEmpty()) {
			log.warn("No domain allowlist (app.ingest.allowed-domains): any public host can be fetched");
		}
		if (!blockPrivateNetworks) {
			log.warn("Private network blocking is OFF (app.ingest.block-private-networks=false): "
					+ "localhost, private ranges and cloud metadata addresses can be fetched");
		}
		if (!requireHttps) {
			log.warn("HTTPS-only is OFF (app.ingest.require-https=false): plain http URLs can be fetched");
		}
	}

	/**
	 * @throws UrlBlockedException if the URL must not be fetched
	 */
	public void check(URI uri) {
		try {
			verify(uri);
		}
		catch (UrlBlockedException ex) {
			log.warn("Blocked outbound request to {}: {}", describe(uri), ex.getMessage());
			throw ex;
		}
	}

	private void verify(URI uri) {
		String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
		if (!scheme.equals("http") && !scheme.equals("https")) {
			throw new UrlBlockedException("Unsupported URL scheme '" + scheme + "' in " + describe(uri));
		}
		if (requireHttps && !scheme.equals("https")) {
			throw new UrlBlockedException("Only https URLs are allowed, not " + scheme + ": " + describe(uri));
		}
		if (uri.getRawUserInfo() != null) {
			throw new UrlBlockedException("URLs with credentials are not allowed: " + describe(uri));
		}
		String host = hostOf(uri);
		if (host.isEmpty()) {
			throw new UrlBlockedException("URL has no host: " + describe(uri));
		}
		if (!allowedDomains.isEmpty() && allowedDomains.stream().noneMatch(d -> host.equals(d) || host.endsWith("." + d))) {
			throw new UrlBlockedException("Host '" + host + "' is not in the allowed domains");
		}
		if (blockPrivateNetworks) {
			blockInternal(host);
		}
	}

	private void blockInternal(String host) {
		boolean ipv6Literal = host.indexOf(':') >= 0;
		if (host.equals("localhost") || INTERNAL_SUFFIXES.stream().anyMatch(host::endsWith)
				|| (!ipv6Literal && host.indexOf('.') < 0)) {
			throw new UrlBlockedException("Host '" + host + "' is a local or internal name");
		}
		InetAddress[] addresses;
		try {
			addresses = resolver.resolve(host);
		}
		catch (UnknownHostException ex) {
			throw new UrlBlockedException("Could not resolve host '" + host + "'");
		}
		for (InetAddress address : addresses) {
			if (isInternal(address)) {
				throw new UrlBlockedException("Host '" + host + "' resolves to " + address.getHostAddress()
						+ ", a loopback, private, link-local or otherwise internal address");
			}
		}
	}

	/** True for addresses that must never be reached from here: anything not on the public internet. */
	static boolean isInternal(InetAddress address) {
		byte[] b = address.getAddress();
		if (b.length == 4) {
			return isInternalV4(b[0] & 0xFF, b[1] & 0xFF, b[2] & 0xFF);
		}
		if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
				|| address.isSiteLocalAddress() || address.isMulticastAddress()) {
			return true;
		}
		if ((b[0] & 0xFE) == 0xFC) {
			return true; // fc00::/7, unique local (includes the AWS IPv6 metadata address fd00:ec2::254)
		}
		if (zero(b, 0, 12)) {
			return true; // ::/96: the unspecified address, ::1 and IPv4-compatible addresses
		}
		if (zero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
			return isInternalV4(b[12] & 0xFF, b[13] & 0xFF, b[14] & 0xFF); // ::ffff:a.b.c.d
		}
		if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B && zero(b, 4, 12)) {
			return isInternalV4(b[12] & 0xFF, b[13] & 0xFF, b[14] & 0xFF); // 64:ff9b::/96 (NAT64)
		}
		if (b[0] == 0x20 && b[1] == 0x02) {
			return isInternalV4(b[2] & 0xFF, b[3] & 0xFF, b[4] & 0xFF); // 2002::/16 (6to4)
		}
		return b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D && (b[3] & 0xFF) == 0xB8; // 2001:db8::/32 (documentation)
	}

	private static boolean isInternalV4(int a, int b, int c) {
		return a == 0 // 0.0.0.0/8
				|| a == 10 // 10.0.0.0/8
				|| (a == 100 && b >= 64 && b <= 127) // 100.64.0.0/10 carrier-grade NAT
				|| a == 127 // loopback
				|| (a == 169 && b == 254) // link-local, includes the cloud metadata address 169.254.169.254
				|| (a == 172 && b >= 16 && b <= 31) // 172.16.0.0/12
				|| (a == 192 && b == 0 && (c == 0 || c == 2)) // 192.0.0.0/24 and TEST-NET-1
				|| (a == 192 && b == 168) // 192.168.0.0/16
				|| (a == 198 && (b == 18 || b == 19)) // 198.18.0.0/15 benchmarking
				|| (a == 198 && b == 51 && c == 100) // TEST-NET-2
				|| (a == 203 && b == 0 && c == 113) // TEST-NET-3
				|| a >= 224; // multicast, reserved and the broadcast address
	}

	private static boolean zero(byte[] bytes, int from, int to) {
		for (int i = from; i < to; i++) {
			if (bytes[i] != 0) {
				return false;
			}
		}
		return true;
	}

	private static String hostOf(URI uri) {
		String host = uri.getHost();
		if (host == null) {
			return "";
		}
		host = host.toLowerCase(Locale.ROOT);
		if (host.startsWith("[") && host.endsWith("]")) {
			host = host.substring(1, host.length() - 1);
		}
		return host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
	}

	private static String normalizeDomain(String domain) {
		String d = domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT);
		while (d.startsWith("*.") || d.startsWith(".")) {
			d = d.substring(d.startsWith("*.") ? 2 : 1);
		}
		return d.endsWith(".") ? d.substring(0, d.length() - 1) : d;
	}

	/** The URL without credentials and query string, safe to put in a log line. */
	static String describe(URI uri) {
		String host = uri.getHost() == null ? "" : uri.getHost();
		String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
		String path = uri.getRawPath() == null ? "" : uri.getRawPath();
		String scheme = uri.getScheme() == null ? "" : uri.getScheme() + "://";
		return scheme + host + port + path;
	}

	@Override
	public String toString() {
		return "UrlPolicy[requireHttps=" + requireHttps + ", blockPrivateNetworks=" + blockPrivateNetworks
				+ ", allowedDomains=" + Arrays.toString(allowedDomains.toArray()) + "]";
	}

}
