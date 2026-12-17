package uk.ownterminal.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uk.ownterminal.app.money.AmountCheck
import uk.ownterminal.app.money.AmountInput
import uk.ownterminal.app.money.checkAmount
import uk.ownterminal.app.money.isValidOptionalEmail
import uk.ownterminal.app.money.message
import uk.ownterminal.app.reader.CardReader
import uk.ownterminal.app.reader.ChargeOutcome
import uk.ownterminal.app.reader.ChargeRequest
import uk.ownterminal.app.reader.ReaderState
import uk.ownterminal.app.reader.SimulatedTestCard
import uk.ownterminal.app.reader.StripeVerdict

enum class Screen { CHARGE, READER, RESULT }

/** Phone-side prerequisites, checked by the Activity (they need Android APIs). */
data class DeviceReadiness(
    val permissionsGranted: Boolean = false,
    val bluetoothOn: Boolean = false,
    val locationOn: Boolean = false,
    /** The user said "don't ask again"; only the system settings screen can fix it. */
    val permissionsBlocked: Boolean = false,
) {
    val ready: Boolean get() = permissionsGranted && bluetoothOn && locationOn
}

/**
 * The banner on the charge screen after "New payment" on a not-sure result: what became of the previous customer's
 * payment. [verdict] is null while Stripe is being asked.
 */
data class PreviousPaymentNote(val amountPence: Long, val verdict: StripeVerdict?)

data class UiState(
    val screen: Screen = Screen.CHARGE,
    val amountInput: String = "",
    val email: String = "",
    val amountError: String? = null,
    val emailError: String? = null,
    val charging: Boolean = false,
    val chargingAmountPence: Long = 0,
    val cancelRequested: Boolean = false,
    val outcome: ChargeOutcome? = null,
    val outcomeAmountPence: Long = 0,
    /** Asking Stripe again about an [ChargeOutcome.Unknown] result. */
    val rechecking: Boolean = false,
    /** On app start, asking Stripe about a payment the app wasn't sure about when it was closed. */
    val checkingLastPayment: Boolean = false,
    val previousPayment: PreviousPaymentNote? = null,
    val readiness: DeviceReadiness = DeviceReadiness(),
    val simulatedCard: SimulatedTestCard = SimulatedTestCard.APPROVED,
)

