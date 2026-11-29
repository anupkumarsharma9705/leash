package com.leash.payment.app;

import com.leash.agent.domain.AuthenticatedAgent;
import com.leash.common.money.Money;
import com.leash.common.money.SupportedCurrency;
import com.leash.payment.domain.PaymentCommand;
import com.leash.payment.domain.PaymentRecord;
import com.leash.payment.domain.PaymentState;
import com.leash.paypal.PayPalOAuthException;
import com.leash.paypal.PayPalPayoutException;
import com.leash.paypal.PayPalPayoutsClient;
import com.leash.paypal.PayoutRequest;
import com.leash.paypal.PayoutSubmission;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;

/**
 * Orchestrates the committed-before-PayPal rule.
 *
 * <p>TX-A commits the decision. A short claim transaction then moves the row to {@code SUBMITTING};
 * only after that is PayPal called, outside every transaction. TX-B records the identifiers. A
 * transient PayPal failure releases the claim back to {@code APPROVED} so the reconciler can retry
 * with the same {@code PayPal-Request-Id}; a definitive rejection marks it {@code FAILED}.
 *
 * <p>The claim is what keeps idempotent replay honest: a replay that arrives while the first
 * request is inside PayPal returns {@code SUBMITTING}, never a stale {@code APPROVED}.
 */
@Service
public class PaymentGatewayService {

  private static final Logger log = LoggerFactory.getLogger(PaymentGatewayService.class);

  private final PaymentTransactionService transactions;
  private final PayPalPayoutsClient payoutsClient;

  public PaymentGatewayService(
      PaymentTransactionService transactions, PayPalPayoutsClient payoutsClient) {
    this.transactions = transactions;
    this.payoutsClient = payoutsClient;
  }

  /**
   * Creates (or replays) one payment decision and submits an approved payment to PayPal.
   *
   * <p>An idempotent replay never submits to PayPal, even when the stored payment is still {@code
   * APPROVED} or {@code SUBMITTING}. The original request or the reconciler owns that state.
   * Submitting from a replay would race the owner and could create two payouts.
   */
  public PaymentResult createPayment(
      AuthenticatedAgent agent, PaymentCommand command, String idempotencyKey) {
    Objects.requireNonNull(agent, "agent is required");
    PreparedPayment prepared = transactions.prepare(agent.agentId(), command, idempotencyKey);
    if (prepared.replayed() || prepared.record().state() != PaymentState.APPROVED) {
      return PaymentResult.from(prepared.record(), prepared.replayed());
    }
    return submit(prepared.record(), false);
  }

  /**
   * Retries a payment left {@code APPROVED} by a transient failure or {@code SUBMITTING} by a crash
   * between the claim and TX-B.
   *
   * <p>The same payment id is reused as the PayPal idempotency key, so the retry cannot create a
   * second payout. A stale {@code SUBMITTING} row is submitted directly: the reconciler only picks
   * rows older than the retry threshold, so the original request is no longer in flight.
   */
  public PaymentResult retrySubmission(PaymentRecord record) {
    Objects.requireNonNull(record, "record is required");
    if (record.state() != PaymentState.APPROVED && record.state() != PaymentState.SUBMITTING) {
      return PaymentResult.from(record, false);
    }
    return submit(record, true);
  }

  /**
   * Submits a payment that an admin just approved.
   *
   * <p>The approval transaction has already committed, so this call runs outside every transaction
   * and then records the PayPal identifiers in TX-B. A transient failure releases the claim back to
   * {@code APPROVED} for the reconciler; a definitive rejection marks it {@code FAILED}.
   */
  public PaymentResult submitApproved(PaymentRecord record) {
    Objects.requireNonNull(record, "record is required");
    if (record.state() != PaymentState.APPROVED) {
      return PaymentResult.from(record, false);
    }
    return submit(record, false);
  }

