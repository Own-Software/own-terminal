package uk.ownterminal.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import uk.ownterminal.app.reader.ReaderState
import uk.ownterminal.app.reader.SimulatedTestCard

@Composable
fun ReaderScreen(
    readiness: DeviceReadiness,
    readerState: ReaderState,
    isSimulated: Boolean,
    simulatedCard: SimulatedTestCard,
    onAllowPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onTurnOnBluetooth: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onConnect: () -> Unit,
    onSimulatedCardChange: (SimulatedTestCard) -> Unit,
    onBack: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Card reader", style = MaterialTheme.typography.headlineLarge)

        when {
            !readiness.permissionsGranted -> Step(
                title = "Allow access",
                body = "To find and use the card reader, this app needs two permissions:\n\n" +
                    "• Nearby devices: to talk to the card reader over Bluetooth.\n" +
                    "• Location: Stripe needs to know where card payments are taken.\n\n" +
                    "Tap the button, then tap Allow on each question.",
                button = if (readiness.permissionsBlocked) "Open settings" else "Allow",
                onClick = if (readiness.permissionsBlocked) onOpenAppSettings else onAllowPermissions,
                extra = if (readiness.permissionsBlocked) {
                    "Permissions were refused earlier. In settings, tap Permissions and allow Nearby devices and Location."
                } else null,
            )
            !readiness.bluetoothOn -> Step(
                title = "Bluetooth is off",
                body = "The card reader connects over Bluetooth. Turn Bluetooth on.",
                button = "Turn on Bluetooth",
                onClick = onTurnOnBluetooth,
            )
            !readiness.locationOn -> Step(
                title = "Location is off",
                body = "Card payments need the phone's Location setting turned on.",
                button = "Open Location settings",
                onClick = onOpenLocationSettings,
            )
            else -> ReaderStatus(readerState, onConnect)
        }

        if (isSimulated) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Test mode: simulated card", style = MaterialTheme.typography.titleLarge)
                    SimulatedTestCard.entries.forEach { card ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .selectable(selected = card == simulatedCard, onClick = { onSimulatedCardChange(card) })
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = card == simulatedCard, onClick = { onSimulatedCardChange(card) })
                            Text(card.label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }

        // Hidden during a reader update: it must finish before the reader can be used.
        if (readerState !is ReaderState.Updating) {
            OutlinedButton(
                onClick = onBack,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
            ) { Text("Back to payment", style = SecondaryButtonText) }
        }
    }
}

@Composable
private fun ReaderStatus(state: ReaderState, onConnect: () -> Unit) {
    when (state) {
        is ReaderState.Connected -> Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("✓ Connected", style = MaterialTheme.typography.headlineMedium, color = SuccessGreen)
                Text(state.name, style = MaterialTheme.typography.bodyLarge)
                state.batteryPercent?.let { Text("Battery: $it%", style = MaterialTheme.typography.bodyLarge) }
                if (state.lowBattery) {
                    Text("The reader's battery is low. Charge it soon.", color = WarningAmber,
                        style = MaterialTheme.typography.bodyLarge)
                }
            }
        }

        is ReaderState.Disconnected -> Step(
            title = "Not connected",
            body = state.problem ?: "Switch the card reader on, keep it close to the phone, then tap Connect.",
            button = "Connect",
            onClick = onConnect,
        )

        ReaderState.Searching -> Busy("Looking for the card reader…", "Make sure it is switched on and close to the phone.")
        ReaderState.Connecting -> Busy("Connecting…", null)
        ReaderState.Reconnecting -> Busy("Reconnecting…", "The connection dropped. Trying again.")

        is ReaderState.Updating -> Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Updating the card reader", style = MaterialTheme.typography.headlineMedium)
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth().height(12.dp))
                Text("${(state.progress * 100).toInt()}%", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Keep the reader switched on and close to the phone. Don't close this app. This can take a few minutes.",
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
    }
}

@Composable
private fun Step(title: String, body: String, button: String, onClick: () -> Unit, extra: String? = null) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            Text(body, style = MaterialTheme.typography.bodyLarge)
            extra?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = WarningAmber) }
            Button(
                onClick = onClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
            ) { Text(button) }
        }
    }
}

@Composable
private fun Busy(title: String, body: String?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator()
                Text(title, style = MaterialTheme.typography.headlineMedium)
            }
            body?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
        }
    }
}
