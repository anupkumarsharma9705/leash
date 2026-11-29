package com.leash.payment.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.leash.common.MutableClock;
import com.leash.payment.ReconcilerProperties;
import com.leash.payment.domain.ApprovalRecord;
import com.leash.payment.domain.ApprovalStatus;
import com.leash.payment.domain.BudgetSnapshot;
import com.leash.payment.domain.BudgetTotals;
import com.leash.payment.domain.PaymentRecord;
import com.leash.payment.domain.PaymentState;
import com.leash.payment.domain.PendingApproval;
import com.leash.policy.PolicyOutcome;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit coverage for the reconciler's failure policy.
 *
 * <p>The integration test proves the database-facing behavior; these tests isolate the circuit
 * breaker and the persisted retry gate so they can be exercised without a PayPal or database
 * dependency.
 */
class PaymentReconcilerTest {

  private static final Instant START = Instant.parse("2026-11-11T12:00:00Z");

  @Test
  void tripsTheBreakerAfterConsecutiveFailedPassesAndSkipsUntilThePauseExpires() {
    FakePaymentStore store = new FakePaymentStore(approvedPayment());
    TransientGateway gateway = new TransientGateway();
    MutableClock clock = new MutableClock(START);
    PaymentReconciler reconciler =
        new PaymentReconciler(
            store, gateway, null, null, properties(2, Duration.ofMinutes(5)), clock);

    reconciler.scheduledReconcile();
    assertThat(gateway.attempts).isEqualTo(1);

    clock.advance(Duration.ofSeconds(31));
    reconciler.scheduledReconcile();
    assertThat(gateway.attempts).isEqualTo(2);

    // The second failed pass tripped the breaker; this tick must not call PayPal.
    clock.advance(Duration.ofSeconds(1));
    reconciler.scheduledReconcile();
    assertThat(gateway.attempts).isEqualTo(2);

    clock.advance(Duration.ofMinutes(5));
    reconciler.scheduledReconcile();
    assertThat(gateway.attempts).isEqualTo(3);
  }

  @Test
  void aNewReconcilerInstanceHonorsThePersistedBackoff() {
    FakePaymentStore store = new FakePaymentStore(approvedPayment());
    TransientGateway firstGateway = new TransientGateway();
    MutableClock clock = new MutableClock(START);
    PaymentReconciler first =
        new PaymentReconciler(
            store, firstGateway, null, null, properties(10, Duration.ofMinutes(5)), clock);

    first.reconcileOnce();
    assertThat(firstGateway.attempts).isEqualTo(1);
    assertThat(store.attemptCount).isEqualTo(1);
    assertThat(store.nextAttemptAt).isEqualTo(START.plusSeconds(30));

    // Simulate a restart: a brand-new reconciler with the same persisted store must not reset the
    // backoff or retry inside the window.
    TransientGateway secondGateway = new TransientGateway();
    clock.setInstant(START.plusSeconds(10));
    PaymentReconciler second =
        new PaymentReconciler(
            store, secondGateway, null, null, properties(10, Duration.ofMinutes(5)), clock);

    assertThat(second.reconcileOnce().approvedRetried()).isZero();
    assertThat(secondGateway.attempts).isZero();

    clock.setInstant(START.plusSeconds(31));
    second.reconcileOnce();
    assertThat(secondGateway.attempts).isEqualTo(1);
    assertThat(store.attemptCount).isEqualTo(2);
  }

  @Test
  void clearsThePersistedRetryStateAfterARepairSucceeds() {
    FakePaymentStore store = new FakePaymentStore(approvedPayment());
    MutableClock clock = new MutableClock(START);
    TransientGateway gateway = new TransientGateway();
    PaymentReconciler reconciler =
        new PaymentReconciler(
            store, gateway, null, null, properties(10, Duration.ofMinutes(5)), clock);

    reconciler.reconcileOnce();
    assertThat(store.attemptCount).isEqualTo(1);
    assertThat(store.nextAttemptAt).isNotNull();

    gateway.succeed = true;
    clock.advance(Duration.ofSeconds(31));
    ReconciliationSummary summary = reconciler.reconcileOnce();

    assertThat(summary.approvedRetried()).isEqualTo(1);
    assertThat(store.attemptCount).isZero();
    assertThat(store.nextAttemptAt).isNull();
  }

  private static ReconcilerProperties properties(int maxFailures, Duration pause) {
    return new ReconcilerProperties(
        true,
        Duration.ofSeconds(30),
        Duration.ofSeconds(1),
        Duration.ofMinutes(10),
        10,
        maxFailures,
        pause,
        Duration.ofHours(1));
  }

  private static PaymentRecord approvedPayment() {
    Instant created = START.minusSeconds(120);
    return new PaymentRecord(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "invoice-1",
        "fingerprint",
        "alice@example.com",
        1_200,
        "USD",
        "Invoice 1",
        PaymentState.APPROVED,
        PolicyOutcome.APPROVE,
        List.of(),
        null,
        null,
        new BudgetSnapshot(50_000, 1_200, 0),
        0,
        created,
        created);
  }

