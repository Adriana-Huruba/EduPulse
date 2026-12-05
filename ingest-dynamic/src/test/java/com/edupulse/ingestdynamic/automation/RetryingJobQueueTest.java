package com.edupulse.ingestdynamic.automation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.edupulse.ingestdynamic.support.LogCapture;

import ch.qos.logback.classic.Level;

class RetryingJobQueueTest {

	private RetryingJobQueue queue;

	private LogCapture logs;

	@AfterEach
	void tearDown() {
		queue.close();
		logs.close();
	}

	private void start(int maxAttempts, long initialMillis, long maxMillis) {
		queue = new RetryingJobQueue(maxAttempts, Duration.ofMillis(initialMillis), Duration.ofMillis(maxMillis));
		logs = new LogCapture(RetryingJobQueue.class);
	}

	private static RetryingJobQueue.Job job(String key, ThrowingRunnable action) {
		return new RetryingJobQueue.Job() {
			@Override
			public String key() {
				return key;
			}

			@Override
			public String description() {
				return "job " + key;
			}

			@Override
			public void run() throws Exception {
				action.run();
			}
		};
	}

	private interface ThrowingRunnable {

		void run() throws Exception;

	}

	@Test
	void aSucceedingJobRunsOnce() {
		start(3, 10, 100);
		AtomicInteger runs = new AtomicInteger();

		assertThat(queue.submit(job("a", runs::incrementAndGet))).isTrue();

		LogCapture.waitUntil("the job to run", () -> runs.get() == 1);
		LogCapture.waitUntil("the job to be reported", () -> !logs.messages(Level.INFO).stream()
				.filter(m -> m.startsWith("Job succeeded")).toList().isEmpty());
		assertThat(queue.waitingJobs()).isZero();
		assertThat(logs.messages(Level.WARN)).isEmpty();
	}

	@Test
	void aFailingJobIsRetriedWithGrowingBackoffUntilItSucceeds() {
		start(5, 20, 1000);
		AtomicInteger runs = new AtomicInteger();

		queue.submit(job("flaky", () -> {
			if (runs.incrementAndGet() < 3) {
				throw new IllegalStateException("HTTP 503 from upstream");
			}
		}));

		LogCapture.waitUntil("the third attempt", () -> runs.get() == 3);
		LogCapture.waitUntil("the success to be logged", () -> logs.messages(Level.INFO).stream()
				.anyMatch(m -> m.contains("Job succeeded") && m.contains("attempt 3")));
		// Failures and retries are visible in the log, with the reason and the wait.
		assertThat(logs.messages(Level.WARN)).hasSize(2);
		assertThat(logs.messages(Level.WARN).get(0)).contains("job flaky", "attempt 1/5", "HTTP 503", "Retrying in 20 ms");
		assertThat(logs.messages(Level.WARN).get(1)).contains("attempt 2/5", "Retrying in 40 ms");
		assertThat(logs.messages(Level.ERROR)).isEmpty();
	}

	@Test
	void aJobThatKeepsFailingIsGivenUpAfterTheMaximumAttempts() throws Exception {
		start(3, 10, 100);
		AtomicInteger runs = new AtomicInteger();

		queue.submit(job("broken", () -> {
			runs.incrementAndGet();
			throw new IllegalStateException("No readable text found");
		}));

		LogCapture.waitUntil("the give-up message", () -> !logs.messages(Level.ERROR).isEmpty());
		Thread.sleep(150);
		assertThat(runs.get()).isEqualTo(3);
		assertThat(logs.messages(Level.ERROR)).hasSize(1);
		assertThat(logs.messages(Level.ERROR).get(0)).contains("failed permanently", "job broken", "3 attempts",
				"No readable text found");
		assertThat(queue.waitingJobs()).isZero();
	}

	@Test
	void aJobWaitingWithTheSameKeyIsNotQueuedTwice() throws Exception {
		start(1, 10, 100);
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger runs = new AtomicInteger();
		queue.submit(job("page", () -> {
			started.countDown();
			release.await(5, TimeUnit.SECONDS);
			runs.incrementAndGet();
		}));
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

		// The first run is under way, so a new trigger may queue a fresh job (the run may have read old content) ...
		assertThat(queue.submit(job("page", runs::incrementAndGet))).isTrue();
		// ... but a third one for the same key collapses into the one that is waiting.
		assertThat(queue.submit(job("page", runs::incrementAndGet))).isFalse();
		assertThat(queue.submit(job("other", runs::incrementAndGet))).isTrue();

		release.countDown();
		LogCapture.waitUntil("three runs", () -> runs.get() == 3);
		assertThat(runs.get()).isEqualTo(3);
	}

	@Test
	void backoffDoublesAndIsCapped() {
		start(10, 100, 700);

		assertThat(queue.backoff(1)).isEqualTo(Duration.ofMillis(100));
		assertThat(queue.backoff(2)).isEqualTo(Duration.ofMillis(200));
		assertThat(queue.backoff(3)).isEqualTo(Duration.ofMillis(400));
		assertThat(queue.backoff(4)).isEqualTo(Duration.ofMillis(700));
		assertThat(queue.backoff(9)).isEqualTo(Duration.ofMillis(700));
	}

}
