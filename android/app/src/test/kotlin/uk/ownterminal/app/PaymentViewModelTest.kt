package uk.ownterminal.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import uk.ownterminal.app.reader.CardReader
import uk.ownterminal.app.reader.ChargeOutcome
import uk.ownterminal.app.reader.ChargeRequest
import uk.ownterminal.app.reader.Messages
import uk.ownterminal.app.reader.PreviousPayment
import uk.ownterminal.app.reader.StripeVerdict
import uk.ownterminal.app.ui.PreviousPaymentNote
import uk.ownterminal.app.reader.ReaderState
import uk.ownterminal.app.reader.SimulatedTestCard
import uk.ownterminal.app.ui.DeviceReadiness
import uk.ownterminal.app.ui.PaymentViewModel
import uk.ownterminal.app.ui.Screen
import uk.ownterminal.app.ui.resultContent
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fake reader: no SDK, no Bluetooth. Charges complete when the test says so. */
class FakeCardReader(connected: Boolean = true) : CardReader {
    override val state = MutableStateFlow<ReaderState>(
        if (connected) ReaderState.Connected("Fake", 80, false, true) else ReaderState.Disconnected()
    )
    override val prompt = MutableStateFlow<String?>(null)
    override val verifying = MutableStateFlow(false)
    override val readerNote = MutableStateFlow<String?>(null)
    override val isSimulated = true

    var connectCalls = 0
    val requests = mutableListOf<ChargeRequest>()
    var nextOutcome = CompletableDeferred<ChargeOutcome>()
    var cancelCalls = 0
    var chosenCard: SimulatedTestCard? = null

    override suspend fun connect() {
        connectCalls++
        state.value = ReaderState.Connected("Fake", 80, false, true)
    }

    override suspend fun charge(request: ChargeRequest): ChargeOutcome {
        requests += request
        return nextOutcome.await().also { nextOutcome = CompletableDeferred() }
    }

    /** Answers for [recheck], in order; when empty, Stripe "still can't be reached". */
    val recheckAnswers = ArrayDeque<ChargeOutcome>()
    val rechecked = mutableListOf<String?>()

    override suspend fun recheck(unknown: ChargeOutcome.Unknown): ChargeOutcome {
        rechecked += unknown.paymentIntentId
        return recheckAnswers.removeFirstOrNull() ?: unknown
    }

    var newPaymentCalls = 0
    var newPaymentAnswer = CompletableDeferred<PreviousPayment?>()

    override suspend fun startNewPayment(): PreviousPayment? {
        newPaymentCalls++
        return newPaymentAnswer.await()
    }

    /** The attempt saved as "in doubt" when the app was last closed. */
    var inDoubt: ChargeRequest? = null
    var startCheckAnswer = CompletableDeferred<ChargeOutcome?>()
    var startChecks = 0

    override fun attemptInDoubt(): ChargeRequest? = inDoubt

    override suspend fun checkLastAttemptOnStart(): ChargeOutcome? {
        startChecks++
        return if (inDoubt == null) null else startCheckAnswer.await()
    }

    override fun cancelCharge() {
        cancelCalls++
        nextOutcome.complete(ChargeOutcome.Cancelled)
    }

    override fun setSimulatedCard(card: SimulatedTestCard) {
        chosenCard = card
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentViewModelTest {
    private val ready = DeviceReadiness(permissionsGranted = true, bluetoothOn = true, locationOn = true)

    private val main = UnconfinedTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(main)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun vm(reader: CardReader, max: Long = 100_000) = PaymentViewModel(reader, max, "Test payment")

    private fun PaymentViewModel.type(s: String) = s.forEach { onKey(it) }

    @Test fun `successful charge goes to result and new payment clears the form`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("12.5")
        vm.onEmailChange(" jo@example.com ")
        vm.onCharge()

        assertTrue(vm.ui.value.charging)
        assertEquals(1250, vm.ui.value.chargingAmountPence)
        assertEquals(ChargeRequest(1250, "jo@example.com", "Test payment – jo@example.com"), reader.requests.single())

        reader.nextOutcome.complete(ChargeOutcome.Approved(1250, "pi_1", "jo@example.com"))
        val s = vm.ui.value
        assertFalse(s.charging)
        assertEquals(Screen.RESULT, s.screen)
        assertTrue(s.outcome is ChargeOutcome.Approved)

        vm.onNewPayment()
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
        assertEquals("", vm.ui.value.amountInput)
        assertEquals("", vm.ui.value.email)
    }

    @Test fun `blank email is sent as no receipt`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("5")
        vm.onEmailChange("   ")
        vm.onCharge()
        assertNull(reader.requests.single().receiptEmail)
        assertEquals("Test payment", reader.requests.single().description)
    }

