package com.edupulse.ingestdynamic.automation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.edupulse.ingestdynamic.config.AutomationProperties;

/** Remembers webhook event ids for a while, so a vendor that delivers an event twice triggers it once. */
@Component
public class EventDeduplicator {

	static final int MAX_REMEMBERED = 10_000;

	private final Clock clock;

	private final Duration ttl;

	/** Event id to the time it was first seen, oldest first. */
	private final Map<String, Instant> seen = new LinkedHashMap<>();

	@Autowired
	public EventDeduplicator(AutomationProperties properties) {
		this(Clock.systemUTC(), properties.eventTtl());
	}

	EventDeduplicator(Clock clock, Duration ttl) {
		this.clock = clock;
		this.ttl = ttl;
	}

	/** @return true the first time an id is seen within the ttl, false for every repeat */
	public synchronized boolean firstTime(String eventId) {
		Instant now = clock.instant();
		for (Iterator<Instant> it = seen.values().iterator(); it.hasNext();) {
			if (it.next().plus(ttl).isAfter(now) && seen.size() <= MAX_REMEMBERED) {
				break;
			}
			it.remove();
		}
		return seen.putIfAbsent(eventId, now) == null;
	}

}
