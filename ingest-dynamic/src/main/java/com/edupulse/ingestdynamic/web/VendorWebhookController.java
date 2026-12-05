package com.edupulse.ingestdynamic.web;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.edupulse.ingestdynamic.automation.EventDeduplicator;
import com.edupulse.ingestdynamic.automation.HmacVerifier;
import com.edupulse.ingestdynamic.automation.RetryingJobQueue;
import com.edupulse.ingestdynamic.config.AutomationProperties;
import com.edupulse.ingestdynamic.ingest.IngestionService;
import com.edupulse.ingestdynamic.ingest.SourceRequest;
import com.edupulse.ingestdynamic.ingest.SourceResult;

import tools.jackson.databind.json.JsonMapper;

/**
 * Receives vendor notifications. The body is JSON, {@code {"eventId": "...", "sources": [{"url": "..."}]}},
 * and must be signed: the {@code X-Signature} header is {@code sha256=} followed by the hex
 * HMAC-SHA256 of the raw body, keyed with {@code VENDOR_WEBHOOK_SECRET}. A valid notification
 * queues one ingestion job per source and is answered right away with 202; the ingestion
 * (and its retries) run in the background.
 */
@RestController
@RequestMapping("/webhooks")
public class VendorWebhookController {

	private static final Logger log = LoggerFactory.getLogger(VendorWebhookController.class);

	static final int MAX_BODY_BYTES = 1024 * 1024;

	static final int MAX_SOURCES = 50;

	private static final int MAX_EVENT_ID_LENGTH = 200;

	/** The notification body. */
	record Notification(String eventId, List<SourceRequest> sources) {
	}

	private final AutomationProperties properties;

	private final EventDeduplicator deduplicator;

	private final RetryingJobQueue queue;

	private final IngestionService ingestion;

	private final JsonMapper mapper = JsonMapper.builder().build();

	public VendorWebhookController(AutomationProperties properties, EventDeduplicator deduplicator,
			RetryingJobQueue queue, IngestionService ingestion) {
		this.properties = properties;
		this.deduplicator = deduplicator;
		this.queue = queue;
		this.ingestion = ingestion;
	}

	@PostMapping("/vendor")
	public ResponseEntity<Map<String, Object>> receive(
			@RequestHeader(name = "X-Signature", required = false) String signature, @RequestBody byte[] body) {
		if (properties.webhookSecret().isBlank()) {
			log.error("Rejected webhook: VENDOR_WEBHOOK_SECRET is not set, so no signature can be checked");
			return reply(HttpStatus.SERVICE_UNAVAILABLE, "error", "webhook receiver is not configured");
		}
		if (body.length > MAX_BODY_BYTES) {
			log.warn("Rejected webhook: body of {} bytes is over the limit of {}", body.length, MAX_BODY_BYTES);
			return reply(HttpStatus.CONTENT_TOO_LARGE, "error", "body too large");
		}
		if (!HmacVerifier.verify(properties.webhookSecret(), body, signature)) {
			log.warn("Rejected webhook: signature {}", signature == null ? "missing" : "does not match");
			return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
		}

		Notification notification;
		try {
			notification = mapper.readValue(body, Notification.class);
		}
		catch (RuntimeException ex) {
			log.warn("Rejected webhook: body is not valid JSON of the expected shape: {}", ex.getMessage());
			return reply(HttpStatus.BAD_REQUEST, "error", "body must be {\"eventId\": \"...\", \"sources\": [{\"url\": \"...\"}]}");
		}
		String problem = validate(notification);
		if (problem != null) {
			log.warn("Rejected webhook: {}", problem);
			return reply(HttpStatus.BAD_REQUEST, "error", problem);
		}

		if (!deduplicator.firstTime(notification.eventId())) {
			log.info("Ignored webhook event {}: already received", notification.eventId());
			return reply(HttpStatus.OK, "status", "duplicate", "eventId", notification.eventId());
		}
		int queued = 0;
		for (SourceRequest source : notification.sources()) {
			if (queue.submit(new IngestJob(source, ingestion))) {
				queued++;
			}
		}
		log.info("Accepted webhook event {}: {} of {} sources queued", notification.eventId(), queued,
				notification.sources().size());
		return reply(HttpStatus.ACCEPTED, "status", "accepted", "eventId", notification.eventId(), "queued", queued);
	}

	private static String validate(Notification n) {
		if (n == null || n.eventId() == null || n.eventId().isBlank() || n.eventId().length() > MAX_EVENT_ID_LENGTH) {
			return "eventId is required (at most " + MAX_EVENT_ID_LENGTH + " characters)";
		}
		if (n.sources() == null || n.sources().isEmpty() || n.sources().size() > MAX_SOURCES) {
			return "sources must hold 1 to " + MAX_SOURCES + " entries";
		}
		for (SourceRequest source : n.sources()) {
			if (source == null || source.url() == null || source.url().isBlank()) {
				return "every source needs a url";
			}
		}
		return null;
	}

	private static ResponseEntity<Map<String, Object>> reply(HttpStatus status, Object... keysAndValues) {
		Map<String, Object> body = new java.util.LinkedHashMap<>();
		for (int i = 0; i < keysAndValues.length; i += 2) {
			body.put((String) keysAndValues[i], keysAndValues[i + 1]);
		}
		return ResponseEntity.status(status).body(body);
	}

	/** Ingests one source; a failed result is thrown so the queue retries it. */
	private record IngestJob(SourceRequest source, IngestionService ingestion) implements RetryingJobQueue.Job {

		@Override
		public String key() {
			return "ingest:" + source.url();
		}

		@Override
		public String description() {
			return "ingest " + source.url();
		}

		@Override
		public void run() {
			SourceResult result = ingestion.ingestOne(source);
			if (result.status() != SourceResult.Status.OK) {
				throw new IllegalStateException(result.error());
			}
		}

	}

}