    @Test fun `opens on the charge screen when the reader is already connected`() {
        assertEquals(Screen.CHARGE, vm(FakeCardReader(connected = true)).ui.value.screen)
    }

    @Test fun `opens on the reader screen when the phone is not ready`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        assertEquals(Screen.READER, vm.ui.value.screen)
        vm.onReadinessChanged(ready.copy(bluetoothOn = false))
        assertEquals(Screen.READER, vm.ui.value.screen)
        assertEquals(0, reader.connectCalls)
    }

    @Test fun `opened on reader screen moves to charge once the reader connects`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        assertEquals(Screen.READER, vm.ui.value.screen)
        vm.onReadinessChanged(ready) // auto-connect; the fake connects immediately
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
    }

    @Test fun `stays on reader screen when the launch connection fails`() {
        val reader = object : CardReader by FakeCardReader(connected = false) {
            override suspend fun connect() {
                (state as MutableStateFlow).value = ReaderState.Disconnected("No card reader found.")
            }
        }
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        assertEquals(Screen.READER, vm.ui.value.screen)
    }

    @Test fun `leaving the launch reader screen by hand is respected`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        assertTrue(vm.onBack())
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
        vm.onShowReader()
        reader.state.value = ReaderState.Connected("Fake", 80, false, true)
        assertEquals(Screen.READER, vm.ui.value.screen, "a reader screen the user opened must not close by itself")
    }

    @Test fun `a reader update shows the reader screen and back cannot leave it`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        vm.onBack() // user went to the charge screen while it was connecting
        reader.state.value = ReaderState.Updating(0.1f)
        assertEquals(Screen.READER, vm.ui.value.screen)
        assertTrue(vm.onBack())
        assertEquals(Screen.READER, vm.ui.value.screen)
        reader.state.value = ReaderState.Connected("Fake", 80, false, false)
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
    }

    // ------------------------------------------------------------ phone sign-in (auth) states

    /** A reader whose connect fails with [problems] in turn (the connection token was refused), then connects. */
    private class SignInReader(vararg problems: String) : CardReader by FakeCardReader(connected = false) {
        val left = ArrayDeque(problems.toList())
        var connects = 0
        override suspend fun connect() {
            connects++
            (state as MutableStateFlow).value =
                left.removeFirstOrNull()?.let { ReaderState.Disconnected(it) } ?: ReaderState.Connected("Fake", 80, false, true)
        }
    }

    @Test fun `each sign-in problem is shown on the reader screen`() {
        listOf(
            Messages.NOT_ENROLLED, Messages.CLOCK_WRONG, Messages.SERVER_PROBLEM, Messages.PAYMENT_SERVER_UNREACHABLE,
        ).forEach { message ->
            val reader = SignInReader(message)
            val vm = vm(reader)
            vm.onReadinessChanged(ready)
            assertEquals(Screen.READER, vm.ui.value.screen, message)
            assertEquals(ReaderState.Disconnected(message), vm.readerState.value)
        }
    }

    @Test fun `once the phone is enrolled, coming back to the app connects and moves on by itself`() {
        // Enrolment takes 70-90 s to spread: the first tries still get "isn't set up".
        val reader = SignInReader(Messages.NOT_ENROLLED, Messages.NOT_ENROLLED)
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        vm.onReadinessChanged(ready) // app back on screen
        assertEquals(Screen.READER, vm.ui.value.screen)
        assertEquals(ReaderState.Disconnected(Messages.NOT_ENROLLED), vm.readerState.value)
        vm.onReadinessChanged(ready) // back again, after enrolment took effect: no reinstall, no tap needed
        assertEquals(3, reader.connects)
        assertTrue(vm.readerState.value is ReaderState.Connected)
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
    }

    @Test fun `Connect on the reader screen retries the sign-in`() {
        val reader = SignInReader(Messages.CLOCK_WRONG)
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        assertEquals(ReaderState.Disconnected(Messages.CLOCK_WRONG), vm.readerState.value)
        vm.connectReader() // the user fixed the clock and tapped Connect
        assertTrue(vm.readerState.value is ReaderState.Connected)
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
    }

    @Test fun `losing the sign-in mid-charge never switches screens or interrupts the charge`() {
        listOf(Messages.NOT_ENROLLED, Messages.CLOCK_WRONG, Messages.SERVER_PROBLEM).forEach { message ->
            val reader = FakeCardReader()
            val vm = vm(reader)
            vm.onReadinessChanged(ready)
            vm.type("1")
            vm.onCharge()
            assertTrue(vm.ui.value.charging)
            val screen = vm.ui.value.screen
            val connects = reader.connectCalls

            reader.state.value = ReaderState.Disconnected(message) // e.g. the SDK's next token request was refused
            vm.onReadinessChanged(ready) // even the app coming back on screen doesn't reconnect mid-charge
            assertTrue(vm.ui.value.charging, message)
            assertEquals(screen, vm.ui.value.screen, message)
            assertEquals(0, reader.cancelCalls)
            assertEquals(connects, reader.connectCalls)

            reader.nextOutcome.complete(ChargeOutcome.Approved(100, "pi_1", null))
            assertEquals(Screen.RESULT, vm.ui.value.screen, "the charge's own result is shown, not the reader screen")
            assertTrue(vm.ui.value.outcome is ChargeOutcome.Approved)
        }
    }

    @Test fun `a later disconnect does not jump to the reader screen`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
        reader.state.value = ReaderState.Disconnected("Lost the connection")
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
    }

    @Test fun `amount below minimum is rejected without charging`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("0.29")
        vm.onCharge()
        assertFalse(vm.ui.value.charging)
        assertNotNull(vm.ui.value.amountError)
        assertTrue(reader.requests.isEmpty())
    }

    @Test fun `amount above maximum is rejected`() {
        val reader = FakeCardReader()
        val vm = vm(reader, max = 5_000)
        vm.type("50.01")
        vm.onCharge()
        assertTrue(vm.ui.value.amountError!!.contains("£50.00"))
        assertTrue(reader.requests.isEmpty())
    }

    @Test fun `invalid email blocks the charge`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("5")
        vm.onEmailChange("not-an-email")
        vm.onCharge()
        assertNotNull(vm.ui.value.emailError)
        assertTrue(reader.requests.isEmpty())
    }

    @Test fun `charging without a connected reader goes to the reader screen`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        vm.type("5")
        vm.onCharge()
        assertEquals(Screen.READER, vm.ui.value.screen)
        assertTrue(reader.requests.isEmpty())
    }

    @Test fun `cancel during charge ends in cancelled result`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("5")
        vm.onCharge()
        vm.onCancelCharge()
        assertEquals(1, reader.cancelCalls)
        assertEquals(ChargeOutcome.Cancelled, vm.ui.value.outcome)
        assertFalse(vm.ui.value.charging)
    }

    @Test fun `keypad and back are locked while charging`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("5")
        vm.onCharge()
        vm.onKey('9')
        vm.onEmailChange("x@y.zz")
        assertEquals("5", vm.ui.value.amountInput)
        assertEquals("", vm.ui.value.email)
        assertTrue(vm.onBack(), "back must be swallowed mid-payment")
        assertTrue(vm.ui.value.charging)
        vm.onCharge() // double tap must not start a second charge
        assertEquals(1, reader.requests.size)
    }

    @Test fun `retry payment keeps amount so the retry sends the identical request`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("7.25")
        vm.onEmailChange("a@b.co")
        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.Declined("Not enough money on the card.", "pi_1"))
        assertEquals(Screen.RESULT, vm.ui.value.screen)

        vm.onRetry()
        assertEquals("7.25", vm.ui.value.amountInput)
        vm.onCharge()
        assertEquals(reader.requests[0], reader.requests[1])
    }

    @Test fun `unknown outcome back press returns to charge keeping the amount`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("3")
        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.Unknown("pi_2", 300))
        assertTrue(vm.onBack())
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
        assertEquals("3", vm.ui.value.amountInput)
    }

    @Test fun `reader auto-connects once when the phone becomes ready`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        vm.onReadinessChanged(ready.copy(bluetoothOn = false))
        assertEquals(0, reader.connectCalls)
        vm.onReadinessChanged(ready)
        vm.onReadinessChanged(ready)
        assertEquals(1, reader.connectCalls)
        assertTrue(reader.state.value is ReaderState.Connected)
    }

    @Test fun `returning to the app reconnects a dropped reader`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        assertEquals(1, reader.connectCalls)
        reader.state.value = ReaderState.Disconnected("Lost the connection")
        vm.onReadinessChanged(ready) // onResume
        assertEquals(2, reader.connectCalls)
    }

    @Test fun `connect without permissions shows reader screen instead`() {
        val reader = FakeCardReader(connected = false)
        val vm = vm(reader)
        vm.connectReader()
        assertEquals(0, reader.connectCalls)
        assertEquals(Screen.READER, vm.ui.value.screen)
    }

    @Test fun `back from reader screen returns to charge, back on charge exits`() {
        val vm = vm(FakeCardReader())
        vm.onShowReader()
        assertTrue(vm.onBack())
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
        assertFalse(vm.onBack())
    }

    @Test fun `simulated card choice is passed to the reader`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.onSimulatedCardChange(SimulatedTestCard.INSUFFICIENT_FUNDS)
        assertEquals(SimulatedTestCard.INSUFFICIENT_FUNDS, reader.chosenCard)
        assertEquals(SimulatedTestCard.INSUFFICIENT_FUNDS, vm.ui.value.simulatedCard)
    }

    // ------------------------------------------------------------ not-sure results are re-checked with Stripe

    private fun unknownResult(reader: FakeCardReader, vm: PaymentViewModel, id: String = "pi_u") {
        vm.type("59")
        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.Unknown(id, 5900))
        assertTrue(vm.ui.value.outcome is ChargeOutcome.Unknown)
    }

    @Test fun `not-sure result is not re-checked automatically`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        main.scheduler.advanceTimeBy(10 * 60_000L)
        assertTrue(reader.rechecked.isEmpty(), "the reader already spent the 20 s budget; the user checks the Stripe app")
        assertTrue(vm.ui.value.outcome is ChargeOutcome.Unknown)
    }

    @Test fun `check again asks Stripe straight away`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        reader.recheckAnswers += ChargeOutcome.NotCharged("The payment didn't go through.", "pi_u")
        vm.onCheckAgain()
        assertEquals(listOf<String?>("pi_u"), reader.rechecked)
        assertTrue(vm.ui.value.outcome is ChargeOutcome.NotCharged)
    }

    @Test fun `check again does nothing once the user has left the screen`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        vm.onRetry()
        vm.onCheckAgain()
        assertTrue(reader.rechecked.isEmpty())
    }

    @Test fun `check again that still gets no answer keeps the not-sure screen`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        vm.onCheckAgain()
        assertEquals(1, reader.rechecked.size)
        assertTrue(vm.ui.value.outcome is ChargeOutcome.Unknown)
        assertFalse(vm.ui.value.rechecking)
    }

    @Test fun `a late answer does not overwrite a newer screen`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        vm.onRetry()
        vm.onCharge() // retry
        reader.recheckAnswers += ChargeOutcome.Approved(5900, "pi_u", null)
        vm.onCheckAgain() // ignored: no not-sure screen showing
        assertTrue(vm.ui.value.charging)
        assertTrue(reader.rechecked.isEmpty())
    }

    // ------------------------------------------------------------ retry payment vs new payment

    @Test fun `new payment after a decline settles the old attempt quietly, without a banner`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("7.25")
        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.Declined("Card declined", "pi_1"))
        vm.onNewPayment()
        assertEquals(1, reader.newPaymentCalls)
        assertEquals("", vm.ui.value.amountInput)
        assertNull(vm.ui.value.previousPayment)
    }

    @Test fun `new payment after a success has nothing to settle`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("5")
        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.Approved(500, "pi_1", null))
        vm.onNewPayment()
        assertEquals(0, reader.newPaymentCalls)
    }

    @Test fun `new payment after not-sure shows what became of the previous payment`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        vm.onNewPayment()
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
        assertEquals("", vm.ui.value.amountInput)
        assertEquals(PreviousPaymentNote(5900, null), vm.ui.value.previousPayment, "checking")

        reader.newPaymentAnswer.complete(PreviousPayment(5900, StripeVerdict.TAKEN))
        assertEquals(PreviousPaymentNote(5900, StripeVerdict.TAKEN), vm.ui.value.previousPayment)

        vm.type("59")
        vm.onCharge() // the next customer is never blocked, and the banner goes
        assertTrue(vm.ui.value.charging)
        assertNull(vm.ui.value.previousPayment)
    }

    @Test fun `a late answer about the previous payment does not reappear once the next charge started`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        vm.onNewPayment()
        vm.type("12")
        vm.onCharge()
        reader.newPaymentAnswer.complete(PreviousPayment(5900, StripeVerdict.UNKNOWN))
        assertNull(vm.ui.value.previousPayment)
    }

    @Test fun `back on a not-sure result means retry, back on already-paid means new payment`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        unknownResult(reader, vm)
        vm.onBack()
        assertEquals("59", vm.ui.value.amountInput)
        assertEquals(0, reader.newPaymentCalls)

        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.EarlierPaymentWentThrough(5900, "pi_u"))
        vm.onBack()
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
        assertEquals("", vm.ui.value.amountInput)
    }

    // ------------------------------------------------------------ app start

    @Test fun `on start, a payment left in doubt is checked first and its result shown`() {
        val reader = FakeCardReader().apply { inDoubt = ChargeRequest(6400, null, "Test payment") }
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        assertTrue(vm.ui.value.charging, "checking overlay")
        assertTrue(vm.ui.value.checkingLastPayment)
        assertEquals(6400, vm.ui.value.chargingAmountPence)

        reader.startCheckAnswer.complete(ChargeOutcome.Approved(6400, "pi_old", null, earlierAt = 1L))
        val s = vm.ui.value
        assertFalse(s.charging)
        assertEquals(Screen.RESULT, s.screen)
        assertTrue(s.outcome is ChargeOutcome.Approved)
        assertEquals("", s.amountInput)

        vm.onReadinessChanged(ready)
        assertEquals(1, reader.startChecks, "only once per app start")
    }

    @Test fun `on start, a payment still not known fills the form so retry payment is the same charge`() {
        val reader = FakeCardReader().apply { inDoubt = ChargeRequest(6400, "a@b.co", "Test payment – a@b.co") }
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        reader.startCheckAnswer.complete(ChargeOutcome.Unknown("pi_old", 6400, earlierAt = 1L))
        assertTrue(vm.ui.value.outcome is ChargeOutcome.Unknown)
        vm.onRetry()
        vm.onCharge()
        assertEquals(ChargeRequest(6400, "a@b.co", "Test payment – a@b.co"), reader.requests.single())
    }

    @Test fun `on start, nothing in doubt goes straight on`() {
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.onReadinessChanged(ready)
        assertEquals(1, reader.startChecks, "leftovers are still settled quietly")
        assertFalse(vm.ui.value.charging)
        assertEquals(Screen.CHARGE, vm.ui.value.screen)
    }

    @Test fun `on start, Bluetooth switched on during the check still connects the reader afterwards`() {
        val reader = FakeCardReader(connected = false).apply { inDoubt = ChargeRequest(6400, null, "Test payment") }
        val vm = vm(reader)
        vm.onReadinessChanged(ready.copy(bluetoothOn = false))
        vm.onReadinessChanged(ready) // from quick settings, while the overlay is up
        assertEquals(0, reader.connectCalls, "not while the check runs")
        reader.startCheckAnswer.complete(ChargeOutcome.Approved(6400, "pi_old", null, earlierAt = 1L))
        assertEquals(1, reader.connectCalls)
    }

    @Test fun `check again shows the amount of the payment it asked about, not of the retry`() {
        // Not sure about £31, retried at £30, then "didn't go through" about the £31.
        val reader = FakeCardReader()
        val vm = vm(reader)
        vm.type("31")
        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.Unknown("pi_old", 3100))
        vm.onRetry()
        vm.onBackspace(); vm.onBackspace()
        vm.type("30") // the user changed the amount, then charged
        vm.onCharge()
        reader.nextOutcome.complete(ChargeOutcome.Unknown("pi_old", 3100)) // the old one, still unknown
        assertEquals(3000, vm.ui.value.outcomeAmountPence)

        reader.recheckAnswers += ChargeOutcome.NotCharged("The payment didn't go through.", "pi_old")
        vm.onCheckAgain()
        assertEquals(3100, vm.ui.value.outcomeAmountPence)
        val shown = resultContent(vm.ui.value.outcome!!, vm.ui.value.outcomeAmountPence)
        assertEquals("Payment didn't go through", shown.title)
        assertEquals("£31.00", shown.lines.first(), "the amount of the payment it is about, not the £30 in the form")
    }

    @Test fun `on start, the result about the last payment shows its amount`() {
        val reader = FakeCardReader().apply { inDoubt = ChargeRequest(3100, null, "Test payment") }
        val vm = vm(reader)
        vm.type("30") // typed while the check ran
        vm.onReadinessChanged(ready)
        reader.startCheckAnswer.complete(ChargeOutcome.NotCharged("The last payment didn't go through.", "pi_old", earlierAt = 1L))
        assertEquals("£31.00", resultContent(vm.ui.value.outcome!!, vm.ui.value.outcomeAmountPence).lines.first())
    }

    @Test fun `on start, the last payment is checked even before the reader can connect`() {
        val reader = FakeCardReader(connected = false).apply { inDoubt = ChargeRequest(6400, null, "Test payment") }
        val vm = vm(reader)
        vm.onReadinessChanged(ready.copy(bluetoothOn = false))
        assertEquals(1, reader.startChecks)
        assertEquals(0, reader.connectCalls)
    }
}
