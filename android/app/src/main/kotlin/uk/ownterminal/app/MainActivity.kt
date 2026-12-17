package uk.ownterminal.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import uk.ownterminal.app.diag.EventLog
import uk.ownterminal.app.reader.ReaderState
import uk.ownterminal.app.reader.CHECKING_ON_START_PROMPT
import uk.ownterminal.app.ui.OwnTerminalTheme
import uk.ownterminal.app.ui.ChargeScreen
import uk.ownterminal.app.ui.ChargingOverlay
import uk.ownterminal.app.ui.DeviceReadiness
import uk.ownterminal.app.ui.PaymentViewModel
import uk.ownterminal.app.ui.ReaderScreen
import uk.ownterminal.app.ui.ResultScreen
import uk.ownterminal.app.ui.Screen
import uk.ownterminal.app.ui.chargingContent

class MainActivity : ComponentActivity() {

    private val vm: PaymentViewModel by viewModels {
        viewModelFactory {
            initializer {
                val app = application as OwnTerminalApp
                PaymentViewModel(
                    reader = app.cardReader,
                    maxAmountPence = BuildConfig.MAX_AMOUNT_PENCE,
                    description = BuildConfig.BUSINESS_DESCRIPTION,
                    warmUpBackend = { app.backend.warmUp() },
                )
            }
        }
    }

    private var askedForPermissions = false

    /** Last readiness written to the event log, so only changes are logged. */
    private var loggedReadiness: DeviceReadiness? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshReadiness() }

    private val settingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshReadiness() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OwnTerminalTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding()) { App() }
                }
            }
        }
    }

    /**
     * Bluetooth or Location switched on/off while the app is on screen (e.g. from the quick-settings panel, which
     * doesn't pause the app). Android sends these broadcasts itself; nothing is polled, so it costs no battery.
     */
    private val deviceSettingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refreshReadiness()
    }

    override fun onStart() {
        super.onStart()
        EventLog.i(TAG, "App on screen")
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        // System broadcasts still arrive with NOT_EXPORTED; it only keeps other apps from sending these to us.
        ContextCompat.registerReceiver(this, deviceSettingsReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(deviceSettingsReceiver)
        EventLog.i(TAG, "App in background")
    }

    override fun onResume() {
        super.onResume()
        // The user may have changed Bluetooth, Location or permissions while away.
        refreshReadiness()
    }

    @Composable
    private fun App() {
        val ui by vm.ui.collectAsStateWithLifecycle()
        val readerState by vm.readerState.collectAsStateWithLifecycle()
        val prompt by vm.readerPrompt.collectAsStateWithLifecycle()
        val verifying by vm.readerVerifying.collectAsStateWithLifecycle()
        val readerNote by vm.readerNote.collectAsStateWithLifecycle()

        // Keep the screen awake while money is moving or the reader is updating.
        val busy = ui.charging || readerState is ReaderState.Updating
        LaunchedEffect(busy) {
            if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        BackHandler(enabled = busy || ui.screen != Screen.CHARGE) { vm.onBack() }

        if (ui.charging) {
            ChargingOverlay(
                ui.chargingAmountPence,
                chargingContent(
                    prompt ?: if (ui.checkingLastPayment) CHECKING_ON_START_PROMPT else null,
                    verifying || ui.checkingLastPayment, readerNote, ui.cancelRequested,
                ),
                vm::onCancelCharge,
            )
            return
        }
        when (ui.screen) {
            Screen.CHARGE -> ChargeScreen(
                ui = ui,
                readerState = readerState,
                onKey = vm::onKey,
                onBackspace = vm::onBackspace,
                onClear = vm::onClearAmount,
                onEmailChange = vm::onEmailChange,
                onCharge = vm::onCharge,
                onShowReader = vm::onShowReader,
            )
            Screen.READER -> ReaderScreen(
                readiness = ui.readiness,
                readerState = readerState,
                isSimulated = vm.isSimulated,
                simulatedCard = ui.simulatedCard,
                onAllowPermissions = ::requestPermissions,
                onOpenAppSettings = ::openAppSettings,
                onTurnOnBluetooth = ::turnOnBluetooth,
                onOpenLocationSettings = ::openLocationSettings,
                onConnect = vm::connectReader,
                onSimulatedCardChange = vm::onSimulatedCardChange,
                onBack = { vm.onBack() },
            )
            Screen.RESULT -> ui.outcome?.let {
                ResultScreen(it, ui.outcomeAmountPence, ui.rechecking, vm::onNewPayment, vm::onRetry, vm::onCheckAgain)
            }
        }
    }

    // ------------------------------------------------------------ device readiness

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }

    private fun refreshReadiness() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        val granted = missing.isEmpty()
        // After a refusal Android stops showing the dialog; only the settings screen can fix it then.
        val blocked = !granted && askedForPermissions && missing.none { shouldShowRequestPermissionRationale(it) }
        val readiness = DeviceReadiness(
            permissionsGranted = granted,
            bluetoothOn = isBluetoothOn(),
            locationOn = getSystemService(LocationManager::class.java)
                ?.let { LocationManagerCompat.isLocationEnabled(it) } == true,
            permissionsBlocked = blocked,
        )
        if (readiness != loggedReadiness) {
            loggedReadiness = readiness
            EventLog.i(
                TAG,
                "Phone readiness: bluetooth=${onOff(readiness.bluetoothOn)}, location=${onOff(readiness.locationOn)}, " +
                    "permissions=${if (granted) "granted" else "missing ${missing.map { it.substringAfterLast('.') }}"}",
            )
        }
        vm.onReadinessChanged(readiness)
    }

    private fun onOff(on: Boolean) = if (on) "on" else "off"

    private fun isBluetoothOn(): Boolean = try {
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    private fun requestPermissions() {
        askedForPermissions = true
        permissionLauncher.launch(requiredPermissions())
    }

    private fun openAppSettings() {
        settingsLauncher.launch(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        )
    }

    private fun turnOnBluetooth() {
        try {
            settingsLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: SecurityException) {
            settingsLauncher.launch(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    private fun openLocationSettings() {
        settingsLauncher.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
    }

    private companion object {
        const val TAG = "Screen"
    }
}