  private PaymentResult submit(PaymentRecord record, boolean reconciled) {
    PaymentRecord claimed;
    if (record.state() == PaymentState.SUBMITTING) {
      // Stale-claim recovery: the reconciler already waited out the claim timeout.
      claimed = record;
    } else {
      Optional<PaymentRecord> won = transactions.claimSubmission(record.id());
      if (won.isEmpty()) {
        // A replay, another instance, or the reconciler owns the claim. Do not submit twice.
        return PaymentResult.from(transactions.findPayment(record.id()), false);
      }
      claimed = won.get();
    }

    PayoutRequest request =
        new PayoutRequest(
            claimed.id().toString(),
            claimed.payeeEmail(),
            new Money(claimed.amountMinor(), SupportedCurrency.valueOf(claimed.currency())),
            claimed.memo());
    try {
      PayoutSubmission submission = payoutsClient.submit(request);
      PaymentRecord updated = recordSubmitted(claimed, submission, reconciled);
      return PaymentResult.from(updated, false);
    } catch (PayPalOAuthException exception) {
      // A missing or unusable OAuth configuration is transient: the decision already committed as
      // APPROVED, so release the claim and let the reconciler retry once credentials exist.
      log.warn(
          "PayPal OAuth unavailable; payment returns to APPROVED for the reconciler: paymentId={}",
          claimed.id());
      return PaymentResult.from(release(claimed, reconciled), false);
    } catch (PayPalPayoutException exception) {
      if (isPermanent(exception)) {
        log.error(
            "PayPal rejected the payout; payment marked FAILED: paymentId={} httpStatus={} debugId={}",
            claimed.id(),
            exception.httpStatus(),
            exception.debugId());
        PaymentRecord updated = recordSubmissionFailed(claimed, exception, reconciled);
        return PaymentResult.from(updated, false);
      }
      log.warn(
          "PayPal submission unavailable; payment returns to APPROVED for the reconciler:"
              + " paymentId={} httpStatus={} debugId={}",
          claimed.id(),
          exception.httpStatus(),
          exception.debugId());
      return PaymentResult.from(release(claimed, reconciled), false);
    }
  }

  private PaymentRecord release(PaymentRecord record, boolean reconciled) {
    try {
      return transactions.releaseSubmission(record.id());
    } catch (OptimisticLockingFailureException exception) {
      return currentAfterLostRace(record.id(), reconciled ? "reconciler release" : "release");
    }
  }

  private PaymentRecord recordSubmitted(
      PaymentRecord record, PayoutSubmission submission, boolean reconciled) {
    try {
      return reconciled
          ? transactions.markSubmittedByReconciler(record.id(), submission)
          : transactions.markSubmitted(record.id(), submission);
    } catch (OptimisticLockingFailureException exception) {
      return currentAfterLostRace(record.id(), "submission");
    }
  }

  private PaymentRecord recordSubmissionFailed(
      PaymentRecord record, PayPalPayoutException exception, boolean reconciled) {
    try {
      return reconciled
          ? transactions.markSubmissionFailedByReconciler(
              record.id(), exception.httpStatus(), exception.debugId())
          : transactions.markSubmissionFailed(
              record.id(), exception.httpStatus(), exception.debugId());
    } catch (OptimisticLockingFailureException race) {
      return currentAfterLostRace(record.id(), "submission failure");
    }
  }

  /**
   * A concurrent update won TX-B. The PayPal call already happened, so rethrow would turn a
   * successful payout into a 500. Return the stored state instead; if it is still {@code APPROVED},
   * the reconciler will retry with the same idempotency key.
   */
  private PaymentRecord currentAfterLostRace(UUID paymentId, String outcome) {
    log.warn(
        "Lost a concurrent update while recording {}; returning the stored state: paymentId={}",
        outcome,
        paymentId);
    return transactions.findPayment(paymentId);
  }

  private static boolean isPermanent(PayPalPayoutException exception) {
    Integer status = exception.httpStatus();
    if (status == null) {
      return false;
    }
    // 408 is a transport timeout and 409 is a duplicate/idempotency conflict: PayPal may have
    // accepted the payout, so keep it recoverable and retry with the same idempotency key. 429 and
    // 5xx are also transient.
    return status >= 400 && status < 500 && status != 408 && status != 409 && status != 429;
  }
}
