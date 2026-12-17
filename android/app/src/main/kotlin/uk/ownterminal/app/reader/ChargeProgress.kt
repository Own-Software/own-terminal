package uk.ownterminal.app.reader

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val WAITING_FOR_STRIPE_PROMPT = "Waiting for Stripe…"

/**
 * What the charging screen shows, driven by reader and SDK events: the main [prompt], whether the phone is waiting on
 * Stripe ([verifying], Cancel hidden) and the reader's own message during that wait ([readerNote]).
 * Free of SDK types (statuses and messages come in as names/text) so the rules are unit-testable.
 *
 * Why: once the card has been sent, the SDK can wait up to 90 s for Stripe if the internet hangs (seen on
 * 2026-11-23). The screen used to keep the reader's last message ("Remove the card.") with Cancel enabled, which
 * could no longer stop anything.
 */
class ChargeProgress {
    private val _prompt = MutableStateFlow<String?>(null)
    val prompt: StateFlow<String?> = _prompt.asStateFlow()

    private val _verifying = MutableStateFlow(false)
    val verifying: StateFlow<Boolean> = _verifying.asStateFlow()

    private val _readerNote = MutableStateFlow<String?>(null)
    val readerNote: StateFlow<String?> = _readerNote.asStateFlow()

    /** True while processPaymentIntent runs: only then do SDK payment statuses describe this charge. */
    @Volatile private var cardInFlight = false

    @Volatile private var waitingForSdk = false

    fun processingStarted() {
        cardInFlight = true
    }

    /** The SDK answered (success or failure). What follows is this app's own check, or the result. */
    fun processingEnded() {
        cardInFlight = false
        waitingForSdk = false
        _readerNote.value = null
    }

    /** [status] is the SDK's PaymentStatus name. */
    fun onPaymentStatus(status: String) {
        if (!cardInFlight) return
        when (status) {
            // The card has been read and sent; the SDK is waiting for Stripe's answer.
            "PROCESSING" -> {
                waitingForSdk = true
                _readerNote.value = null // anything the reader said before this is stale
                _prompt.value = WAITING_FOR_STRIPE_PROMPT
                _verifying.value = true
            }
            // The reader wants the card again (e.g. tap failed, insert instead): Cancel makes sense again.
            "WAITING_FOR_INPUT" -> backToReader()
        }
    }

    /** The reader asks for a card ([text] is the instruction). */
    fun onReaderInput(text: String) {
        if (waitingForSdk) backToReader()
        if (!_verifying.value) _prompt.value = text
    }

    /** The reader shows a message. While waiting on Stripe it is shown under the main prompt, not instead of it. */
    fun onReaderMessage(text: String) {
        when {
            waitingForSdk -> _readerNote.value = text
            _verifying.value -> Unit // this app is checking with Stripe; the reader's word is not final
            else -> _prompt.value = text
        }
    }

    /** This app is asking Stripe itself; [text] says what about. */
    fun checking(text: String) {
        _readerNote.value = null
        _prompt.value = text
        _verifying.value = true
    }

    fun checkDone() {
        _verifying.value = false
        _prompt.value = null
    }

    fun reset() {
        cardInFlight = false
        waitingForSdk = false
        _readerNote.value = null
        _verifying.value = false
        _prompt.value = null
    }

    private fun backToReader() {
        waitingForSdk = false
        _readerNote.value = null
        _verifying.value = false
    }
}
