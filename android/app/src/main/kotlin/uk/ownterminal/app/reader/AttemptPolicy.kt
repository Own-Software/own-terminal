package uk.ownterminal.app.reader

/** Decisions about the saved attempt's [AttemptState], kept free of the SDK so they are unit-testable. */
object AttemptPolicy {
    /**
     * The state saved once the PaymentIntent exists. If Cancel was tapped while it was being set up, no card can have
     * been read, so it is saved as not taken: a cancel request that then fails (no internet), or an app closed before
     * it lands, must never bring this payment back as "not sure".
     */
    fun stateAfterSetup(cancelRequested: Boolean): AttemptState =
        if (cancelRequested) AttemptState.NOT_TAKEN else AttemptState.IN_DOUBT

    /**
     * Whether the attempt may have taken money, so the user must see Stripe's answer about it, or "not sure" if
     * Stripe can't be reached: on app start, and before a retry. Attempts known to have taken nothing are settled
     * quietly.
     */
    fun mayHaveTakenMoney(state: AttemptState): Boolean = state == AttemptState.IN_DOUBT

    /**
     * The reference shown when a charge stops because Stripe can't be reached to check the kept attempt (known to
     * have taken nothing). The screen shows the amount just charged, so the kept attempt's reference is shown only
     * if it is for that amount (a retry would reuse it); for a different amount no payment was created, so none.
     */
    fun referenceForUnreachedRetry(attemptId: String, attemptPence: Long, chargePence: Long): String? =
        attemptId.takeIf { attemptPence == chargePence }
}
