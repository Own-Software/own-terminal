package uk.ownterminal.app.reader

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.stripe.stripeterminal.Terminal
import com.stripe.stripeterminal.external.callable.Callback
import com.stripe.stripeterminal.external.callable.Cancelable
import com.stripe.stripeterminal.external.callable.ConnectionTokenCallback
import com.stripe.stripeterminal.external.callable.ConnectionTokenProvider
import com.stripe.stripeterminal.external.callable.DiscoveryListener
import com.stripe.stripeterminal.external.callable.MobileReaderListener
import com.stripe.stripeterminal.external.callable.PaymentIntentCallback
import com.stripe.stripeterminal.external.callable.ReaderCallback
import com.stripe.stripeterminal.external.callable.TerminalListener
import com.stripe.stripeterminal.external.models.BatteryStatus
import com.stripe.stripeterminal.external.models.CaptureMethod
import com.stripe.stripeterminal.external.models.CollectPaymentIntentConfiguration
import com.stripe.stripeterminal.external.models.ConfirmPaymentIntentConfiguration
import com.stripe.stripeterminal.external.models.ConnectionConfiguration
import com.stripe.stripeterminal.external.models.ConnectionStatus
import com.stripe.stripeterminal.external.models.ConnectionTokenException
import com.stripe.stripeterminal.external.models.DeviceType
import com.stripe.stripeterminal.external.models.DisconnectReason
import com.stripe.stripeterminal.external.models.DiscoveryConfiguration
import com.stripe.stripeterminal.external.models.LocaleConfig
import com.stripe.stripeterminal.external.models.PaymentIntent
import com.stripe.stripeterminal.external.models.PaymentIntentParameters
import com.stripe.stripeterminal.external.models.PaymentIntentStatus
import com.stripe.stripeterminal.external.models.PaymentMethodType
import com.stripe.stripeterminal.external.models.PaymentStatus
import com.stripe.stripeterminal.external.models.Reader
import com.stripe.stripeterminal.external.models.ReaderDisplayMessage
import com.stripe.stripeterminal.external.models.ReaderInputOptions
import com.stripe.stripeterminal.external.models.ReaderSoftwareUpdate
import com.stripe.stripeterminal.external.models.SimulatedCard
import com.stripe.stripeterminal.external.models.SimulatedCardType
import com.stripe.stripeterminal.external.models.SimulatorConfiguration
import com.stripe.stripeterminal.external.models.TerminalErrorCode
import com.stripe.stripeterminal.external.models.TerminalException
import com.stripe.stripeterminal.log.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import uk.ownterminal.app.backend.BackendClient
import uk.ownterminal.app.diag.EventLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.math.roundToInt

private const val TAG = "CardReader"
private const val DISCOVERY_TIMEOUT_MS = 30_000L
private const val PREF_READER_SERIAL = "reader_serial"
private val SUPPORTED_READERS = setOf(DeviceType.WISEPAD_3, DeviceType.WISEPAD_3S)

/**
 * How long the customer may be kept waiting while the app asks Stripe what happened after a payment went wrong
 * (owner's limit: 20 seconds). If the phone's internet dropped mid-payment it often comes back within seconds.
 * After this the app gives up and tells the user to check the Stripe app.
 */
private const val CHECK_AFTER_FAILURE_BUDGET_MS = 20_000L

/** Before a retry and on "Check again": a shorter limit, since the user is waiting on a button. */
private const val CHECK_QUICK_BUDGET_MS = 10_000L

/** One question to Stripe every 5 s (tries at 0, 5, 10, 15 s); a question that hangs is given up after 5 s. */
private const val CHECK_INTERVAL_MS = 5_000L
internal const val CHECKING_PROMPT = "Checking with Stripe whether the payment went through…"
internal const val CHECKING_LAST_PROMPT = "Checking the last attempt with Stripe…"
internal const val CHECKING_PREVIOUS_PROMPT = "Checking the previous payment with Stripe…"
internal const val CHECKING_ON_START_PROMPT = "Checking the last payment with Stripe…"
internal const val LAST_NOT_THROUGH = "The last payment didn't go through."
private const val NOT_THROUGH = "The payment didn't go through. Check the card reader is on and nearby, and Bluetooth is on."

/**
 * [CardReader] backed by the Stripe Terminal SDK (6.0.0) and a Bluetooth reader (WisePad 3, or the simulator).
 *
 * Money-safety rules implemented here:
 * - "Retry payment" of the same amount/email reuses the same PaymentIntent, as Stripe recommends after a decline.
 *   "New payment" (another customer) settles the old one instead: cancelled if no money was taken, never blocking.
 * - The unfinished attempt is saved on the phone ([PendingStore]). If the app is closed while unsure about it, the
 *   next start shows what Stripe says about it first; it is never reused after a restart.
 * - The reader's or SDK's word is not final: every failure except "the card was never read" and Stripe's own
 *   decline is double-checked with Stripe, every 5 s for up to 20 s if Stripe can't be reached. Only then is the
 *   outcome [ChargeOutcome.Unknown]: the user is told to check the Stripe app, or can ask again ([recheck]).
 * - Before a retry, the kept attempt is checked with Stripe first; if it went through, nothing new is charged.
 * - Logs contain PaymentIntent ids and error codes only, never card data or secrets.
 */