class PaymentViewModel(
    private val reader: CardReader,
    private val maxAmountPence: Long,
    private val description: String,
    warmUpBackend: suspend () -> Unit = {},
) : ViewModel() {
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    val readerState: StateFlow<ReaderState> = reader.state
    val readerPrompt: StateFlow<String?> = reader.prompt
    val readerVerifying: StateFlow<Boolean> = reader.verifying
    val readerNote: StateFlow<String?> = reader.readerNote
    val isSimulated: Boolean = reader.isSimulated

    private var autoConnectAttempted = false
    private var lastPaymentChecked = false

    /**
     * True while the app is showing the Reader screen only because it was opened without a connected reader.
     * Once the reader connects, the app moves on to the Charge screen by itself. Any manual navigation ends it.
     */
    private var openedOnReaderScreen = false

    init {
        // Open on the Reader screen unless the reader is already connected (e.g. the app was reopened while the
        // process was still alive), so the user sees what's missing instead of a red bar on the Charge screen.
        if (reader.state.value !is ReaderState.Connected) {
            _ui.update { it.copy(screen = Screen.READER) }
            openedOnReaderScreen = true
        }
        viewModelScope.launch {
            reader.state.collect { state ->
                if (state is ReaderState.Updating) {
                    // A required reader update must be watched, not interrupted: show its progress and stay there.
                    _ui.update { if (it.charging) it else it.copy(screen = Screen.READER) }
                    openedOnReaderScreen = true
                }
                if (state is ReaderState.Connected && openedOnReaderScreen) {
                    openedOnReaderScreen = false
                    _ui.update { if (it.screen == Screen.READER && !it.charging) it.copy(screen = Screen.CHARGE) else it }
                }
            }
        }
        // Wake the backend early so a cold start is hidden behind the user typing the amount.
        viewModelScope.launch { warmUpBackend() }
    }

    // ------------------------------------------------------------ amount and email

    fun onKey(key: Char) = editIfIdle { it.copy(amountInput = AmountInput.press(it.amountInput, key), amountError = null) }

    fun onBackspace() = editIfIdle { it.copy(amountInput = AmountInput.backspace(it.amountInput), amountError = null) }

    fun onClearAmount() = editIfIdle { it.copy(amountInput = "", amountError = null) }

    fun onEmailChange(value: String) = editIfIdle { it.copy(email = value.take(254), emailError = null) }

    private fun editIfIdle(change: (UiState) -> UiState) = _ui.update { if (it.charging) it else change(it) }

    // ------------------------------------------------------------ reader

    /**
     * Called by the Activity on start and every time the app comes back on screen.
     * Connects automatically the first time, and again on return if the reader dropped
     * (e.g. the screen went off and Android cut the app's network, or the reader slept).
     */
    fun onReadinessChanged(readiness: DeviceReadiness) {
        _ui.update { it.copy(readiness = readiness) }
        autoConnect()
        // The SDK needs the permissions (not the reader) to ask Stripe.
        if (readiness.permissionsGranted && !lastPaymentChecked) {
            lastPaymentChecked = true
            checkLastPayment()
        }
    }

    /** Connects if the phone is ready, nothing is charging, and this is the first try or the reader dropped. */
    private fun autoConnect() {
        if (_ui.value.readiness.ready && !_ui.value.charging &&
            (!autoConnectAttempted || reader.state.value is ReaderState.Disconnected)
        ) {
            autoConnectAttempted = true
            connectReader()
        }
    }

    /**
     * Once per app start: if the app was closed while unsure about a payment (mid-payment, checking, or on the
     * not-sure screen), show what Stripe says about it before anything else. Other leftovers are settled quietly.
     */
    private fun checkLastPayment() {
        val inDoubt = reader.attemptInDoubt()
        if (inDoubt == null) {
            viewModelScope.launch { reader.checkLastAttemptOnStart() }
            return
        }
        _ui.update { it.copy(charging = true, checkingLastPayment = true, chargingAmountPence = inDoubt.amountPence) }
        viewModelScope.launch {
            val outcome = reader.checkLastAttemptOnStart()
            _ui.update {
                val done = it.copy(charging = false, checkingLastPayment = false)
                if (outcome == null) {
                    done
                } else {
                    val unsure = outcome is ChargeOutcome.Unknown
                    done.copy(
                        screen = Screen.RESULT,
                        outcome = outcome,
                        outcomeAmountPence = inDoubt.amountPence,
                        // "Retry payment" on a not-sure result goes back to the same charge.
                        amountInput = if (unsure) AmountInput.fromPence(inDoubt.amountPence) else it.amountInput,
                        email = if (unsure) inDoubt.receiptEmail.orEmpty() else it.email,
                    )
                }
            }
            // Bluetooth or Location may have been switched on while the check ran (connecting waited for it).
            autoConnect()
        }
    }

    fun connectReader() {
        if (!_ui.value.readiness.ready) {
            _ui.update { it.copy(screen = Screen.READER) }
            return
        }
        viewModelScope.launch { reader.connect() }
    }

    fun onSimulatedCardChange(card: SimulatedTestCard) {
        reader.setSimulatedCard(card)
        _ui.update { it.copy(simulatedCard = card) }
    }

    // ------------------------------------------------------------ charging

    fun onCharge() {
        val s = _ui.value
        if (s.charging) return
        val check = checkAmount(s.amountInput, maxAmountPence)
        val emailOk = isValidOptionalEmail(s.email)
        if (check !is AmountCheck.Ok || !emailOk) {
            _ui.update {
                it.copy(
                    amountError = check.message(),
                    emailError = if (emailOk) null else "That email address doesn't look right. Fix it or clear it.",
                )
            }
            return
        }
        if (reader.state.value !is ReaderState.Connected) {
            _ui.update { it.copy(screen = Screen.READER) }
            return
        }
        val receiptEmail = s.email.trim().ifBlank { null }
        val request = ChargeRequest(
            amountPence = check.pence,
            receiptEmail = receiptEmail,
            description = descriptionFor(receiptEmail),
        )
        _ui.update {
            it.copy(charging = true, chargingAmountPence = check.pence, cancelRequested = false, previousPayment = null)
        }
        viewModelScope.launch {
            val outcome = reader.charge(request)
            _ui.update {
                it.copy(
                    charging = false,
                    cancelRequested = false,
                    outcome = outcome,
                    outcomeAmountPence = check.pence,
                    screen = Screen.RESULT,
                )
            }
        }
    }

    // ------------------------------------------------------------ "not sure" results

    /**
     * "Check again" on the not-sure screen: one more short round of questions to Stripe. There are no automatic
     * re-checks after the result is shown; the reader already asked Stripe for up to 20 seconds (owner's limit, so the
     * customer isn't kept waiting), and the screen tells the user to check the Stripe app.
     */
    fun onCheckAgain() {
        val s = _ui.value
        val unknown = s.outcome as? ChargeOutcome.Unknown ?: return
        if (s.charging || s.rechecking || s.screen != Screen.RESULT) return
        _ui.update { it.copy(rechecking = true) }
        viewModelScope.launch {
            val result = reader.recheck(unknown)
            _ui.update {
                // Only replace the result if the user is still looking at the same not-sure screen. The answer is
                // about that attempt, so show its amount (a retry may have been started with another amount).
                if (it.outcome === unknown && it.screen == Screen.RESULT) {
                    it.copy(outcome = result, outcomeAmountPence = unknown.amountPence, rechecking = false)
                } else {
                    it.copy(rechecking = false)
                }
            }
        }
    }

    /** The owner asked for the receipt email in the description, so it shows in the Dashboard's payment list. */
    private fun descriptionFor(receiptEmail: String?): String =
        if (receiptEmail == null) description else "$description – $receiptEmail"

    fun onCancelCharge() {
        if (!_ui.value.charging) return
        _ui.update { it.copy(cancelRequested = true) }
        reader.cancelCharge()
    }

    // ------------------------------------------------------------ navigation

    /**
     * "New payment": clear everything for the next customer. An unfinished attempt is settled in the background
     * (cancelled if no money was taken), never reused. After a not-sure result, a banner on the charge screen says
     * what became of it, so the previous customer's result is never shown as this customer's.
     */
    fun onNewPayment() {
        val previous = _ui.value.outcome
        if (_ui.value.charging || _ui.value.rechecking) return
        val note = (previous as? ChargeOutcome.Unknown)?.let { PreviousPaymentNote(it.amountPence, verdict = null) }
        _ui.update {
            it.copy(
                screen = Screen.CHARGE, outcome = null, amountInput = "", email = "", amountError = null,
                emailError = null, previousPayment = note,
            )
        }
        if (previous == null || previous is ChargeOutcome.Approved || previous is ChargeOutcome.EarlierPaymentWentThrough) {
            return // nothing unfinished
        }
        viewModelScope.launch {
            val answer = reader.startNewPayment()
            if (note != null) {
                _ui.update {
                    // Only if the banner is still showing (not replaced by a charge that has started since).
                    if (it.previousPayment !== note) it
                    else it.copy(previousPayment = answer?.let { a -> PreviousPaymentNote(a.amountPence, a.verdict) })
                }
            }
        }
    }

    /** "Retry payment": back to the charge screen with the same amount and email (no money was taken, or unknown). */
    fun onRetry() {
        if (_ui.value.rechecking) return
        _ui.update { it.copy(screen = Screen.CHARGE, outcome = null) }
    }

    fun onShowReader() {
        openedOnReaderScreen = false
        _ui.update { if (it.charging) it else it.copy(screen = Screen.READER) }
    }

    /** @return true if the back press was handled here, false to let the app close. */
    fun onBack(): Boolean {
        val s = _ui.value
        return when {
            s.charging -> true // never leave mid-payment; use Cancel
            reader.state.value is ReaderState.Updating -> true // never leave a reader update
            s.screen == Screen.READER -> {
                openedOnReaderScreen = false
                _ui.update { it.copy(screen = Screen.CHARGE) }
                true
            }
            s.screen == Screen.RESULT -> {
                // The phone's back gesture means "Retry payment" where that's offered: the safe default.
                val outcome = s.outcome
                val canRetry = outcome != null &&
                    resultContent(outcome, s.outcomeAmountPence).buttons.any { it.action == ResultAction.RETRY }
                if (s.rechecking) Unit else if (canRetry) onRetry() else onNewPayment()
                true
            }
            else -> false
        }
    }
}
