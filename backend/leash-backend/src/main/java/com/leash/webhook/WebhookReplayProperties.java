package com.leash.webhook;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Local retry policy for unprocessed PayPal webhook events.
 *
 * <p>PayPal redelivers a webhook only when the receiver answers non-2xx. The receiver persists the
 * raw event before applying it, so a process crash or a database hiccup can leave an event stored
 * but unprocessed with no further redelivery. This job re-applies those events from the local
 * store.
 *
 * <p>{@code min-age} keeps the job from racing a delivery that is still being applied in the
 * request thread.
 */
@Validated
@ConfigurationProperties(prefix = "leash.webhook-replay")
public record WebhookReplayProperties(
    @DefaultValue("true") boolean enabled,
    @NotNull @DefaultValue("60s") Duration interval,
    @NotNull @DefaultValue("30s") Duration minAge,
    @DefaultValue("100") @Min(1) int batchSize) {}
