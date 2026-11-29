package com.leash.webhook.app;

import com.leash.webhook.WebhookReplayProperties;
import com.leash.webhook.domain.WebhookEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Re-applies webhook events that were stored but never marked processed.
 *
 * <p>PayPal redelivery is not guaranteed: a crash after the event insert and before the mark can
 * strand a verified event. This job closes that gap locally. It only looks at events older than
 * {@link WebhookReplayProperties#minAge()} so it cannot race the synchronous receive path.
 *
 * <p>Each event is isolated. One event that still cannot be applied (for example, a payout webhook
 * that arrives before TX-B commits) does not block the rest of the batch; it stays unprocessed and
 * is retried on a later pass.
 */
@Service
public class WebhookReplayJob {

  private static final Logger log = LoggerFactory.getLogger(WebhookReplayJob.class);

  private final WebhookEventStore store;
  private final Optional<PaymentEventApplier> applier;
  private final WebhookReplayProperties properties;
  private final Clock clock;

  public WebhookReplayJob(
      WebhookEventStore store,
      Optional<PaymentEventApplier> applier,
      WebhookReplayProperties properties,
      Clock clock) {
    this.store = store;
    this.applier = applier;
    this.properties = properties;
    this.clock = clock;
  }

  /** Scheduled entry point. Disabled in tests and in environments that opt out. */
  @Scheduled(fixedDelayString = "${leash.webhook-replay.interval:60s}")
  public void scheduledReplay() {
    if (!properties.enabled()) {
      return;
    }
    try {
      replayOnce();
    } catch (RuntimeException exception) {
      log.error("Webhook replay pass failed", exception);
    }
  }

  /** Runs one pass. Visible so integration tests can drive it with a mutable clock. */
  public WebhookReplaySummary replayOnce() {
    if (applier.isEmpty()) {
      return new WebhookReplaySummary(0, 0);
    }

    Instant receivedBefore = clock.instant().minus(properties.minAge());
    List<WebhookEvent> events = store.findUnprocessed(receivedBefore, properties.batchSize());
    int replayed = 0;
    int failures = 0;

    for (WebhookEvent event : events) {
      try {
        applier.get().apply(event);
        store.markProcessed(event.eventId(), clock.instant());
        replayed++;
      } catch (RuntimeException exception) {
        failures++;
        log.warn(
            "Webhook replay could not apply an event; it stays unprocessed:"
                + " eventId={} eventType={}",
            event.eventId(),
            event.eventType(),
            exception);
      }
    }

    if (replayed > 0 || failures > 0) {
      log.info("Webhook replay pass: replayed={} failures={}", replayed, failures);
    }
    return new WebhookReplaySummary(replayed, failures);
  }
}
