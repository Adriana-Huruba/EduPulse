package com.edupulse.ingestdynamic.automation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class EventDeduplicatorTest {

	/** A clock the test can move. */
	private static final class MovableClock extends Clock {

		private Instant now = Instant.parse("2026-12-05T10:00:00Z");

		void advance(Duration by) {
			now = now.plus(by);
		}

		@Override
		public java.time.ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(java.time.ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}

	}

	@Test
	void anEventIdIsOnlyNewTheFirstTime() {
		EventDeduplicator deduplicator = new EventDeduplicator(new MovableClock(), Duration.ofHours(1));

		assertThat(deduplicator.firstTime("evt-1")).isTrue();
		assertThat(deduplicator.firstTime("evt-1")).isFalse();
		assertThat(deduplicator.firstTime("evt-2")).isTrue();
		assertThat(deduplicator.firstTime("evt-1")).isFalse();
	}

	@Test
	void anIdIsForgottenAfterTheTtl() {
		MovableClock clock = new MovableClock();
		EventDeduplicator deduplicator = new EventDeduplicator(clock, Duration.ofMinutes(10));
		deduplicator.firstTime("evt-1");

		clock.advance(Duration.ofMinutes(9));
		assertThat(deduplicator.firstTime("evt-1")).isFalse();

		clock.advance(Duration.ofMinutes(2));
		assertThat(deduplicator.firstTime("evt-1")).isTrue();
	}

	@Test
	void memoryIsBounded() {
		EventDeduplicator deduplicator = new EventDeduplicator(new MovableClock(), Duration.ofDays(1));
		for (int i = 0; i < EventDeduplicator.MAX_REMEMBERED + 50; i++) {
			deduplicator.firstTime("evt-" + i);
		}

		// The oldest ids were evicted to stay within the limit; the newest are still remembered.
		assertThat(deduplicator.firstTime("evt-0")).isTrue();
		assertThat(deduplicator.firstTime("evt-" + (EventDeduplicator.MAX_REMEMBERED + 49))).isFalse();
	}

}
