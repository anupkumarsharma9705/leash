package com.leash.payment.app;

import com.leash.payment.ReconcilerProperties;
import com.leash.payment.domain.PaymentRecord;
import com.leash.payment.domain.PaymentState;
import com.leash.paypal.PayPalPayoutStatus;
import com.leash.paypal.PayPalPayoutsClient;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Repairs payments left behind by a crash or a slow PayPal.
 *
 * <p>Every pass has two independent jobs:
 *
 * <ol>
 *   <li>Resubmit {@code APPROVED} and stale {@code SUBMITTING} rows. PayPal receives the same
 *       payment id as its idempotency key, so a retry cannot create a second payout.
 *   <li>Poll PayPal for {@code SUBMITTED} rows older than the poll threshold. Only a {@code
 *       SUBMITTED} row can move, so a late or contradictory status can never regress a terminal
 *       payment.
 * </ol>
 *
 * <p>Network calls happen outside transactions, mirroring the gateway's committed-before-PayPal
 * rule. Each row is isolated: one PayPal failure does not abort the rest of the pass.
 *
 * <p>The gateway does not throw for expected PayPal failures: it returns the payment in {@code
 * APPROVED} when a submission was transiently unavailable. A pass therefore counts a retry as
 * successful only when the returned payment actually left {@code APPROVED}/{@code SUBMITTING}. A
 * payment that stays {@code APPROVED} is a failed attempt and is retried with per-payment
 * exponential backoff.
 *
 * <p>Retry state is persisted on {@code payment_requests}: {@code attempt_count} and {@code
 * next_attempt_at}. A restart or a second instance therefore keeps the same backoff, and the SQL
 * increment prevents two instances from losing an attempt.
 *
 * <p>Circuit breaker: after {@link ReconcilerProperties#maxConsecutiveFailures()} consecutive
 * failed passes, the reconciler pauses for {@link ReconcilerProperties#circuitBreakerPause()}. A
 * pass with no work (for example, every row is inside its backoff window) does not reset the
 * counter, so a healthy-looking idle pass cannot mask a run of failures.
 */
@Service
public class PaymentReconciler {

  private static final Logger log = LoggerFactory.getLogger(PaymentReconciler.class);

  private final PaymentStore paymentStore;
  private final PaymentGatewayService gateway;
  private final PaymentTransactionService transactions;
  private final PayPalPayoutsClient payoutsClient;
  private final ReconcilerProperties properties;
  private final Clock clock;

  // Circuit breaker state. The per-payment retry state lives in the database.
  private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
  private volatile Instant circuitBreakerUntil = Instant.EPOCH;

  public PaymentReconciler(
      PaymentStore paymentStore,
      PaymentGatewayService gateway,
      PaymentTransactionService transactions,
      PayPalPayoutsClient payoutsClient,
      ReconcilerProperties properties,
      Clock clock) {
    this.paymentStore = paymentStore;
    this.gateway = gateway;
    this.transactions = transactions;
    this.payoutsClient = payoutsClient;
    this.properties = properties;
    this.clock = clock;
  }

  /** Scheduled entry point. Disabled in tests and in environments without PayPal credentials. */
  @Scheduled(fixedDelayString = "${leash.reconciler.interval:30s}")
  public void scheduledReconcile() {
    if (!properties.enabled()) {
      return;
    }
    if (clock.instant().isBefore(circuitBreakerUntil)) {
      log.debug("Circuit breaker active, skipping reconciliation until {}", circuitBreakerUntil);
      return;
    }
    try {
      ReconciliationSummary summary = reconcileOnce();
      boolean anySuccess = summary.approvedRetried() > 0 || summary.statusPolled() > 0;
      if (summary.failures() > 0 && !anySuccess) {
        registerFailure();
      } else if (anySuccess) {
        consecutiveFailures.set(0);
      }
      // No work at all: leave the breaker counter untouched. Backoff-skips must not look like a
      // clean pass.
    } catch (RuntimeException exception) {
      log.error("Payment reconciliation pass failed", exception);
      registerFailure();
    }
  }

  private void registerFailure() {
    int failures = consecutiveFailures.incrementAndGet();
    if (failures >= properties.maxConsecutiveFailures()) {
      circuitBreakerUntil = clock.instant().plus(properties.circuitBreakerPause());
      log.warn(
          "Circuit breaker tripped after {} consecutive failed passes. Pausing for {}",
          failures,
          properties.circuitBreakerPause());
    }
  }

  /** Runs one pass. Visible so integration tests can advance a mutable clock and invoke it. */
  public ReconciliationSummary reconcileOnce() {
    Instant now = clock.instant();
    int retried = 0;
    int polled = 0;
    int transitions = 0;
    int failures = 0;

    List<PaymentRecord> submissions =
        paymentStore.findStaleSubmissions(
            now.minus(properties.approvedRetryAfter()), now, properties.batchSize());
    for (PaymentRecord record : submissions) {
      try {
        PaymentResult result = gateway.retrySubmission(record);
        if (result.state() == PaymentState.APPROVED) {
          // The gateway released a transient failure back to APPROVED. The payment is still not
          // repaired, so this attempt is a failure, not a retry.
          failures++;
          recordFailure(record.id(), now);
          log.warn("Reconciler retry did not leave APPROVED; deferring: paymentId={}", record.id());
        } else if (result.state() == PaymentState.SUBMITTING) {
          // Another instance or a replay won the claim after this pass read the row. It owns the
          // submission; this pass neither succeeded nor failed.
          log.debug("Reconciler lost the submission claim: paymentId={}", record.id());
        } else {
          retried++;
          paymentStore.clearRetryState(record.id());
        }
      } catch (RuntimeException exception) {
        failures++;
        recordFailure(record.id(), now);
        log.warn(
            "Reconciler could not retry a payment; it stays recoverable: paymentId={}",
            record.id(),
            exception);
      }
    }

    List<PaymentRecord> submitted =
        paymentStore.findStaleByState(
            PaymentState.SUBMITTED,
            now.minus(properties.submittedPollAfter()),
            now,
            properties.batchSize());
    for (PaymentRecord record : submitted) {
      if (record.paypalBatchId() == null || record.paypalBatchId().isBlank()) {
        failures++;
        recordFailure(record.id(), now);
        log.warn(
            "Reconciler found a SUBMITTED payment without a PayPal batch id: paymentId={}",
            record.id());
        continue;
      }
      try {
        PayPalPayoutStatus status = payoutsClient.lookup(record.paypalBatchId());
        PaymentRecord updated = transactions.applyReconciledStatus(record.id(), status);
        polled++;
        if (updated.state() == PaymentState.SUCCEEDED || updated.state() == PaymentState.FAILED) {
          transitions++;
        }
        paymentStore.clearRetryState(record.id());
      } catch (OptimisticLockingFailureException exception) {
        PaymentRecord latest = paymentStore.findById(record.id()).orElse(null);
        if (latest != null && latest.state() != PaymentState.SUBMITTED) {
          // A webhook or another poll won the race and already moved the payment. This pass did
          // not fail; the authoritative state is terminal.
          paymentStore.clearRetryState(record.id());
          log.info(
              "Reconciler poll lost a concurrent update; payment is now {}: paymentId={}",
              latest.state(),
              record.id());
        } else {
          failures++;
          recordFailure(record.id(), now);
          log.info(
              "Reconciler lost a concurrent update and will retry later: paymentId={}",
              record.id());
        }
      } catch (RuntimeException exception) {
        failures++;
        recordFailure(record.id(), now);
        log.warn(
            "Reconciler could not poll PayPal: paymentId={} payoutBatchId={}",
            record.id(),
            record.paypalBatchId(),
            exception);
      }
    }

    ReconciliationSummary summary =
        new ReconciliationSummary(retried, polled, transitions, failures);
    if (retried > 0 || polled > 0 || failures > 0) {
      log.info(
          "Reconciler pass: approvedRetried={} statusPolled={} terminalTransitions={} failures={}",
          retried,
          polled,
          transitions,
          failures);
    }
    return summary;
  }

  private void recordFailure(UUID paymentId, Instant now) {
    paymentStore.recordRetryFailure(
        paymentId, now, properties.interval(), properties.maxRetryBackoff());
  }
}
