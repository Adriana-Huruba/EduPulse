package com.edupulse.ingestdynamic.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;

/**
 * Settings for the automatic triggers (file watcher, vendor webhook) and the retry queue,
 * bound from {@code app.automation.*}.
 *
 * @param watchDir directory scanned for added, changed and deleted files; blank disables the watcher
 * @param watchInterval time between two scans. A change is only reported once it is unchanged
 *        between two scans, so it is picked up within two intervals
 * @param webhookSecret shared secret for the HMAC signature of vendor webhooks; blank rejects every webhook
 * @param eventTtl how long a webhook event id is remembered for deduplication
 * @param jobMaxAttempts how many times a failing job runs in total before it is given up
 * @param jobInitialBackoff wait before the first retry; doubles on every further retry
 * @param jobMaxBackoff upper bound for the wait between two retries
 */
@Validated
@ConfigurationProperties("app.automation")
public record AutomationProperties(
		@DefaultValue("") String watchDir,
		@DefaultValue("5s") Duration watchInterval,
		@DefaultValue("") String webhookSecret,
		@DefaultValue("24h") Duration eventTtl,
		@DefaultValue("4") @Min(1) int jobMaxAttempts,
		@DefaultValue("2s") Duration jobInitialBackoff,
		@DefaultValue("5m") Duration jobMaxBackoff) {

	public AutomationProperties {
		if (watchInterval.isNegative() || watchInterval.isZero()) {
			throw new IllegalArgumentException("app.automation.watch-interval must be positive");
		}
		if (jobInitialBackoff.isNegative() || jobMaxBackoff.compareTo(jobInitialBackoff) < 0) {
			throw new IllegalArgumentException(
					"app.automation.job-max-backoff must not be smaller than job-initial-backoff");
		}
	}

	public boolean watcherEnabled() {
		return !watchDir.isBlank();
	}

	/** Keeps the secret out of logs. */
	@Override
	public String toString() {
		return "AutomationProperties[watchDir=" + watchDir + ", watchInterval=" + watchInterval
				+ ", webhookSecret=" + (webhookSecret.isBlank() ? "<unset>" : "<set>") + ", eventTtl=" + eventTtl
				+ ", jobMaxAttempts=" + jobMaxAttempts + ", jobInitialBackoff=" + jobInitialBackoff
				+ ", jobMaxBackoff=" + jobMaxBackoff + "]";
	}

}
