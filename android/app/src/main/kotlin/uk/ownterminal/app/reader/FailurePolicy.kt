package uk.ownterminal.app.reader

/** Money-safety decisions about SDK failures, keyed by error-code names so they are unit-testable without the SDK. */
object FailurePolicy {
    /**
     * True if a failed payment really was cancelled by a person: the reader's own cancel button, or the app's Cancel.
     * The SDK also reports `CANCELED` when the reader connection is lost mid-payment (seen with phone
     * Bluetooth turned off on a real reader); that must not be shown as "cancelled" or forget the PaymentIntent.
     */
    fun isGenuineCancel(errorCode: String, cancelRequestedInApp: Boolean): Boolean = when (errorCode) {
        "CANCELED_BY_READER" -> true
        "CANCELED" -> cancelRequestedInApp
        else -> false
    }

    /**
     * Errors that can only happen before the card details were sent to Stripe (the card was never read), so no money
     * can have been taken even if Stripe can't be reached to double-check. Every other error, including declines
     * reported by the reader and a chip card removed early, is checked with Stripe: the reader can show a
     * failure while Stripe has approved the payment.
     */
    fun failsBeforeCardIsSent(errorCode: String): Boolean =
        errorCode in setOf("CARD_READ_TIMED_OUT", "CARD_INSERT_NOT_READ", "CARD_SWIPE_NOT_READ")

    /**
     * True if the SDK error is already Stripe's own answer: Stripe declined the card and sent back the updated
     * PaymentIntent, still waiting for a card. Nothing more to ask Stripe.
     */
    fun isStripesOwnDecline(errorCode: String, returnedStatus: String?): Boolean =
        errorCode == "DECLINED_BY_STRIPE_API" && returnedStatus == "REQUIRES_PAYMENT_METHOD"

    /**
     * Whether a failed payment must be checked with Stripe before telling the user anything. Not when the error itself
     * proves no money was taken ([failsBeforeCardIsSent], [isStripesOwnDecline]): then the answer is immediate.
     */
    fun needsStripeCheck(errorCode: String, returnedStatus: String?): Boolean =
        !failsBeforeCardIsSent(errorCode) && !isStripesOwnDecline(errorCode, returnedStatus)

    /** What a PaymentIntent status read from Stripe says about the money. [status] is null if Stripe didn't answer. */
    fun verdict(status: String?): StripeVerdict = when (status) {
        "SUCCEEDED" -> StripeVerdict.TAKEN
        "REQUIRES_PAYMENT_METHOD", "REQUIRES_CONFIRMATION" -> StripeVerdict.NOT_TAKEN
        "CANCELED" -> StripeVerdict.CANCELLED
        // No answer, or a status that may still change (PROCESSING, REQUIRES_CAPTURE, ...): ask again later.
        else -> StripeVerdict.UNKNOWN
    }
}

enum class StripeVerdict {
    /** The payment went through. */
    TAKEN,

    /** No money taken; the PaymentIntent can be retried with the same card or another. */
    NOT_TAKEN,

    /** The PaymentIntent was cancelled; no money taken and it can't be reused. */
    CANCELLED,

    /** Stripe couldn't be reached, or the payment is still being processed. */
    UNKNOWN,
}
