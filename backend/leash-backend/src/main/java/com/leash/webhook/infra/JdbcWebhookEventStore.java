package com.leash.webhook.infra;

import com.leash.webhook.app.WebhookEventStore;
import com.leash.webhook.domain.WebhookEvent;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** PostgreSQL-backed webhook event store; the primary key is the dedupe boundary. */
@Repository
public class JdbcWebhookEventStore implements WebhookEventStore {

  private static final String INSERT =
      """
      INSERT INTO webhook_events (event_id, event_type, raw_body, received_at)
      VALUES (?, ?, CAST(? AS JSONB), ?)
      ON CONFLICT (event_id) DO NOTHING
      """;

  private final JdbcTemplate jdbcTemplate;

  public JdbcWebhookEventStore(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  @Override
  public boolean insertIfAbsent(WebhookEvent event) {
    int updated =
        jdbcTemplate.update(
            INSERT,
            event.eventId(),
            event.eventType(),
            event.rawBody(),
            Timestamp.from(event.receivedAt()));
    return updated == 1;
  }

  @Override
  public List<WebhookEvent> findUnprocessed(Instant receivedBefore, int limit) {
    return jdbcTemplate.query(
        """
        SELECT event_id, event_type, raw_body::text AS raw_body, received_at
        FROM webhook_events
        WHERE processed_at IS NULL AND received_at < ?
        ORDER BY received_at
        LIMIT ?
        """,
        (resultSet, rowNumber) ->
            new WebhookEvent(
                resultSet.getString("event_id"),
                resultSet.getString("event_type"),
                resultSet.getString("raw_body"),
                resultSet.getObject("received_at", OffsetDateTime.class).toInstant()),
        Timestamp.from(receivedBefore),
        limit);
  }

  @Override
  public boolean isProcessed(String eventId) {
    Boolean processed =
        jdbcTemplate.queryForObject(
            "SELECT processed_at IS NOT NULL FROM webhook_events WHERE event_id = ?",
            Boolean.class,
            eventId);
    return Boolean.TRUE.equals(processed);
  }

  @Override
  public void markProcessed(String eventId, Instant processedAt) {
    jdbcTemplate.update(
        "UPDATE webhook_events SET processed_at = ? WHERE event_id = ? AND processed_at IS NULL",
        Timestamp.from(processedAt),
        eventId);
  }
}
