package uk.ownterminal.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import uk.ownterminal.app.money.AmountInput
import uk.ownterminal.app.money.formatPence
import uk.ownterminal.app.reader.ReaderState
import uk.ownterminal.app.reader.StripeVerdict

@Composable
fun ChargeScreen(
    ui: UiState,
    readerState: ReaderState,
    onKey: (Char) -> Unit,
    onBackspace: () -> Unit,
    onClear: () -> Unit,
    onEmailChange: (String) -> Unit,
    onCharge: () -> Unit,
    onShowReader: () -> Unit,
) {
    val focus = LocalFocusManager.current
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ReaderStatusBar(readerState, onShowReader)
        ui.previousPayment?.let { PreviousPaymentBanner(it) }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                AmountInput.display(ui.amountInput),
                style = MaterialTheme.typography.displayLarge,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
            )
            if (ui.amountInput.isNotEmpty()) TextButton(onClick = onClear) { Text("Clear") }
        }
        ui.amountError?.let { ErrorText(it) }

        Keypad(onKey = { focus.clearFocus(); onKey(it) }, onBackspace = { focus.clearFocus(); onBackspace() })

        OutlinedTextField(
            value = ui.email,
            onValueChange = onEmailChange,
            label = { Text("Customer email for receipt (optional)") },
            singleLine = true,
            isError = ui.emailError != null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
        ui.emailError?.let { ErrorText(it) }

        val pence = AmountInput.toPence(ui.amountInput) ?: 0L
        Button(
            onClick = { focus.clearFocus(); onCharge() },
            enabled = pence > 0,
            modifier = Modifier
                .fillMaxWidth()
                .height(80.dp),
        ) {
            Text(if (pence > 0) "Charge ${formatPence(pence)}" else "Charge", style = MaterialTheme.typography.headlineMedium)
        }
    }
}

@Composable
private fun Keypad(onKey: (Char) -> Unit, onBackspace: () -> Unit) {
    val rows = listOf("123", "456", "789", ".0<")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { key ->
                    FilledTonalButton(
                        onClick = { if (key == '<') onBackspace() else onKey(key) },
                        modifier = Modifier
                            .weight(1f)
                            .height(64.dp),
                    ) {
                        Text(
                            when (key) {
                                '<' -> "⌫"
                                else -> key.toString()
                            },
                            style = MaterialTheme.typography.headlineMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ReaderStatusBar(state: ReaderState, onClick: () -> Unit) {
    val (text, color) = when (state) {
        is ReaderState.Connected -> {
            val battery = state.batteryPercent?.let { " · battery $it%" }.orEmpty()
            val warn = if (state.lowBattery) " · charge soon" else ""
            "Reader connected$battery$warn" to if (state.lowBattery) WarningAmber else SuccessGreen
        }
        is ReaderState.Disconnected -> "Reader not connected. Tap here" to ErrorRed
        ReaderState.Searching -> "Looking for the reader…" to WarningAmber
        ReaderState.Connecting -> "Connecting to the reader…" to WarningAmber
        ReaderState.Reconnecting -> "Reconnecting to the reader…" to WarningAmber
        is ReaderState.Updating -> "Reader updating ${(state.progress * 100).toInt()}%" to WarningAmber
    }
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(text, color = color, style = MaterialTheme.typography.bodyLarge)
    }
}

/** The banner's text and colour; worked out apart from the layout so it is unit-testable. */
fun previousPaymentText(note: PreviousPaymentNote): Pair<String, Color> {
    val amount = formatPence(note.amountPence)
    return when (note.verdict) {
        null -> "Checking the previous payment ($amount) with Stripe…" to WarningAmber
        StripeVerdict.TAKEN -> "Previous payment of $amount went through ✓" to SuccessGreen
        StripeVerdict.NOT_TAKEN, StripeVerdict.CANCELLED ->
            "Previous payment of $amount didn't go through. No money was taken." to NeutralGrey
        StripeVerdict.UNKNOWN -> "Previous payment of $amount: still not known. Check the Stripe app." to WarningAmber
    }
}

@Composable
private fun PreviousPaymentBanner(note: PreviousPaymentNote) {
    val (text, color) = previousPaymentText(note)
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text, color = color, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(12.dp))
    }
}

@Composable
fun ErrorText(text: String) {
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
}

/** What the charging panel shows; worked out apart from the layout so it is unit-testable. */
data class ChargingContent(
    val headline: String,
    /** The reader's own message, shown under [headline] while the phone waits for Stripe. */
    val readerNote: String?,
    val hint: String,
    /** Hidden once the card has been sent: cancelling can't stop the payment then. */
    val showCancel: Boolean,
    val cancelLabel: String,
    val cancelEnabled: Boolean,
)

fun chargingContent(prompt: String?, verifying: Boolean, readerNote: String?, cancelRequested: Boolean) = ChargingContent(
    headline = prompt ?: "Getting the card reader ready…",
    readerNote = readerNote?.takeIf { verifying }?.let { "Card reader: $it" },
    hint = if (verifying) {
        "Keep this screen open. What the card reader shows may be wrong; this phone will show the real result."
    } else {
        "Keep this screen open until the payment finishes."
    },
    showCancel = !verifying,
    cancelLabel = if (cancelRequested) "Cancelling…" else "Cancel",
    cancelEnabled = !cancelRequested,
)

/**
 * Full-screen panel while a payment runs. Only way out is Cancel, which is hidden once the card has been sent and the
 * phone is waiting on Stripe: cancelling can't stop anything then.
 */
@Composable
fun ChargingOverlay(amountPence: Long, content: ChargingContent, onCancel: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(formatPence(amountPence), style = MaterialTheme.typography.displayLarge)
            Spacer(Modifier.height(24.dp))
            Box(contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(72.dp), strokeWidth = 6.dp) }
            Spacer(Modifier.height(24.dp))
            Text(content.headline, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            content.readerNote?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(12.dp))
            Text(content.hint, style = MaterialTheme.typography.bodyLarge, color = NeutralGrey, textAlign = TextAlign.Center)
            if (!content.showCancel) return@Column
            Spacer(Modifier.height(40.dp))
            OutlinedButton(
                onClick = onCancel,
                enabled = content.cancelEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(72.dp),
            ) {
                Text(content.cancelLabel, style = MaterialTheme.typography.headlineMedium,
                    color = if (content.cancelEnabled) Color.Unspecified else NeutralGrey)
            }
        }
    }
}
