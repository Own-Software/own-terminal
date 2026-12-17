package uk.ownterminal.app

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import com.stripe.stripeterminal.TerminalApplicationDelegate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import uk.ownterminal.app.auth.DeviceKey
import uk.ownterminal.app.auth.GoogleTokenClient
import uk.ownterminal.app.auth.IdTokenProvider
import uk.ownterminal.app.backend.BackendClient
import uk.ownterminal.app.diag.EventLog
import uk.ownterminal.app.reader.CardReader
import uk.ownterminal.app.reader.StripeCardReader

class OwnTerminalApp : Application() {
    /** This build's device key: the phone signs in to the backend with it (Workload Identity Federation). */
    val deviceKey: DeviceKey by lazy { DeviceKey(this, BuildConfig.AUTH_TARGET, BuildConfig.VERSION_NAME) }

    /** The phone's Google ID token for the backend: memory only, renewed when < 5 min are left. */
    private val idTokens: IdTokenProvider by lazy {
        IdTokenProvider.forDevice(
            key = deviceKey,
            client = GoogleTokenClient(BuildConfig.AUTH_PROVIDER, BuildConfig.AUTH_INVOKER_SA),
            issuer = BuildConfig.AUTH_ISSUER,
            provider = BuildConfig.AUTH_PROVIDER,
            audience = BuildConfig.AUTH_AUDIENCE,
            configured = listOf(
                BuildConfig.AUTH_ISSUER, BuildConfig.AUTH_PROVIDER, BuildConfig.AUTH_INVOKER_SA, BuildConfig.AUTH_AUDIENCE,
            ).none { it.isBlank() },
            log = { EventLog.i(AUTH_TAG, it) },
        )
    }

    val backend: BackendClient by lazy {
        BackendClient(BuildConfig.BACKEND_URL, idTokens, log = { EventLog.i(AUTH_TAG, it) })
    }

    /** One reader connection for the whole app process. Terminal.init happens lazily inside, after permissions. */
    val cardReader: CardReader by lazy {
        StripeCardReader(this, backend, BuildConfig.STRIPE_LOCATION_ID, BuildConfig.USE_SIMULATED_READER)
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        TerminalApplicationDelegate.onCreate(this)
        EventLog.init(this)
        EventLog.i(
            TAG,
            "App started: version ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, " +
                "Android ${Build.VERSION.RELEASE}, reader=${if (BuildConfig.USE_SIMULATED_READER) "simulated" else "physical"}",
        )
        watchBluetooth()
        prepareDeviceKey()
    }

    /**
     * Creates the device key on first start and (re)writes its enrol file for `infra/mode.sh enrol`. Never fails the
     * app: without a usable key the reader screen says the phone isn't set up (the token request fails).
     */
    private fun prepareDeviceKey() {
        appScope.launch {
            val line = try {
                val k = deviceKey.ensure()
                "Device key: ${k.level}, kid=${k.kid}" + if (k.enrolFile == null) " (enrol file not written)" else ""
            } catch (e: Exception) {
                "Device key: unavailable (${e.message ?: e.javaClass.simpleName})"
            }
            if (BuildConfig.DEBUG) EventLog.i(TAG, line)
        }
    }

    /** Logs the phone's Bluetooth being switched on or off while the app is running (no permission needed). */
    private fun watchBluetooth() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val state = when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_ON -> "ON"
                    BluetoothAdapter.STATE_OFF -> "OFF"
                    BluetoothAdapter.STATE_TURNING_ON -> "turning on"
                    BluetoothAdapter.STATE_TURNING_OFF -> "turning off"
                    else -> return
                }
                EventLog.i(TAG, "Phone Bluetooth: $state")
            }
        }
        ContextCompat.registerReceiver(
            this, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private companion object {
        const val TAG = "App"
        const val AUTH_TAG = "Auth"
    }
}
