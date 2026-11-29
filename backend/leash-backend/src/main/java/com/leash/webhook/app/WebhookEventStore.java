package com.leash.webhook.app;

import com.leash.webhook.domain.WebhookEvent;
import java.time.Instant;
import java.util.List;

/** Persistence boundary for verified webhook events. */
public interface WebhookEventStore {

  /** Returns {@code true} when the event was inserted, {@code false} for a duplicate id. */
  boolean insertIfAbsent(WebhookEvent event);

  /**
   * Returns unprocessed events received before the given instant, oldest first. The age gate keeps
   * the replay job away from a delivery that is still being applied in the request thread.
   */
  List<WebhookEvent> findUnprocessed(Instant receivedBefore, int limit);

  boolean isProcessed(String eventId);

  void markProcessed(String eventId, Instant processedAt);
}