  /** Returns the same APPROVED row and reports a transient failure without changing its state. */
  private static final class TransientGateway extends PaymentGatewayService {

    private int attempts;
    private boolean succeed;

    private TransientGateway() {
      super(null, null);
    }

    @Override
    public PaymentResult retrySubmission(PaymentRecord record) {
      attempts++;
      if (!succeed) {
        return PaymentResult.from(record, false);
      }
      PaymentRecord submitted =
          new PaymentRecord(
              record.id(),
              record.agentId(),
              record.idempotencyKey(),
              record.requestFingerprint(),
              record.payeeEmail(),
              record.amountMinor(),
              record.currency(),
              record.memo(),
              PaymentState.SUBMITTED,
              record.decisionOutcome(),
              record.decisionReasons(),
              "fake-batch-1",
              "PENDING",
              record.budget(),
              record.version() + 1,
              record.createdAt(),
              record.updatedAt(),
              record.attemptCount(),
              record.nextAttemptAt());
      return PaymentResult.from(submitted, false);
    }
  }

  private static final class FakePaymentStore implements PaymentStore {

    private final PaymentRecord payment;
    private int attemptCount;
    private Instant nextAttemptAt;

    private FakePaymentStore(PaymentRecord payment) {
      this.payment = payment;
    }

    @Override
    public List<PaymentRecord> findStaleSubmissions(
        Instant updatedBefore, Instant retryDueBefore, int limit) {
      if (payment.state() != PaymentState.APPROVED && payment.state() != PaymentState.SUBMITTING) {
        return List.of();
      }
      if (nextAttemptAt != null) {
        if (nextAttemptAt.isAfter(retryDueBefore)) {
          return List.of();
        }
      } else if (!payment.updatedAt().isBefore(updatedBefore)) {
        return List.of();
      }
      return List.of(withRetryState(payment));
    }

    @Override
    public List<PaymentRecord> findStaleByState(
        PaymentState state, Instant updatedBefore, Instant retryDueBefore, int limit) {
      return List.of();
    }

    @Override
    public void recordRetryFailure(
        UUID paymentId, Instant now, Duration baseBackoff, Duration maxBackoff) {
      attemptCount++;
      int exponent = Math.min(Math.max(attemptCount - 1, 0), 20);
      Duration delay = baseBackoff.multipliedBy(1L << exponent);
      if (delay.compareTo(maxBackoff) > 0) {
        delay = maxBackoff;
      }
      nextAttemptAt = now.plus(delay);
    }

    @Override
    public void clearRetryState(UUID paymentId) {
      attemptCount = 0;
      nextAttemptAt = null;
    }

    private PaymentRecord withRetryState(PaymentRecord record) {
      return new PaymentRecord(
          record.id(),
          record.agentId(),
          record.idempotencyKey(),
          record.requestFingerprint(),
          record.payeeEmail(),
          record.amountMinor(),
          record.currency(),
          record.memo(),
          record.state(),
          record.decisionOutcome(),
          record.decisionReasons(),
          record.paypalBatchId(),
          record.rawStatus(),
          record.budget(),
          record.version(),
          record.createdAt(),
          record.updatedAt(),
          attemptCount,
          nextAttemptAt);
    }

    @Override
    public Map<UUID, PaymentState> statesFor(Collection<UUID> paymentIds) {
      return Map.of(payment.id(), payment.state());
    }

    @Override
    public void insert(PaymentRecord record) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<PaymentRecord> findByAgentAndIdempotencyKey(
        UUID agentId, String idempotencyKey) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<PaymentRecord> findById(UUID paymentId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<AdminPaymentRow> findPage(PaymentListFilter filter, long offset, int limit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long count(PaymentListFilter filter) {
      throw new UnsupportedOperationException();
    }

    @Override
    public BudgetTotals budgetTotals(UUID agentId, Instant startInclusive, Instant endExclusive) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Map<UUID, BudgetTotals> budgetTotalsByAgent(
        Instant startInclusive, Instant endExclusive) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void insertApproval(UUID approvalId, UUID paymentId, Instant requestedAt) {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<PendingApproval> findPendingApprovals() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<ApprovalRecord> findApproval(UUID approvalId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<ApprovalRecord> decideApproval(
        UUID approvalId,
        long expectedVersion,
        ApprovalStatus status,
        String decidedBy,
        String note,
        Instant decidedAt) {
      throw new UnsupportedOperationException();
    }

    @Override
    public PaymentRecord updateState(
        UUID paymentId, long expectedVersion, PaymentState state, Instant updatedAt) {
      throw new UnsupportedOperationException();
    }

    @Override
    public PaymentRecord updatePayPalState(
        UUID paymentId,
        long expectedVersion,
        PaymentState state,
        String paypalBatchId,
        String rawStatus,
        Instant updatedAt) {
      throw new UnsupportedOperationException();
    }
  }
}
