package uk.ownterminal.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.ownterminal.app.money.formatPence
import uk.ownterminal.app.reader.Messages
import uk.ownterminal.app.reader.ChargeOutcome
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val NO_MONEY_TAKEN = "No money was taken."

/** What a result-screen button does. */
enum class ResultAction {
    /** Clear the form for the next customer; the last attempt is settled and never reused. */
    NEW_PAYMENT,

    /** Same customer, same amount: back to the form as it was (the attempt is reused if no money was taken). */
    RETRY,

    /** Ask Stripe again about a not-sure result. */
    CHECK_AGAIN,
}

data class ResultButton(val label: String, val action: ResultAction, val enabled: Boolean = true)

/** Pure description of what to show for an outcome, so it can be unit tested. The first button is the main one. */
data class ResultContent(
    val symbol: String,
    val color: Color,
    val title: String,
    val lines: List<String>,
    val buttons: List<ResultButton>,
    val reference: String?,
)

private val NEW = ResultButton("New payment", ResultAction.NEW_PAYMENT)
private val RETRY = ResultButton("Retry payment", ResultAction.RETRY)

/**
 * The extra line for a payment from before the app was restarted, e.g. "Payment from 11:02, before the app was
 * closed." [earlierAt] is epoch ms (0 if not known).
 */
fun earlierNote(earlierAt: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    if (earlierAt <= 0) {
        "This payment was from before the app was closed."
    } else {
        val time = Instant.ofEpochMilli(earlierAt).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))
        "Payment from $time, before the app was closed."
    }

fun resultContent(
    outcome: ChargeOutcome,
    amountPence: Long,
    rechecking: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
): ResultContent = when (outcome) {
    is ChargeOutcome.Approved -> ResultContent(
        symbol = "✓", color = SuccessGreen,
        title = "Payment successful",
        lines = listOfNotNull(
            formatPence(outcome.amountPence),
            outcome.receiptEmail?.let { "A receipt will be emailed to $it" },
            outcome.earlierAt?.let { earlierNote(it, zone) },
        ),
        buttons = listOf(NEW),
        reference = outcome.paymentIntentId,
    )
    is ChargeOutcome.Declined -> ResultContent(
        symbol = "✕", color = ErrorRed,
        title = "Card declined",
        lines = listOf(formatPence(amountPence), outcome.reason, NO_MONEY_TAKEN),
        buttons = listOf(RETRY, NEW),
        reference = outcome.paymentIntentId,
    )
    is ChargeOutcome.NotCharged -> ResultContent(
        symbol = "✕", color = ErrorRed,
        title = "Payment didn't go through",
        lines = listOfNotNull(
            formatPence(amountPence),
            outcome.reason,
            NO_MONEY_TAKEN,
            outcome.earlierAt?.let { earlierNote(it, zone) },
        ),
        // A payment from before a restart is not retried; the user starts a new one.
        buttons = if (outcome.earlierAt != null) listOf(NEW) else listOf(RETRY, NEW),
        reference = outcome.paymentIntentId,
    )
    ChargeOutcome.Cancelled -> ResultContent(
        symbol = "–", color = NeutralGrey,
        title = "Payment cancelled",
        lines = listOf(formatPence(amountPence), NO_MONEY_TAKEN),
        buttons = listOf(RETRY, NEW),
        reference = null,
    )
    is ChargeOutcome.Unknown -> ResultContent(
        symbol = "?", color = WarningAmber,
        title = if (rechecking) "Checking with Stripe…" else "Not sure if the payment went through",
        lines = listOfNotNull(
            formatPence(outcome.amountPence),
            Messages.unknownHint(outcome.cause),
            Messages.CHECK_STRIPE,
            outcome.earlierAt?.let { earlierNote(it, zone) },
        ),
        buttons = listOf(
            ResultButton(if (rechecking) "Checking…" else "Check again", ResultAction.CHECK_AGAIN, enabled = !rechecking),
            RETRY.copy(enabled = !rechecking),
            NEW.copy(enabled = !rechecking),
        ),
        reference = outcome.paymentIntentId,
    )
    is ChargeOutcome.EarlierPaymentWentThrough -> ResultContent(
        symbol = "✓", color = SuccessGreen,
        title = "This customer has already paid",
        lines = listOf(
            "${formatPence(outcome.amountPence)} was taken on the last attempt.",
            "Nothing new was charged.",
        ),
        buttons = listOf(NEW),
        reference = outcome.paymentIntentId,
    )
}

@Composable
fun ResultScreen(
    outcome: ChargeOutcome,
    amountPence: Long,
    rechecking: Boolean,
    onNewPayment: () -> Unit,
    onRetry: () -> Unit,
    onCheckAgain: () -> Unit,
) {
    val c = resultContent(outcome, amountPence, rechecking)
    fun run(a: ResultAction): () -> Unit = when (a) {
        ResultAction.NEW_PAYMENT -> onNewPayment
        ResultAction.RETRY -> onRetry
        ResultAction.CHECK_AGAIN -> onCheckAgain
    }
    // Buttons are pinned to the bottom so they are always visible; the text above them scrolls only if it can't fit
    // (never on the test phones at normal font size).
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            Text(c.symbol, fontSize = 72.sp, color = c.color)
            Text(c.title, style = MaterialTheme.typography.headlineLarge, color = c.color, textAlign = TextAlign.Center)
            c.lines.forEach { Text(it, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center) }
            c.reference?.let {
                Text("Reference: $it", style = MaterialTheme.typography.bodyMedium, color = NeutralGrey, textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            c.buttons.forEachIndexed { i, b ->
                if (i == 0) {
                    Button(
                        onClick = run(b.action),
                        enabled = b.enabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(72.dp),
                    ) { Text(b.label, style = MaterialTheme.typography.headlineMedium) }
                } else {
                    OutlinedButton(
                        onClick = run(b.action),
                        enabled = b.enabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp),
                    ) { Text(b.label, style = SecondaryButtonText) }
                }
            }
        }
    }
}
