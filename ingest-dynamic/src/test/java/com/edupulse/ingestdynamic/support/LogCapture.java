package com.edupulse.ingestdynamic.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/** Records what a class logs, so a test can prove an event is visible in the logs. */
public final class LogCapture implements AutoCloseable {

	private final Logger logger;

	private final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();

	private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
		@Override
		protected void append(ILoggingEvent event) {
			events.add(event);
		}
	};

	public LogCapture(Class<?> source) {
		logger = (Logger) LoggerFactory.getLogger(source);
		appender.setContext(logger.getLoggerContext());
		appender.start();
		logger.addAppender(appender);
	}

	/** Formatted messages logged at the given level. */
	public List<String> messages(Level level) {
		return events.stream().filter(e -> e.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
	}

	@Override
	public void close() {
		logger.detachAppender(appender);
		appender.stop();
	}

	/** Polls until the condition holds; fails the test after the timeout. */
	public static void waitUntil(String what, BooleanSupplier condition) {
		long deadline = System.nanoTime() + 10_000_000_000L;
		while (System.nanoTime() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			try {
				Thread.sleep(10);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new AssertionError("Interrupted while waiting for " + what);
			}
		}
		throw new AssertionError("Timed out waiting for " + what);
	}

}
