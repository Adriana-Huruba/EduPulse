package com.edupulse.ingestdynamic.automation;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class HmacVerifierTest {

	private static final byte[] BODY = "{\"eventId\":\"e1\"}".getBytes(StandardCharsets.UTF_8);

	@Test
	void acceptsTheSignatureOfTheSameBodyAndSecret() {
		String header = HmacVerifier.sign("s3cret", BODY);

		assertThat(header).startsWith("sha256=");
		assertThat(HmacVerifier.verify("s3cret", BODY, header)).isTrue();
	}

	@Test
	void matchesAKnownHmacSha256Value() {
		// RFC 4231 test case 2: key "Jefe", data "what do ya want for nothing?"
		String header = HmacVerifier.sign("Jefe", "what do ya want for nothing?".getBytes(StandardCharsets.UTF_8));

		assertThat(header).isEqualTo("sha256=5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
	}

	@Test
	void rejectsAWrongSecret() {
		assertThat(HmacVerifier.verify("other", BODY, HmacVerifier.sign("s3cret", BODY))).isFalse();
	}

	@Test
	void rejectsABodyThatWasChangedAfterSigning() {
		String header = HmacVerifier.sign("s3cret", BODY);

		assertThat(HmacVerifier.verify("s3cret", "{\"eventId\":\"e2\"}".getBytes(StandardCharsets.UTF_8), header))
				.isFalse();
	}

	@Test
	void rejectsMissingOrMalformedHeaders() {
		String valid = HmacVerifier.sign("s3cret", BODY);

		assertThat(HmacVerifier.verify("s3cret", BODY, null)).isFalse();
		assertThat(HmacVerifier.verify("s3cret", BODY, "")).isFalse();
		assertThat(HmacVerifier.verify("s3cret", BODY, valid.substring("sha256=".length()))).isFalse();
		assertThat(HmacVerifier.verify("s3cret", BODY, "sha256=not-hex")).isFalse();
		assertThat(HmacVerifier.verify("s3cret", BODY, "sha256=")).isFalse();
		assertThat(HmacVerifier.verify("s3cret", BODY, valid.substring(0, valid.length() - 2))).isFalse();
		assertThat(HmacVerifier.verify("s3cret", BODY, "sha1=" + valid.substring("sha256=".length()))).isFalse();
	}

	@Test
	void neverAcceptsAnythingWithoutASecret() {
		String signedWithSomeKey = HmacVerifier.sign("any-key", BODY);

		assertThat(HmacVerifier.verify("", BODY, signedWithSomeKey)).isFalse();
		assertThat(HmacVerifier.verify("  ", BODY, signedWithSomeKey)).isFalse();
		assertThat(HmacVerifier.verify(null, BODY, signedWithSomeKey)).isFalse();
	}

}
