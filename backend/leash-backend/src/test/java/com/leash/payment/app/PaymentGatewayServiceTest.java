package com.leash.payment.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.leash.agent.domain.AuthenticatedAgent;
import com.leash.payment.domain.BudgetSnapshot;
import com.leash.payment.domain.PaymentCommand;
import com.leash.payment.domain.PaymentRecord;
import com.leash.payment.domain.PaymentState;
import com.leash.paypal.PayPalPayoutException;
import com.leash.paypal.PayPalPayoutStatus;
import com.leash.paypal.PayPalPayoutsClient;
import com.leash.paypal.PayoutRequest;
import com.leash.paypal.PayoutSubmission;
import com.leash.policy.PolicyOutcome;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

/** Unit coverage for the gateway's claim, replay, and lost-race recovery behavior. */
class PaymentGatewayServiceTest {

  private static final UUID PAYMENT_ID = UUID.randomUUID();
  private static final UUID AGENT_ID = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-11-11T12:00:00Z");
  private static final PaymentCommand COMMAND =
      new PaymentCommand("alice@example.com", 1_200, "USD", "Invoice 1");
  private static final AuthenticatedAgent AGENT = new AuthenticatedAgent(AGENT_ID, "Agent");

  @Test
  void returnsTheStoredStateWhenTxBLosesAnOptimisticLockRace() {
    PaymentRecord approved = payment(PaymentState.APPROVED, 0, null);
    PaymentRecord submitting = payment(PaymentState.SUBMITTING, 1, null);
    PaymentRecord submitted = payment(PaymentState.SUBMITTED, 2, "batch-1");
    LosingTransactions transactions = new LosingTransactions(submitting, submitted);
    PaymentGatewayService gateway = new PaymentGatewayService(transactions, new StubPayouts());

    PaymentResult result = gateway.submitApproved(approved);

    assertThat(transactions.markSubmittedAttempted).isTrue();
    assertThat(result.paymentId()).isEqualTo(PAYMENT_ID);
    assertThat(result.state()).isEqualTo(PaymentState.SUBMITTED);
  }

  @Test
  void replayDuringSubmissionReturnsSubmittingWithoutCallingPayPal() {
    PaymentRecord submitting = payment(PaymentState.SUBMITTING, 1, null);
    StubTransactions transactions =
        new StubTransactions(new PreparedPayment(submitting, true), submitting, submitting);
    PaymentGatewayService gateway = new PaymentGatewayService(transactions, new FailingPayouts());

    PaymentResult result = gateway.createPayment(AGENT, COMMAND, "invoice-1");

    assertThat(result.state()).isEqualTo(PaymentState.SUBMITTING);
    assertThat(result.replayed()).isTrue();
  }

  @Test
  void aLostClaimReturnsTheCurrentStateWithoutSubmitting() {
    PaymentRecord approved = payment(PaymentState.APPROVED, 0, null);
    PaymentRecord submitting = payment(PaymentState.SUBMITTING, 1, null);
    StubTransactions transactions =
        new StubTransactions(new PreparedPayment(approved, false), submitting, submitting);
    transactions.claimWon = false;
    PaymentGatewayService gateway = new PaymentGatewayService(transactions, new FailingPayouts());

    PaymentResult result = gateway.submitApproved(approved);

    assertThat(result.state()).isEqualTo(PaymentState.SUBMITTING);
  }

  @Test
  void aTransientFailureReleasesTheClaimBackToApproved() {
    PaymentRecord approved = payment(PaymentState.APPROVED, 0, null);
    PaymentRecord submitting = payment(PaymentState.SUBMITTING, 1, null);
    StubTransactions transactions =
        new StubTransactions(new PreparedPayment(approved, false), submitting, submitting);
    PaymentGatewayService gateway =
        new PaymentGatewayService(
            transactions,
            new StubPayouts() {
              @Override
              public PayoutSubmission submit(PayoutRequest request) {
                throw new PayPalPayoutException("PayPal is unavailable", 503, "debug-1");
              }
            });

    PaymentResult result = gateway.submitApproved(approved);

    assertThat(result.state()).isEqualTo(PaymentState.APPROVED);
    assertThat(transactions.releaseAttempted).isTrue();
  }

  private static PaymentRecord payment(PaymentState state, long version, String batchId) {
    return new PaymentRecord(
        PAYMENT_ID,
        AGENT_ID,
        "invoice-1",
        "fingerprint",
        "alice@example.com",
        1_200,
        "USD",
        "Invoice 1",
        state,
        PolicyOutcome.APPROVE,
        List.of(),
        batchId,
        batchId == null ? null : "PENDING",
        new BudgetSnapshot(50_000, 1_200, 0),
        version,
        NOW,
        NOW);
  }

  /** Stubs the transaction boundary so the gateway's control flow is isolated. */
  private static class StubTransactions extends PaymentTransactionService {

    private final PreparedPayment prepared;
    private final PaymentRecord claimed;
    private final PaymentRecord current;
    private boolean claimWon = true;
    private boolean releaseAttempted;

    private StubTransactions(
        PreparedPayment prepared, PaymentRecord claimed, PaymentRecord current) {
      super(null, null, null, null, null, null);
      this.prepared = prepared;
      this.claimed = claimed;
      this.current = current;
    }

    @Override
    public PreparedPayment prepare(
        UUID authenticatedAgentId, PaymentCommand command, String idempotencyKey) {
      return prepared;
    }

    @Override
    public Optional<PaymentRecord> claimSubmission(UUID paymentId) {
      return claimWon ? Optional.of(claimed) : Optional.empty();
    }

    @Override
    public PaymentRecord releaseSubmission(UUID paymentId) {
      releaseAttempted = true;
      return payment(PaymentState.APPROVED, claimed.version() + 1, null);
    }

    @Override
    public PaymentRecord markSubmitted(UUID paymentId, PayoutSubmission submission) {
      return payment(PaymentState.SUBMITTED, claimed.version() + 1, submission.payoutBatchId());
    }

    @Override
    public PaymentRecord findPayment(UUID paymentId) {
      return current;
    }
  }

  /** Simulates a concurrent webhook winning TX-B after PayPal accepted the payout. */
  private static final class LosingTransactions extends StubTransactions {

    private boolean markSubmittedAttempted;

    private LosingTransactions(PaymentRecord submitting, PaymentRecord submitted) {
      super(new PreparedPayment(submitting, false), submitting, submitted);
    }

    @Override
    public PaymentRecord markSubmitted(UUID paymentId, PayoutSubmission submission) {
      markSubmittedAttempted = true;
      throw new OptimisticLockingFailureException("concurrent update");
    }
  }

  private static class StubPayouts implements PayPalPayoutsClient {

    @Override
    public PayoutSubmission submit(PayoutRequest request) {
      return new PayoutSubmission("batch-1", "PENDING");
    }

    @Override
    public PayPalPayoutStatus lookup(String payoutBatchId) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class FailingPayouts extends StubPayouts {

    @Override
    public PayoutSubmission submit(PayoutRequest request) {
      throw new AssertionError("PayPal must not be called");
    }
  }
}