class StripeCardReader(
    context: Context,
    private val backend: BackendClient,
    private val locationId: String,
    override val isSimulated: Boolean,
    private val pendingStore: PendingStore = PrefsPendingStore(context, backend.baseUrl),
) : CardReader {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("reader", Context.MODE_PRIVATE)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<ReaderState>(ReaderState.Disconnected())
    override val state: StateFlow<ReaderState> = _state.asStateFlow()

    private val progress = ChargeProgress()
    override val prompt: StateFlow<String?> = progress.prompt
    override val verifying: StateFlow<Boolean> = progress.verifying
    override val readerNote: StateFlow<String?> = progress.readerNote

    private val connectMutex = Mutex()
    private val chargeMutex = Mutex()

    @Volatile private var activeCollection: Cancelable? = null
    @Volatile private var cancelRequested = false
    @Volatile private var batteryPercent: Int? = null
    @Volatile private var lowBattery = false
    @Volatile private var loggedBattery: String? = null
    @Volatile private var simulatedCard = SimulatedTestCard.APPROVED

    /**
     * Why the last connection-token request failed ([TokenProblem.NONE] if it worked): our backend refusing (e.g. the
     * server being closed), this phone not enrolled, its clock wrong, or no internet. Decides the advice shown, since
     * "check the internet" is wrong for all but the last. Every token request updates it; the SDK asks whenever it
     * has no valid token, so it is current whenever a token problem is what's stopping the SDK.
     */
    @Volatile private var tokenProblem = TokenProblem.NONE

    /** The PaymentIntent of the last unfinished attempt, reused when the same charge is retried. */
    private data class Pending(
        val request: ChargeRequest,
        val intent: PaymentIntent,
        val state: AttemptState = AttemptState.IN_DOUBT,
        val startedAt: Long? = null,
        /** Saved by an earlier run of the app: never reused, and shown with its time. */
        val fromBeforeRestart: Boolean = false,
    )

    /** The unfinished attempt as saved, from memory or from the phone's storage. */
    private data class Attempt(val record: PendingRecord, val fromBeforeRestart: Boolean) {
        val id: String get() = record.paymentIntentId
        val amountPence: Long get() = record.request.amountPence

        /** For attempts from before a restart: when they were started (0 if not known). */
        val earlierAt: Long? get() = if (fromBeforeRestart) record.startedAt ?: 0L else null
    }

    /** Mirrored to [pendingStore], so the attempt survives the app being closed or killed. */
    @Volatile private var pending: Pending? = null
        set(value) {
            field = value
            val id = value?.intent?.id
            val secret = value?.intent?.clientSecret
            if (value != null && id != null && secret != null) {
                pendingStore.save(PendingRecord(value.request, id, secret, value.state, value.startedAt))
            } else {
                pendingStore.clear()
            }
        }

    // ---------------------------------------------------------------- SDK setup

    private val tokenProvider = object : ConnectionTokenProvider {
        override fun fetchConnectionToken(callback: ConnectionTokenCallback) {
            ioScope.launch {
                try {
                    val token = backend.fetchConnectionToken()
                    tokenProblem = TokenProblem.NONE
                    EventLog.i(TAG, "Connection token: OK")
                    callback.onSuccess(token)
                } catch (e: Exception) {
                    tokenProblem = TokenProblem.of(e)
                    EventLog.w(TAG, "Connection token request failed ($tokenProblem): ${e.message}")
                    callback.onFailure(ConnectionTokenException("Failed to fetch connection token", e))
                }
            }
        }
    }

    private val terminalListener = object : TerminalListener {
        override fun onConnectionStatusChange(status: ConnectionStatus) {
            EventLog.i(TAG, "Connection status: $status")
        }

        override fun onPaymentStatusChange(status: PaymentStatus) {
            EventLog.i(TAG, "Payment status: $status")
            progress.onPaymentStatus(status.name)
        }
    }

    /** Initialises the SDK on first use. Must only be called once location permission is granted. */
    @Synchronized
    private fun terminal(): Terminal {
        if (!Terminal.isInitialized()) {
            Terminal.init(
                appContext,
                LogLevel.WARNING,
                tokenProvider,
                terminalListener,
                null,
                LocaleConfig.CardLanguagePreferenceIfAvailable,
            )
            applySimulatedCard()
        }
        return Terminal.getInstance()
    }

    // ---------------------------------------------------------------- reader events

    private val readerListener = object : MobileReaderListener {
        override fun onStartInstallingUpdate(update: ReaderSoftwareUpdate, cancelable: Cancelable?) {
            EventLog.i(TAG, "Installing required reader update ${update.version}")
            _state.value = ReaderState.Updating(0f)
        }

        override fun onReportReaderSoftwareUpdateProgress(progress: Float) {
            _state.value = ReaderState.Updating(progress.coerceIn(0f, 1f))
        }

        override fun onFinishInstallingUpdate(update: ReaderSoftwareUpdate?, e: TerminalException?) {
            if (e != null) EventLog.w(TAG, "Reader update failed: ${e.errorCode}")
            else EventLog.i(TAG, "Reader update installed: ${update?.version}")
            if (_state.value is ReaderState.Updating) _state.value = ReaderState.Connecting
        }

        override fun onRequestReaderInput(options: ReaderInputOptions) {
            progress.onReaderInput(inputPrompt(options))
        }

        override fun onRequestReaderDisplayMessage(message: ReaderDisplayMessage) {
            EventLog.i(TAG, "Reader message: ${message.name}")
            progress.onReaderMessage(Messages.readerDisplay(message.name))
        }

        override fun onReportLowBatteryWarning() {
            EventLog.w(TAG, "Reader low battery warning")
            lowBattery = true
            refreshConnected()
        }

        override fun onBatteryLevelUpdate(batteryLevel: Float, batteryStatus: BatteryStatus, isCharging: Boolean) {
            batteryPercent = (batteryLevel * 100).roundToInt()
            lowBattery = batteryStatus == BatteryStatus.LOW || batteryStatus == BatteryStatus.CRITICAL
            // Reported every few minutes; log only when the 10% step, status or charging changes.
            val summary = "${(batteryPercent ?: 0) / 10} $batteryStatus $isCharging"
            if (summary != loggedBattery) {
                loggedBattery = summary
                EventLog.i(TAG, "Reader battery: $batteryPercent% $batteryStatus${if (isCharging) ", charging" else ""}")
            }
            refreshConnected()
        }

        override fun onDisconnect(reason: DisconnectReason) {
            EventLog.i(TAG, "Reader disconnected: $reason")
            _state.value = ReaderState.Disconnected(Messages.disconnectReason(reason.name))
        }

        override fun onReaderReconnectStarted(reader: Reader, cancelReconnect: Cancelable, reason: DisconnectReason) {
            EventLog.i(TAG, "Reader reconnecting after: $reason")
            _state.value = ReaderState.Reconnecting
        }

        override fun onReaderReconnectSucceeded(reader: Reader) {
            EventLog.i(TAG, "Reader reconnected: ${reader.serialNumber}")
            setConnected(reader)
        }

        override fun onReaderReconnectFailed(reader: Reader) {
            EventLog.w(TAG, "Reader reconnect failed: ${reader.serialNumber}")
            _state.value = ReaderState.Disconnected(Messages.disconnectReason("UNKNOWN"))
        }
    }

    // ---------------------------------------------------------------- connect

    override suspend fun connect() = connectMutex.withLock {
        val now = _state.value
        if (now is ReaderState.Connected || now is ReaderState.Reconnecting) return@withLock
        EventLog.i(TAG, "Connect requested")
        if (locationId.isBlank()) {
            _state.value = ReaderState.Disconnected("This app isn't set up yet (Stripe location missing).")
            return@withLock
        }
        if (!hasRequiredPermissions()) {
            EventLog.w(TAG, "Connect stopped: Bluetooth/location permission missing")
            _state.value = ReaderState.Disconnected(connectProblem(TerminalErrorCode.BLUETOOTH_PERMISSION_DENIED))
            return@withLock
        }
        try {
            val t = terminal()
            t.connectedReader?.let {
                EventLog.i(TAG, "Already connected: ${it.serialNumber}")
                setConnected(it)
                return@withLock
            }

            _state.value = ReaderState.Searching
            val found = discover(t)
            if (found == null) {
                EventLog.w(TAG, "No reader found within ${DISCOVERY_TIMEOUT_MS / 1000} s")
                _state.value = ReaderState.Disconnected(
                    "No card reader found. Make sure it is switched on and close to the phone, then tap Connect."
                )
                return@withLock
            }

            _state.value = ReaderState.Connecting
            EventLog.i(TAG, "Connecting to ${found.deviceType}/${found.serialNumber}")
            val reader = connectTo(t, found)
            EventLog.i(
                TAG,
                "Connected: ${reader.deviceType}/${reader.serialNumber}, software ${reader.softwareVersion}, " +
                    "battery ${reader.batteryLevel?.let { (it * 100).roundToInt() }}%",
            )
            reader.serialNumber?.let { serial -> prefs.edit { putString(PREF_READER_SERIAL, serial) } }
            setConnected(reader)
        } catch (e: TerminalException) {
            EventLog.w(TAG, "Connect failed: ${e.errorCode}: ${e.errorMessage}")
            _state.value = ReaderState.Disconnected(connectProblem(e.errorCode))
        } catch (e: SecurityException) {
            EventLog.w(TAG, "Connect failed: permission revoked")
            _state.value = ReaderState.Disconnected(connectProblem(TerminalErrorCode.BLUETOOTH_PERMISSION_DENIED))
        }
    }

    /** Same list the Activity requests. Checked here too, because permissions can be revoked at any time. */
    private fun hasRequiredPermissions(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed.all { ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED }
    }

    /** Scans until a reader shows up (preferring the one used last time), then stops scanning. */
    private suspend fun discover(t: Terminal): Reader? {
        val preferredSerial = prefs.getString(PREF_READER_SERIAL, null)
        var scan: Cancelable? = null
        val reader = withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                scan = try {
                    t.discoverReaders(
                        DiscoveryConfiguration.BluetoothDiscoveryConfiguration(timeout = 0, isSimulated = isSimulated),
                        object : DiscoveryListener {
                            override fun onUpdateDiscoveredReaders(readers: List<Reader>) {
                                EventLog.i(TAG, "Discovered: ${readers.map { "${it.deviceType}/${it.serialNumber}" }}")
                                // Only ever use a WisePad 3. The simulator also offers other models (e.g. a US-only
                                // Chipper 2X that Stripe rejects for a UK location), and in real life we must not
                                // grab some other nearby reader.
                                val usable = readers.filter { it.deviceType in SUPPORTED_READERS }
                                if (usable.isEmpty()) return
                                val pick = usable.firstOrNull { it.serialNumber == preferredSerial } ?: usable.first()
                                if (done.compareAndSet(false, true)) cont.resume(pick)
                            }
                        },
                        object : Callback {
                            override fun onSuccess() {
                                if (done.compareAndSet(false, true)) cont.resume(null)
                            }
    
                            override fun onFailure(e: TerminalException) {
                                if (done.compareAndSet(false, true)) cont.resumeWithException(e)
                            }
                        },
                    )
                } catch (e: SecurityException) {
                    if (done.compareAndSet(false, true)) cont.resumeWithException(e)
                    null
                }
            }
        }
        scan?.let { stopQuietly(it) }
        return reader
    }

    /** Not cancellable on purpose: a required reader update must not be interrupted. */
    private suspend fun connectTo(t: Terminal, reader: Reader): Reader = suspendCoroutine { cont ->
        val once = Once(cont)
        val config = ConnectionConfiguration.BluetoothConnectionConfiguration(
            locationId,
            true, // autoReconnectOnUnexpectedDisconnect
            readerListener,
        )
        t.connectReader(reader, config, object : ReaderCallback {
            override fun onSuccess(reader: Reader) = once.resume(reader)
            override fun onFailure(e: TerminalException) = once.fail(e)
        })
    }

    private suspend fun stopQuietly(c: Cancelable) {
        if (c.isCompleted) return
        withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                c.cancel(object : Callback {
                    override fun onSuccess() {
                        if (done.compareAndSet(false, true)) cont.resume(Unit)
                    }

                    override fun onFailure(e: TerminalException) {
                        if (done.compareAndSet(false, true)) cont.resume(Unit)
                    }
                })
            }
        }
    }

    private fun setConnected(reader: Reader) {
        reader.batteryLevel?.let { batteryPercent = (it * 100).roundToInt() }
        _state.value = ReaderState.Connected(
            name = if (reader.isSimulated) "Simulated reader" else "Card reader ${reader.serialNumber.orEmpty()}".trim(),
            batteryPercent = batteryPercent,
            lowBattery = lowBattery,
            simulated = reader.isSimulated,
        )
    }

    private fun refreshConnected() {
        val s = _state.value
        if (s is ReaderState.Connected) _state.value = s.copy(batteryPercent = batteryPercent, lowBattery = lowBattery)
    }

    // ---------------------------------------------------------------- charge

    override suspend fun charge(request: ChargeRequest): ChargeOutcome = chargeMutex.withLock {
        EventLog.i(TAG, "Charge started: ${request.amountPence}p, receipt=${if (request.receiptEmail != null) "yes" else "no"}")
        chargeLocked(request).also { EventLog.i(TAG, "Charge result: ${describe(it)}") }
    }

    private suspend fun chargeLocked(request: ChargeRequest): ChargeOutcome {
        progress.reset()
        cancelRequested = false
        return try {
            if (!Terminal.isInitialized() || Terminal.getInstance().connectedReader == null) {
                return ChargeOutcome.NotCharged(
                    "The card reader isn't connected. Go to the reader screen and tap Connect.", null,
                )
            }
            val t = Terminal.getInstance()

            checkEarlierAttempt(t, request)?.let { return it }
            // Stripe just confirmed the kept attempt took no money. Reused only for a retry of the same charge in this
            // run of the app; otherwise cancelled, so it can never be completed later.
            val reuse = pending?.takeIf {
                it.request == request && it.state != AttemptState.ABANDONED && !it.fromBeforeRestart
            }?.intent
            if (reuse == null) pending?.let { cancelIntentQuietly(t, it.intent) }
            val intent = reuse ?: try {
                createIntent(t, request)
            } catch (e: TerminalException) {
                EventLog.w(TAG, "Create PaymentIntent failed: ${e.errorCode}")
                pending = null
                return ChargeOutcome.NotCharged(
                    "Couldn't start the payment. Check the phone's internet connection and try again.", null,
                )
            }
            // Cancel tapped while the payment was being set up, before the reader started waiting: saved as not taken.
            val cancelledDuringSetup = cancelRequested
            pending = Pending(request, intent, AttemptPolicy.stateAfterSetup(cancelledDuringSetup), System.currentTimeMillis())
            if (cancelledDuringSetup) {
                cancelIntentQuietly(t, intent)
                return ChargeOutcome.Cancelled
            }
            EventLog.i(TAG, "Processing PaymentIntent ${intent.id} (reused=${reuse != null})")

            val result = try {
                process(t, intent)
            } catch (e: TerminalException) {
                return classifyFailure(t, e, request)
            }
            outcomeFor(t, result, request)
        } finally {
            activeCollection = null
            progress.reset()
        }
    }

    override fun cancelCharge() {
        cancelRequested = true
        activeCollection?.let { cancelCollection(it) }
    }

    private fun cancelCollection(c: Cancelable) {
        if (c.isCompleted) return
        c.cancel(object : Callback {
            override fun onSuccess() {
                EventLog.i(TAG, "Collection cancelled")
            }
            override fun onFailure(e: TerminalException) {
                EventLog.w(TAG, "Cancel failed: ${e.errorCode}")
            }
        })
    }

    private suspend fun createIntent(t: Terminal, request: ChargeRequest): PaymentIntent {
        val params = PaymentIntentParameters.Builder(
            request.amountPence,
            "gbp",
            CaptureMethod.AutomaticAsync,
            listOf(PaymentMethodType.CARD_PRESENT),
        )
            .setDescription(request.description)
            .apply { request.receiptEmail?.let { setReceiptEmail(it) } }
            .build()
        return suspendCoroutine { cont ->
            val once = Once(cont)
            t.createPaymentIntent(params, object : PaymentIntentCallback {
                override fun onSuccess(paymentIntent: PaymentIntent) = once.resume(paymentIntent)
                override fun onFailure(e: TerminalException) = once.fail(e)
            })
        }
    }

    /** Collect the card and confirm. Not coroutine-cancellable: cancellation goes through [cancelCharge]. */
    private suspend fun process(t: Terminal, intent: PaymentIntent): PaymentIntent = suspendCoroutine { cont ->
        val once = Once(cont)
        progress.processingStarted()
        val collection = t.processPaymentIntent(
            intent,
            CollectPaymentIntentConfiguration.Builder().build(),
            ConfirmPaymentIntentConfiguration.Builder().build(),
            object : PaymentIntentCallback {
                override fun onSuccess(paymentIntent: PaymentIntent) {
                    progress.processingEnded()
                    once.resume(paymentIntent)
                }
                override fun onFailure(e: TerminalException) {
                    progress.processingEnded()
                    once.fail(e)
                }
            },
        )
        activeCollection = collection
        // Closes the race where Cancel was tapped just before activeCollection was set.
        if (cancelRequested) cancelCollection(collection)
    }

    private fun approved(pi: PaymentIntent, request: ChargeRequest, earlierAt: Long? = null): ChargeOutcome {
        pending = null
        return ChargeOutcome.Approved(pi.amount, pi.id, request.receiptEmail, earlierAt)
    }

    /** During a charge: the attempt's PaymentIntent changed (as the SDK or Stripe returned it). */
    private fun keep(intent: PaymentIntent, state: AttemptState = AttemptState.IN_DOUBT) {
        pending?.let { pending = it.copy(intent = intent, state = state) }
    }

    private suspend fun outcomeFor(t: Terminal, pi: PaymentIntent, request: ChargeRequest): ChargeOutcome {
        EventLog.i(TAG, "PaymentIntent ${pi.id} finished with status ${pi.status}")
        if (pi.status == PaymentIntentStatus.SUCCEEDED) return approved(pi, request)
        // Not expected with automatic capture (e.g. still PROCESSING). Ask Stripe until it settles.
        keep(pi)
        val attempt = currentAttempt()
            ?: return ChargeOutcome.Unknown(pi.id, request.amountPence, UnknownCause.STILL_PROCESSING)
        val fresh = askStripe(t, attempt.record.clientSecret, pi.id, CHECK_AFTER_FAILURE_BUDGET_MS)
        return settle(t, fresh, attempt, notTaken = ChargeOutcome.NotCharged(NOT_THROUGH, pi.id))
    }

    private suspend fun classifyFailure(t: Terminal, e: TerminalException, request: ChargeRequest): ChargeOutcome {
        val updated = e.paymentIntent
        val pi = updated ?: pending?.intent
        val code = e.errorCode.name
        EventLog.w(
            TAG,
            "Payment failed: code=$code, paymentIntent=${pi?.id}, status=${updated?.status}, " +
                "declineCode=${e.apiError?.declineCode}",
        )
        if (updated?.status == PaymentIntentStatus.SUCCEEDED) return approved(updated, request)
        if (updated != null) keep(updated)

        // The SDK also reports CANCELED when the reader link drops (e.g. phone Bluetooth turned off mid-payment),
        // so only trust it when someone actually cancelled. Anything else is checked with Stripe below.
        if (FailurePolicy.isGenuineCancel(code, cancelRequested)) {
            pending?.let {
                pending = it.copy(state = AttemptState.NOT_TAKEN) // kept only if the cancel below fails
                cancelIntentQuietly(t, it.intent)
            }
            return ChargeOutcome.Cancelled
        }

        // What to tell the user if Stripe confirms no money was taken.
        val notTaken = when (e.errorCode) {
            TerminalErrorCode.DECLINED_BY_STRIPE_API, TerminalErrorCode.DECLINED_BY_READER ->
                ChargeOutcome.Declined(Messages.declineReason(e.apiError?.declineCode), pi?.id)
            TerminalErrorCode.CARD_READ_TIMED_OUT -> ChargeOutcome.NotCharged("No card was presented in time.", pi?.id)
            TerminalErrorCode.CARD_REMOVED -> ChargeOutcome.NotCharged("The card was removed too early.", pi?.id)
            TerminalErrorCode.CARD_INSERT_NOT_READ, TerminalErrorCode.CARD_SWIPE_NOT_READ ->
                ChargeOutcome.NotCharged("The card couldn't be read.", pi?.id)
            else -> ChargeOutcome.NotCharged(NOT_THROUGH, pi?.id)
        }
        // The card was never read, or Stripe itself declined it: nothing can have been taken, so don't keep the
        // customer waiting on a check that can't change the answer.
        if (!FailurePolicy.needsStripeCheck(code, updated?.status?.name)) {
            pending?.let { pending = it.copy(state = AttemptState.NOT_TAKEN) }
            return notTaken
        }

        // Everything else: the reader may show a failure while Stripe approved the payment, or the
        // phone may have lost the answer. Stripe has the final word.
        val attempt = currentAttempt()
            ?: return ChargeOutcome.NotCharged("Something went wrong before the card was charged.", null)
        val fresh = askStripe(t, attempt.record.clientSecret, attempt.id, CHECK_AFTER_FAILURE_BUDGET_MS)
        return settle(t, fresh, attempt, notTaken)
    }

    /**
     * Turns Stripe's answer about [a] into what the user sees. [notTaken] is shown when Stripe says no money was
     * taken.
     */
    private fun settle(
        t: Terminal,
        fresh: PaymentIntent?,
        a: Attempt,
        notTaken: ChargeOutcome,
    ): ChargeOutcome = when (FailurePolicy.verdict(fresh?.status?.name)) {
        StripeVerdict.TAKEN -> approved(fresh!!, a.record.request, a.earlierAt)
        StripeVerdict.NOT_TAKEN -> {
            if (a.fromBeforeRestart) {
                // Not reused after a restart: the user starts a new payment.
                adopt(a, fresh!!, AttemptState.ABANDONED)
                cancelIntentQuietly(t, fresh)
            } else {
                adopt(a, fresh!!, AttemptState.NOT_TAKEN) // "Retry payment" reuses it
            }
            notTaken
        }
        StripeVerdict.CANCELLED -> {
            pending = null
            ChargeOutcome.NotCharged("The payment was cancelled.", a.id, a.earlierAt)
        }
        // Keep the attempt: "Check again" and "Retry payment" ask Stripe about it before charging anything.
        StripeVerdict.UNKNOWN -> {
            if (fresh != null) adopt(a, fresh, AttemptState.IN_DOUBT)
            ChargeOutcome.Unknown(a.id, a.amountPence, causeOf(fresh), earlierAt = a.earlierAt)
        }
    }

    /**
     * Asks Stripe for the PaymentIntent every [CHECK_INTERVAL_MS] until its status settles the question or [budgetMs]
     * runs out. Returns the last PaymentIntent Stripe sent (possibly still unsettled), or null if Stripe never answered.
     */
    private suspend fun askStripe(
        t: Terminal,
        clientSecret: String,
        id: String?,
        budgetMs: Long,
        prompt: String = CHECKING_PROMPT,
    ): PaymentIntent? {
        progress.checking(prompt)
        var last: PaymentIntent? = null
        try {
            withTimeoutOrNull(budgetMs) {
                var tries = 0
                while (true) {
                    tries++
                    val started = System.nanoTime()
                    val fresh = withTimeoutOrNull(CHECK_INTERVAL_MS) {
                        try {
                            retrieve(t, clientSecret)
                        } catch (e: TerminalException) {
                            EventLog.w(TAG, "Retrieve PaymentIntent $id failed: ${e.errorCode}")
                            null
                        }
                    }
                    EventLog.i(TAG, "Checked PaymentIntent $id with Stripe (try $tries): status=${fresh?.status}")
                    if (fresh != null) {
                        last = fresh
                        if (FailurePolicy.verdict(fresh.status?.name) != StripeVerdict.UNKNOWN) return@withTimeoutOrNull
                    }
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000
                    if (elapsedMs < CHECK_INTERVAL_MS) delay(CHECK_INTERVAL_MS - elapsedMs)
                }
            }
            return last
        } finally {
            progress.checkDone()
        }
    }

    /** Why Stripe couldn't settle it: [fresh] is Stripe's last answer, null if none came. */
    private fun causeOf(fresh: PaymentIntent?): UnknownCause = when {
        fresh != null -> UnknownCause.STILL_PROCESSING
        else -> when (tokenProblem) {
            TokenProblem.SERVER_REFUSED -> UnknownCause.SERVER_PROBLEM
            TokenProblem.NOT_ENROLLED -> UnknownCause.NOT_ENROLLED
            TokenProblem.CLOCK_WRONG -> UnknownCause.CLOCK_WRONG
            TokenProblem.UNREACHABLE, TokenProblem.NONE -> UnknownCause.NO_ANSWER
        }
    }

    /** The unfinished attempt: from memory, or from the phone's storage if the app was closed since. */
    private fun currentAttempt(): Attempt? {
        val p = pending
        if (p != null) {
            val id = p.intent.id ?: return null
            val secret = p.intent.clientSecret ?: return null
            return Attempt(PendingRecord(p.request, id, secret, p.state, p.startedAt), p.fromBeforeRestart)
        }
        // Only on the phone's storage, not in memory: saved by an earlier run of the app.
        return pendingStore.load()?.let { Attempt(it, fromBeforeRestart = true) }
    }

    /** Keeps [a] as the unfinished attempt with Stripe's latest copy of its PaymentIntent. */
    private fun adopt(a: Attempt, fresh: PaymentIntent, state: AttemptState) {
        pending = Pending(a.record.request, fresh, state, a.record.startedAt, a.fromBeforeRestart)
    }

    /** Saves that the user moved on from [a], so a restart doesn't show it as in doubt. */
    private fun markAbandoned(a: Attempt): Attempt {
        val p = pending
        if (p != null && p.intent.id == a.id) {
            pending = p.copy(state = AttemptState.ABANDONED)
        } else {
            pendingStore.save(a.record.copy(state = AttemptState.ABANDONED))
        }
        return a.copy(record = a.record.copy(state = AttemptState.ABANDONED))
    }

    /**
     * The user moved on from [a] (abandoned): asks Stripe about it and cancels it if no money was taken. Returns
     * Stripe's verdict. Never blocks anything: an attempt Stripe can't settle stays saved until the next charge.
     */
    private suspend fun settleAbandoned(t: Terminal, a: Attempt, budgetMs: Long, prompt: String): StripeVerdict {
        val fresh = askStripe(t, a.record.clientSecret, a.id, budgetMs, prompt)
        val verdict = FailurePolicy.verdict(fresh?.status?.name)
        EventLog.i(TAG, "Previous PaymentIntent ${a.id} (user moved on): status=${fresh?.status}")
        when (verdict) {
            StripeVerdict.TAKEN, StripeVerdict.CANCELLED -> pending = null
            StripeVerdict.NOT_TAKEN -> {
                adopt(a, fresh!!, AttemptState.ABANDONED) // forgotten once Stripe confirms the cancel
                cancelIntentQuietly(t, fresh)
            }
            StripeVerdict.UNKNOWN -> if (fresh != null) adopt(a, fresh, AttemptState.ABANDONED)
        }
        return verdict
    }

    /**
     * Before any new charge, ask Stripe what became of the last unfinished attempt (from this run, or saved before
     * the app was closed), so a retry can never charge twice or create a second PaymentIntent next to one that may
     * still be charged. Returns an outcome to show instead of charging, or null to carry on (with [pending] set when
     * the attempt can still be used or cancelled).
     *
     * If the user moved on to a new payment ([AttemptState.ABANDONED]), the old attempt never blocks the charge: it
     * gets one more question to Stripe (cancelled if no money was taken) and is then forgotten.
     */
    private suspend fun checkEarlierAttempt(t: Terminal, request: ChargeRequest): ChargeOutcome? {
        val attempt = currentAttempt() ?: return null
        if (attempt.record.state == AttemptState.ABANDONED) {
            val verdict = settleAbandoned(t, attempt, CHECK_INTERVAL_MS, CHECKING_PREVIOUS_PROMPT)
            if (verdict == StripeVerdict.UNKNOWN) EventLog.w(TAG, "Forgetting PaymentIntent ${attempt.id}: status unknown")
            pending = null // a cancel still in flight is not affected
            return null
        }
        val fresh = askStripe(t, attempt.record.clientSecret, attempt.id, CHECK_QUICK_BUDGET_MS, CHECKING_LAST_PROMPT)
        EventLog.i(TAG, "Earlier PaymentIntent ${attempt.id}: status=${fresh?.status}")
        if (fresh == null) {
            if (!AttemptPolicy.mayHaveTakenMoney(attempt.record.state)) {
                // Known to have taken no money; nothing can be charged without Stripe anyway.
                val reference = AttemptPolicy.referenceForUnreachedRetry(attempt.id, attempt.amountPence, request.amountPence)
                return ChargeOutcome.NotCharged(Messages.unknownHint(causeOf(null)), reference)
            }
            return ChargeOutcome.Unknown(attempt.id, attempt.amountPence, causeOf(null), earlierAt = attempt.earlierAt)
        }
        return when (ResumePolicy.decide(fresh.status?.name)) {
            ResumeAction.REUSE -> {
                adopt(attempt, fresh, attempt.record.state) // reused if this charge matches, otherwise cancelled
                null
            }
            ResumeAction.START_NEW -> {
                pending = null
                null
            }
            ResumeAction.ALREADY_SUCCEEDED -> {
                pending = null
                ChargeOutcome.EarlierPaymentWentThrough(fresh.amount, attempt.id)
            }
            ResumeAction.CHECK -> {
                adopt(attempt, fresh, AttemptState.IN_DOUBT)
                ChargeOutcome.Unknown(attempt.id, attempt.amountPence, UnknownCause.STILL_PROCESSING, attempt.earlierAt)
            }
        }
    }

    override suspend fun recheck(unknown: ChargeOutcome.Unknown): ChargeOutcome {
        // A charge in progress owns the attempt; the UI only offers this on the result screen anyway.
        if (!chargeMutex.tryLock()) return unknown
        try {
            val attempt = currentAttempt()?.takeIf { it.id == unknown.paymentIntentId } ?: return unknown
            // Set the SDK up if it isn't yet (it may have failed to start when the app opened).
            val t = try {
                terminal()
            } catch (e: Exception) {
                EventLog.w(TAG, "Check again: couldn't set up the SDK: ${e.message}")
                return unknown.copy(cause = UnknownCause.APP_PROBLEM)
            }
            val fresh = askStripe(t, attempt.record.clientSecret, attempt.id, CHECK_QUICK_BUDGET_MS)
            return settle(
                t, fresh, attempt,
                notTaken = ChargeOutcome.NotCharged("The payment didn't go through.", attempt.id, attempt.earlierAt),
            ).also { EventLog.i(TAG, "Check again: ${describe(it)}") }
        } finally {
            progress.reset()
            chargeMutex.unlock()
        }
    }

    override suspend fun startNewPayment(): PreviousPayment? = chargeMutex.withLock {
        val found = currentAttempt() ?: return@withLock null
        val attempt = markAbandoned(found)
        EventLog.i(TAG, "New payment: moving on from PaymentIntent ${attempt.id}")
        try {
            if (!Terminal.isInitialized()) return@withLock PreviousPayment(attempt.amountPence, StripeVerdict.UNKNOWN)
            val verdict = settleAbandoned(Terminal.getInstance(), attempt, CHECK_QUICK_BUDGET_MS, CHECKING_PREVIOUS_PROMPT)
            PreviousPayment(attempt.amountPence, verdict)
        } finally {
            progress.reset()
        }
    }

    override fun attemptInDoubt(): ChargeRequest? =
        currentAttempt()?.record?.takeIf { AttemptPolicy.mayHaveTakenMoney(it.state) }?.request

    override suspend fun checkLastAttemptOnStart(): ChargeOutcome? = chargeMutex.withLock {
        val found = currentAttempt() ?: return@withLock null
        val attempt = found.copy(fromBeforeRestart = true)
        pending?.let { pending = it.copy(fromBeforeRestart = true) }
        try {
            val t = try {
                terminal()
            } catch (e: Exception) {
                EventLog.w(TAG, "App start: couldn't set up the SDK to check ${attempt.id}: ${e.message}")
                return@withLock if (!AttemptPolicy.mayHaveTakenMoney(attempt.record.state)) null
                else ChargeOutcome.Unknown(attempt.id, attempt.amountPence, UnknownCause.APP_PROBLEM, attempt.earlierAt)
            }
            if (!AttemptPolicy.mayHaveTakenMoney(attempt.record.state)) {
                // A known decline, or one the user moved on from: settle it quietly, show nothing.
                settleAbandoned(t, markAbandoned(attempt), CHECK_INTERVAL_MS, CHECKING_PREVIOUS_PROMPT)
                return@withLock null
            }
            EventLog.i(TAG, "App start: last PaymentIntent ${attempt.id} was in doubt; checking with Stripe")
            val fresh = askStripe(t, attempt.record.clientSecret, attempt.id, CHECK_QUICK_BUDGET_MS, CHECKING_ON_START_PROMPT)
            settle(
                t, fresh, attempt,
                notTaken = ChargeOutcome.NotCharged(LAST_NOT_THROUGH, attempt.id, attempt.earlierAt),
            ).also { EventLog.i(TAG, "App start: ${describe(it)}") }
        } finally {
            progress.reset()
        }
    }

    private suspend fun retrieve(t: Terminal, clientSecret: String): PaymentIntent = suspendCancellableCoroutine { cont ->
        val done = AtomicBoolean(false)
        t.retrievePaymentIntent(clientSecret, object : PaymentIntentCallback {
            override fun onSuccess(paymentIntent: PaymentIntent) {
                if (done.compareAndSet(false, true)) cont.resume(paymentIntent)
            }

            override fun onFailure(e: TerminalException) {
                if (done.compareAndSet(false, true)) cont.resumeWithException(e)
            }
        })
    }

    /**
     * Best effort, so abandoned attempts show as "Canceled" rather than "Incomplete" in the Dashboard.
     * The pending attempt is forgotten only once Stripe confirms the cancel; if it fails (e.g. reader gone), a retry
     * of the same charge still reuses it instead of creating a second PaymentIntent.
     */
    private fun cancelIntentQuietly(t: Terminal, intent: PaymentIntent) {
        t.cancelPaymentIntent(intent, object : PaymentIntentCallback {
            override fun onSuccess(paymentIntent: PaymentIntent) {
                EventLog.i(TAG, "Cancelled PaymentIntent ${paymentIntent.id}")
                synchronized(this@StripeCardReader) {
                    if (pending?.intent?.id == intent.id) pending = null
                }
            }
            override fun onFailure(e: TerminalException) {
                EventLog.w(TAG, "Cancel PaymentIntent ${intent.id} failed: ${e.errorCode}")
            }
        })
    }

    // ---------------------------------------------------------------- simulator

    override fun setSimulatedCard(card: SimulatedTestCard) {
        simulatedCard = card
        applySimulatedCard()
    }

    private fun applySimulatedCard() {
        if (!isSimulated || !Terminal.isInitialized()) return
        val type = when (simulatedCard) {
            SimulatedTestCard.APPROVED -> SimulatedCardType.VISA
            SimulatedTestCard.DECLINED -> SimulatedCardType.CHARGE_DECLINED
            SimulatedTestCard.INSUFFICIENT_FUNDS -> SimulatedCardType.CHARGE_DECLINED_INSUFFICIENT_FUNDS
            SimulatedTestCard.EXPIRED -> SimulatedCardType.CHARGE_DECLINED_EXPIRED_CARD
        }
        Terminal.getInstance().simulatorConfiguration = SimulatorConfiguration(simulatedCard = SimulatedCard(type))
    }

    // ---------------------------------------------------------------- helpers

    /** An outcome for the event log: kind, amount and PaymentIntent id, never the receipt email. */
    private fun describe(o: ChargeOutcome): String = when (o) {
        is ChargeOutcome.Approved -> "approved ${o.amountPence}p ${o.paymentIntentId}"
        is ChargeOutcome.Declined -> "declined ${o.paymentIntentId} (${o.reason})"
        is ChargeOutcome.NotCharged -> "not charged ${o.paymentIntentId} (${o.reason})"
        ChargeOutcome.Cancelled -> "cancelled"
        is ChargeOutcome.Unknown -> "UNKNOWN ${o.paymentIntentId} (${o.cause})"
        is ChargeOutcome.EarlierPaymentWentThrough -> "earlier attempt went through ${o.amountPence}p ${o.paymentIntentId}"
    }

    private fun inputPrompt(options: ReaderInputOptions): String {
        val o = options.options.map { it.name }.toSet()
        return when {
            "TAP" in o && "INSERT" in o -> "Tap, insert or swipe the card on the reader"
            "INSERT" in o -> "Insert the card into the reader"
            "TAP" in o -> "Tap the card on the reader"
            else -> "Present the card to the reader"
        }
    }

    private fun connectProblem(code: TerminalErrorCode): String = when (code) {
        TerminalErrorCode.BLUETOOTH_PERMISSION_DENIED ->
            "This app needs permission to use Bluetooth. Tap Allow on the reader screen."
        TerminalErrorCode.LOCATION_SERVICES_DISABLED -> "Turn on Location on this phone, then tap Connect."
        TerminalErrorCode.BLUETOOTH_ERROR, TerminalErrorCode.BLUETOOTH_DISCONNECTED ->
            "Bluetooth problem. Check Bluetooth is on, then tap Connect."
        TerminalErrorCode.BLUETOOTH_SCAN_TIMED_OUT ->
            "No card reader found. Make sure it is switched on and close to the phone, then tap Connect."
        TerminalErrorCode.READER_SOFTWARE_UPDATE_FAILED_BATTERY_LOW, TerminalErrorCode.READER_BATTERY_CRITICALLY_LOW ->
            "The card reader needs charging before it can update. Charge it to at least half, then tap Connect."
        TerminalErrorCode.READER_SOFTWARE_UPDATE_FAILED,
        TerminalErrorCode.READER_SOFTWARE_UPDATE_FAILED_INTERRUPTED,
        TerminalErrorCode.READER_SOFTWARE_UPDATE_FAILED_READER_ERROR,
        TerminalErrorCode.READER_SOFTWARE_UPDATE_FAILED_SERVER_ERROR ->
            "The card reader update didn't finish. Keep it switched on and close by, then tap Connect to try again."
        TerminalErrorCode.READER_CONNECTED_TO_ANOTHER_DEVICE ->
            "The card reader is connected to another phone. Disconnect it there, then tap Connect."
        // Our backend refused, the phone isn't enrolled, or its clock is wrong: checking the internet won't help.
        TerminalErrorCode.CONNECTION_TOKEN_PROVIDER_ERROR -> Messages.tokenProblem(tokenProblem)
        TerminalErrorCode.STRIPE_API_CONNECTION_ERROR, TerminalErrorCode.REQUEST_TIMED_OUT -> Messages.PAYMENT_SERVER_UNREACHABLE
        else -> "Couldn't connect to the card reader. Tap Connect to try again."
    }

    /** Resumes a continuation at most once, whatever thread the SDK calls back on. */
    private class Once<T>(private val cont: Continuation<T>) {
        private val done = AtomicBoolean(false)
        fun resume(value: T) {
            if (done.compareAndSet(false, true)) cont.resume(value)
        }

        fun fail(e: Throwable) {
            if (done.compareAndSet(false, true)) cont.resumeWithException(e)
        }
    }
}
