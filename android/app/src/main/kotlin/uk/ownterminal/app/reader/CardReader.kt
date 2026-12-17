package uk.ownterminal.app.reader

import kotlinx.coroutines.flow.StateFlow

/**
 * Everything the UI needs from the card reader, with no Stripe SDK types.
 * [StripeCardReader] implements it with the SDK; tests use a fake.
 */
interface CardReader {
    val state: StateFlow<ReaderState>

    /** What the reader is asking the customer to do right now, e.g. "Insert, tap or swipe the card". */
    val prompt: StateFlow<String?>

    /**
     * True once the card has been sent and the phone is waiting on Stripe: the SDK waiting for Stripe's answer (up to
     * 90 s if the internet hangs), then this app double-checking with Stripe. Cancelling can't stop anything then.
     */
    val verifying: StateFlow<Boolean>

    /** What the reader itself says while the SDK waits for Stripe (e.g. "Remove the card."), or null. */
    val readerNote: StateFlow<String?>

    val isSimulated: Boolean

    /** Find the reader and connect to it. Progress and errors are reported through [state]. */
    suspend fun connect()

    /** Take a payment. Never throws: every result, including "we don't know", is a [ChargeOutcome]. */
    suspend fun charge(request: ChargeRequest): ChargeOutcome

    /**
     * Ask Stripe again what became of the attempt that ended in [unknown]. Returns the settled outcome, or
     * [ChargeOutcome.Unknown] again if Stripe still can't say. Never charges anything.
     */
    suspend fun recheck(unknown: ChargeOutcome.Unknown): ChargeOutcome

    /**
     * The user chose "New payment": the next charge is for another customer. Settles the last unfinished attempt
     * without charging anything: cancels it if Stripe says no money was taken. Returns what Stripe said about it (for
     * the banner on the charge screen), or null if there was no unfinished attempt. Never blocks the next charge.
     */
    suspend fun startNewPayment(): PreviousPayment?

    /**
     * On app start: the attempt this app wasn't sure about when it was last closed (killed mid-payment, while
     * checking with Stripe, or on the not-sure screen), or null if there is none. Read from the phone, no network.
     */
    fun attemptInDoubt(): ChargeRequest?

    /**
     * On app start: asks Stripe about [attemptInDoubt] and returns what to show (success, didn't go through, or
     * still not sure), or null if there was nothing in doubt. Any other leftover attempt (a known decline, or one the
     * user moved on from) is settled quietly. Works without a connected reader. Never charges anything.
     */
    suspend fun checkLastAttemptOnStart(): ChargeOutcome?

    /** Ask the reader to stop waiting for a card. The pending [charge] then returns [ChargeOutcome.Cancelled]. */
    fun cancelCharge()

    /** Simulated reader only: which test card the next payment uses. */
    fun setSimulatedCard(card: SimulatedTestCard)
}

sealed interface ReaderState {
    /** Not connected. [problem] is a plain-English reason, if there is one. */
    data class Disconnected(val problem: String? = null) : ReaderState
    data object Searching : ReaderState
    data object Connecting : ReaderState

    /** Installing a required reader update. [progress] is 0.0..1.0. */
    data class Updating(val progress: Float) : ReaderState
    data object Reconnecting : ReaderState
    data class Connected(
        val name: String,
        val batteryPercent: Int?,
        val lowBattery: Boolean,
        val simulated: Boolean,
    ) : ReaderState
}

data class ChargeRequest(
    val amountPence: Long,
    val receiptEmail: String?,
    val description: String,
)

sealed interface ChargeOutcome {
    /** Money was taken. [earlierAt] (epoch ms) is set when this is a payment from before the app was restarted. */
    data class Approved(
        val amountPence: Long,
        val paymentIntentId: String?,
        val receiptEmail: String?,
        val earlierAt: Long? = null,
    ) : ChargeOutcome

    /** The card was declined. No money was taken. */
    data class Declined(val reason: String, val paymentIntentId: String?) : ChargeOutcome

    /**
     * Something went wrong before any money could be taken (card not read, reader not connected, ...).
     * [earlierAt] (epoch ms) is set when this is a payment from before the app was restarted; it was cancelled.
     */
    data class NotCharged(val reason: String, val paymentIntentId: String?, val earlierAt: Long? = null) : ChargeOutcome

    /** Stopped by the user or on the reader. No money was taken. */
    data object Cancelled : ChargeOutcome

    /**
     * Stripe couldn't say within 20 seconds whether money was taken ([cause]: no answer, our backend refusing, or
     * Stripe still processing the payment). The user must check the Stripe app. The attempt is kept, so "Check again"
     * ([CardReader.recheck]) can ask once more, and "Retry payment" checks it first: it is never charged twice.
     * [earlierAt] (epoch ms) is set when the attempt is from before the app was restarted.
     */
    data class Unknown(
        val paymentIntentId: String?,
        val amountPence: Long,
        val cause: UnknownCause = UnknownCause.NO_ANSWER,
        val earlierAt: Long? = null,
    ) : ChargeOutcome

    /**
     * "Retry payment": the last attempt turns out to have taken the money, found when checking it before the retry.
     * This customer has already paid; the new charge was not started.
     */
    data class EarlierPaymentWentThrough(val amountPence: Long, val paymentIntentId: String) : ChargeOutcome
}

/** Why Stripe couldn't say whether money was taken; decides the hint on the not-sure screen. */
enum class UnknownCause {
    /** No answer: usually the phone's internet. */
    NO_ANSWER,

    /** Our backend was reached but refused (e.g. the budget kill switch's 403): the internet is fine. */
    SERVER_PROBLEM,

    /** Stripe answered, but the payment is still being processed. */
    STILL_PROCESSING,

    /** Stripe's SDK couldn't be started on this phone, so Stripe couldn't be asked at all. */
    APP_PROBLEM,

    /** Stripe couldn't be asked because this phone's sign-in to our backend is refused (not set up / revoked). */
    NOT_ENROLLED,

    /** Stripe couldn't be asked because the phone's clock is too far off for its sign-in. */
    CLOCK_WRONG,
}

/** What Stripe said about the last attempt after the user moved on to a new payment. */
data class PreviousPayment(val amountPence: Long, val verdict: StripeVerdict)

enum class SimulatedTestCard(val label: String) {
    APPROVED("Approved (Visa)"),
    DECLINED("Declined"),
    INSUFFICIENT_FUNDS("Insufficient funds"),
    EXPIRED("Expired card"),
}
