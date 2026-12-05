package com.edupulse.ingestdynamic.automation;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.edupulse.ingestdynamic.config.AutomationProperties;

import jakarta.annotation.PreDestroy;

/**
 * Runs ingestion jobs one at a time on a background thread. A job that throws is retried with
 * exponential backoff, and every failure, retry and final give-up is logged.
 *
 * <p>A job whose key is already waiting (queued, or waiting for its next retry) is not added a
 * second time, so duplicate triggers for the same source collapse into one run. A job that is
 * running does not block its key: a trigger that arrives during the run queues a new job, because
 * the running one may already have read the old content.
 *
 * <p>The queue lives in memory. Jobs still waiting are lost when the service stops.
 */
@Component
public class RetryingJobQueue implements AutoCloseable {

	/** One unit of work. {@link #key()} identifies the source, for example {@code ingest:<url>}. */
	public interface Job {

		String key();

		String description();

		/** Does the work; throws if it failed and should be retried. */
		void run() throws Exception;

	}

	private static final Logger log = LoggerFactory.getLogger(RetryingJobQueue.class);

	private final int maxAttempts;

	private final Duration initialBackoff;

	private final Duration maxBackoff;

	private final Set<String> waiting = ConcurrentHashMap.newKeySet();

	private final ScheduledThreadPoolExecutor executor;

	@Autowired
	public RetryingJobQueue(AutomationProperties properties) {
		this(properties.jobMaxAttempts(), properties.jobInitialBackoff(), properties.jobMaxBackoff());
	}

	public RetryingJobQueue(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {
		this.maxAttempts = maxAttempts;
		this.initialBackoff = initialBackoff;
		this.maxBackoff = maxBackoff;
		this.executor = new ScheduledThreadPoolExecutor(1, runnable -> {
			Thread thread = new Thread(runnable, "ingest-jobs");
			thread.setDaemon(true);
			return thread;
		});
		this.executor.setRemoveOnCancelPolicy(true);
	}

	/** @return false if a job with the same key is already waiting, so nothing was added */
	public boolean submit(Job job) {
		if (!waiting.add(job.key())) {
			log.info("Job {} is already waiting, not queued a second time", job.description());
			return false;
		}
		log.info("Job queued: {}", job.description());
		executor.execute(() -> attempt(job, 1));
		return true;
	}

	/** Number of jobs queued or waiting for a retry. */
	public int waitingJobs() {
		return waiting.size();
	}

	private void attempt(Job job, int attempt) {
		waiting.remove(job.key());
		try {
			job.run();
			log.info("Job succeeded: {} (attempt {})", job.description(), attempt);
		}
		catch (Exception ex) {
			if (attempt >= maxAttempts) {
				log.error("Job failed permanently: {} after {} attempts: {}", job.description(), attempt,
						ex.getMessage(), ex);
				return;
			}
			if (!waiting.add(job.key())) {
				log.info("Job {} failed (attempt {}/{}) but a newer trigger for it is already waiting: {}",
						job.description(), attempt, maxAttempts, ex.getMessage());
				return;
			}
			Duration delay = backoff(attempt);
			log.warn("Job failed: {} (attempt {}/{}): {}. Retrying in {} ms", job.description(), attempt, maxAttempts,
					ex.getMessage(), delay.toMillis());
			executor.schedule(() -> attempt(job, attempt + 1), delay.toMillis(), TimeUnit.MILLISECONDS);
		}
	}

	/** Wait after the given failed attempt: the initial backoff doubled once per earlier failure, capped. */
	Duration backoff(int failedAttempt) {
		long millis = initialBackoff.toMillis();
		for (int i = 1; i < failedAttempt && millis < maxBackoff.toMillis(); i++) {
			millis *= 2;
		}
		return Duration.ofMillis(Math.min(millis, maxBackoff.toMillis()));
	}

	@PreDestroy
	@Override
	public void close() {
		executor.shutdownNow();
	}

}
