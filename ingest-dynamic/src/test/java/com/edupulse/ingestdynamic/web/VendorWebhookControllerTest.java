package com.edupulse.ingestdynamic.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.edupulse.ingestdynamic.automation.EventDeduplicator;
import com.edupulse.ingestdynamic.automation.HmacVerifier;
import com.edupulse.ingestdynamic.automation.RetryingJobQueue;
import com.edupulse.ingestdynamic.config.AutomationProperties;
import com.edupulse.ingestdynamic.ingest.IngestionService;
import com.edupulse.ingestdynamic.ingest.SourceRequest;
import com.edupulse.ingestdynamic.ingest.SourceResult;

class VendorWebhookControllerTest {

	private static final String SECRET = "test-secret";

	private static final String VALID = """
			{"eventId":"evt-1","sources":[{"url":"https://vendor.example/docs/a.html"},{"url":"https://vendor.example/docs/b.pdf","type":"PDF"}]}
			""";

	private IngestionService ingestion;

	private RetryingJobQueue queue;

	private MockMvc mvc;

	@BeforeEach
	void setUp() {
		ingestion = mock(IngestionService.class);
		when(ingestion.ingestOne(any(SourceRequest.class))).thenAnswer(call -> new SourceResult(
				((SourceRequest) call.getArgument(0)).url(), SourceResult.Status.OK, 1, 0, 3, 1, null));
		queue = new RetryingJobQueue(1, Duration.ofMillis(10), Duration.ofMillis(10));
		mvc = controllerWith(SECRET);
	}

	@AfterEach
	void tearDown() {
		queue.close();
	}

	private MockMvc controllerWith(String secret) {
		AutomationProperties properties = new AutomationProperties("", Duration.ofSeconds(5), secret,
				Duration.ofHours(1), 1, Duration.ofMillis(10), Duration.ofMillis(10));
		return MockMvcBuilders.standaloneSetup(
				new VendorWebhookController(properties, new EventDeduplicator(properties), queue, ingestion)).build();
	}

	private static String sign(String body) {
		return HmacVerifier.sign(SECRET, body.getBytes(StandardCharsets.UTF_8));
	}

	private org.springframework.test.web.servlet.ResultActions send(String body, String signature) throws Exception {
		var request = post("/webhooks/vendor").contentType(MediaType.APPLICATION_JSON).content(body);
		if (signature != null) {
			request.header("X-Signature", signature);
		}
		return mvc.perform(request);
	}

	@Test
	void aValidSignedNotificationQueuesIngestionOfEverySource() throws Exception {
		send(VALID, sign(VALID))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.status").value("accepted"))
				.andExpect(jsonPath("$.eventId").value("evt-1"))
				.andExpect(jsonPath("$.queued").value(2));

		verify(ingestion, timeout(2000)).ingestOne(new SourceRequest("https://vendor.example/docs/a.html", null));
		verify(ingestion, timeout(2000)).ingestOne(
				new SourceRequest("https://vendor.example/docs/b.pdf", com.edupulse.ingestdynamic.ingest.SourceType.PDF));
	}

	@Test
	void aWrongSignatureIsRejectedWith401AndNothingIsIngested() throws Exception {
		send(VALID, HmacVerifier.sign("another-secret", VALID.getBytes(StandardCharsets.UTF_8)))
				.andExpect(status().isUnauthorized())
				.andExpect(content().string(""));

		verify(ingestion, after(300).never()).ingestOne(any());
	}

	@Test
	void aMissingOrMalformedSignatureIsRejectedWith401() throws Exception {
		send(VALID, null).andExpect(status().isUnauthorized());
		send(VALID, "").andExpect(status().isUnauthorized());
		send(VALID, "sha256=zzzz").andExpect(status().isUnauthorized());
		send(VALID, sign(VALID).substring("sha256=".length())).andExpect(status().isUnauthorized());

		verify(ingestion, after(300).never()).ingestOne(any());
	}

	@Test
	void aBodyChangedAfterSigningIsRejected() throws Exception {
		String signature = sign(VALID);
		String tampered = VALID.replace("vendor.example", "evil.example");

		send(tampered, signature).andExpect(status().isUnauthorized());

		verify(ingestion, after(300).never()).ingestOne(any());
	}

	@Test
	void withoutAConfiguredSecretEveryRequestIsRefused() throws Exception {
		mvc = controllerWith("");

		send(VALID, sign(VALID)).andExpect(status().isServiceUnavailable());

		verify(ingestion, after(300).never()).ingestOne(any());
	}

	@Test
	void theSameEventDeliveredTwiceIsIngestedOnce() throws Exception {
		send(VALID, sign(VALID)).andExpect(status().isAccepted());
		verify(ingestion, timeout(2000).times(2)).ingestOne(any());

		send(VALID, sign(VALID))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("duplicate"));

		verify(ingestion, after(300).times(2)).ingestOne(any());
	}

	@Test
	void aDifferentEventIdIsProcessedAgain() throws Exception {
		send(VALID, sign(VALID)).andExpect(status().isAccepted());
		verify(ingestion, timeout(2000).times(2)).ingestOne(any());

		String second = VALID.replace("evt-1", "evt-2");
		send(second, sign(second)).andExpect(status().isAccepted());

		verify(ingestion, timeout(2000).times(4)).ingestOne(any());
	}

	@Test
	void aSignedButMalformedBodyIsA400() throws Exception {
		String notJson = "this is not json";
		send(notJson, sign(notJson)).andExpect(status().isBadRequest());

		String noEventId = "{\"sources\":[{\"url\":\"https://vendor.example/a\"}]}";
		send(noEventId, sign(noEventId)).andExpect(status().isBadRequest());

		String noSources = "{\"eventId\":\"e\",\"sources\":[]}";
		send(noSources, sign(noSources)).andExpect(status().isBadRequest());

		String blankUrl = "{\"eventId\":\"e\",\"sources\":[{\"url\":\" \"}]}";
		send(blankUrl, sign(blankUrl)).andExpect(status().isBadRequest());

		String unknownType = "{\"eventId\":\"e\",\"sources\":[{\"url\":\"https://vendor.example/a\",\"type\":\"FTP\"}]}";
		send(unknownType, sign(unknownType)).andExpect(status().isBadRequest());

		String tooMany = "{\"eventId\":\"e\",\"sources\":["
				+ "{\"url\":\"https://vendor.example/a\"},".repeat(VendorWebhookController.MAX_SOURCES)
				+ "{\"url\":\"https://vendor.example/a\"}]}";
		send(tooMany, sign(tooMany)).andExpect(status().isBadRequest());

		verify(ingestion, after(300).never()).ingestOne(any());
	}

	@Test
	void anOversizedBodyIsRejectedBeforeAnythingElse() throws Exception {
		String huge = "x".repeat(VendorWebhookController.MAX_BODY_BYTES + 1);

		send(huge, sign(huge)).andExpect(status().isContentTooLarge());

		verify(ingestion, never()).ingestOne(any());
	}

}
