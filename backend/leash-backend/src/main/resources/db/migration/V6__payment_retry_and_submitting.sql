-- Reconciler retry state, persisted so a restart or a second instance keeps the backoff.
--
-- attempt_count        consecutive failed repair attempts for this payment
-- next_attempt_at      earliest instant the reconciler may try again; NULL means "no failure
--                      backoff yet", so the normal updated_at threshold applies
--
-- The reconciler still uses updated_at for the initial 60s / 10m threshold and adds
-- next_attempt_at as a second gate after a failed attempt.
ALTER TABLE payment_requests
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at TIMESTAMPTZ;

ALTER TABLE payment_requests
    ADD CONSTRAINT payment_requests_attempt_count_non_negative CHECK (attempt_count >= 0);

-- A submission claim: the gateway moves APPROVED -> SUBMITTING in a short transaction before
-- calling PayPal. An idempotent replay during that window therefore reports SUBMITTING, not a
-- stale APPROVED. A crash leaves the row SUBMITTING for the reconciler to recover.
ALTER TABLE payment_requests
    DROP CONSTRAINT payment_requests_state_valid;

ALTER TABLE payment_requests
    ADD CONSTRAINT payment_requests_state_valid CHECK (
        state IN (
            'PENDING_APPROVAL',
            'APPROVED',
            'SUBMITTING',
            'SUBMITTED',
            'SUCCEEDED',
            'FAILED',
            'REJECTED',
            'DENIED'
        )
    );

-- Budget semantics stay: SUBMITTING is committed money (like APPROVED/SUBMITTED/SUCCEEDED).
CREATE INDEX payment_requests_retry_due_idx
    ON payment_requests (state, next_attempt_at)
    WHERE state IN ('APPROVED', 'SUBMITTING', 'SUBMITTED');
