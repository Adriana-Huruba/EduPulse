package com.edupulse.ingestdynamic.automation;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Checks the {@code X-Signature} header of a webhook: {@code sha256=<hex>}, where the hex is
 * HMAC-SHA256 of the raw request body keyed with the shared secret.
 */
public final class HmacVerifier {

	static final String PREFIX = "sha256=";

	private HmacVerifier() {
	}

	/** @return true only if the secret is set and the header carries the right signature for the body */
	public static boolean verify(String secret, byte[] body, String header) {
		if (secret == null || secret.isBlank() || header == null || !header.startsWith(PREFIX)) {
			return false;
		}
		byte[] provided;
		try {
			provided = HexFormat.of().parseHex(header.substring(PREFIX.length()).trim());
		}
		catch (IllegalArgumentException notHex) {
			return false;
		}
		// Constant time, so the check does not reveal how many leading bytes were right.
		return MessageDigest.isEqual(hmac(secret, body), provided);
	}

	/** The header value a sender would produce for this body. */
	public static String sign(String secret, byte[] body) {
		return PREFIX + HexFormat.of().formatHex(hmac(secret, body));
	}

	private static byte[] hmac(String secret, byte[] body) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return mac.doFinal(body);
		}
		catch (NoSuchAlgorithmException | InvalidKeyException ex) {
			throw new IllegalStateException("HmacSHA256 is not available", ex);
		}
	}

}
