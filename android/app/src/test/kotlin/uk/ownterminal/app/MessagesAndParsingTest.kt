package uk.ownterminal.app

import uk.ownterminal.app.backend.BackendClient
import uk.ownterminal.app.reader.ChargeOutcome
import uk.ownterminal.app.reader.Messages
import uk.ownterminal.app.reader.StripeVerdict
import uk.ownterminal.app.reader.UnknownCause
import uk.ownterminal.app.ui.PreviousPaymentNote
import uk.ownterminal.app.ui.ResultAction
import uk.ownterminal.app.ui.earlierNote
import uk.ownterminal.app.ui.previousPaymentText
import java.time.ZoneId
import uk.ownterminal.app.ui.resultContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessagesAndParsingTest {
    @Test fun `connection token secret is parsed`() {
        assertEquals("pst_test_abc123", BackendClient.parseSecret("""{"secret":"pst_test_abc123"}"""))
        assertEquals("pst_test_x", BackendClient.parseSecret("""{ "secret" : "pst_test_x" }"""))
        assertNull(BackendClient.parseSecret("""{"error":"stripe_error"}"""))
    }

    @Test fun `decline codes become plain English`() {
        assertEquals("Not enough money on the card.", Messages.declineReason("insufficient_funds"))
        assertEquals("The card has expired.", Messages.declineReason("expired_card"))
        assertTrue(Messages.declineReason("test_mode_live_card").contains("test mode"))
        assertTrue(Messages.declineReason("call_issuer").contains("call their bank"))
        assertTrue(Messages.declineReason(null).contains("declined"))
        assertTrue(Messages.declineReason("some_new_code").contains("declined"))
    }

    @Test fun `every failure screen says whether money was taken`() {
        val noMoney = listOf(
            ChargeOutcome.Declined("x", "pi_1"),
            ChargeOutcome.NotCharged("x", null),
            ChargeOutcome.Cancelled,
        )
        noMoney.forEach { o -> assertTrue(resultContent(o, 500).lines.contains("No money was taken."), "$o") }

        val unknown = resultContent(ChargeOutcome.Unknown("pi_9", 500), 500)
        assertTrue(unknown.lines.any { it.contains("check the Stripe app") })
        assertTrue(unknown.lines.any { it.contains("internet connection") }, "no answer: points at the internet")
        assertEquals("pi_9", unknown.reference)
        assertEquals(
            listOf(ResultAction.CHECK_AGAIN, ResultAction.RETRY, ResultAction.NEW_PAYMENT),
            unknown.buttons.map { it.action },
        )
        val processing = resultContent(ChargeOutcome.Unknown("pi_9", 500, UnknownCause.STILL_PROCESSING), 500)
        assertTrue(processing.lines.any { it.contains("still processing") })
        val server = resultContent(ChargeOutcome.Unknown("pi_9", 500, UnknownCause.SERVER_PROBLEM), 500)
        assertTrue(server.lines.any { it.contains("payment server isn't working") }, "server closed: not an internet problem")
        assertTrue(server.lines.none { it.contains("internet connection") })
        val app = resultContent(ChargeOutcome.Unknown("pi_9", 500, UnknownCause.APP_PROBLEM), 500)
        assertTrue(app.lines.any { it.contains("open it again") }, "SDK didn't start: not an internet problem")
        assertTrue(app.lines.none { it.contains("internet connection") })
        val rechecking = resultContent(ChargeOutcome.Unknown("pi_9", 500), 500, rechecking = true)
        assertEquals("Checking…", rechecking.buttons[0].label)
        assertTrue(rechecking.buttons.none { it.enabled }, "nothing else to press while checking")
    }

    @Test fun `every failure screen shows the amount first`() {
        listOf(
            ChargeOutcome.Declined("Card declined", "pi_1"),
            ChargeOutcome.NotCharged("Couldn't reach Stripe.", "pi_1"),
            ChargeOutcome.NotCharged("The last payment didn't go through.", "pi_1", earlierAt = 1L),
            ChargeOutcome.Cancelled,
            ChargeOutcome.Unknown("pi_1", 3100),
        ).forEach { o -> assertEquals("£31.00", resultContent(o, 3100).lines.first(), "$o") }
        assertEquals(
            listOf("£9.00", "Card declined", "No money was taken."),
            resultContent(ChargeOutcome.Declined("Card declined", "pi_1"), 900).lines,
        )
        assertEquals(
            listOf("£9.00", "Couldn't reach Stripe.", "No money was taken."),
            resultContent(ChargeOutcome.NotCharged("Couldn't reach Stripe.", "pi_1"), 900).lines,
        )
    }

    @Test fun `failure screens offer retry payment and new payment`() {
        listOf(ChargeOutcome.Declined("x", "pi_1"), ChargeOutcome.NotCharged("x", null), ChargeOutcome.Cancelled).forEach { o ->
            assertEquals(listOf("Retry payment", "New payment"), resultContent(o, 500).buttons.map { it.label }, "$o")
        }
    }

    @Test fun `a payment from before a restart says so, and is not retried`() {
        val utc = ZoneId.of("UTC")
        val at = 1_763_550_120_000L // 2025-11-19 11:02 UTC
        val ok = resultContent(ChargeOutcome.Approved(6400, "pi_1", null, earlierAt = at), 6400, zone = utc)
        assertTrue(ok.lines.contains("Payment from 11:02, before the app was closed."), ok.lines.toString())
        assertEquals(listOf(ResultAction.NEW_PAYMENT), ok.buttons.map { it.action })

        val notThrough = resultContent(ChargeOutcome.NotCharged("The last payment didn't go through.", "pi_1", at), 6400, zone = utc)
        assertEquals("£64.00", notThrough.lines.first())
        assertEquals(listOf(ResultAction.NEW_PAYMENT), notThrough.buttons.map { it.action })

        assertEquals("This payment was from before the app was closed.", earlierNote(0L))
    }

    @Test fun `previous payment banner never looks like this customer's result`() {
        assertTrue(previousPaymentText(PreviousPaymentNote(6400, null)).first.startsWith("Checking the previous payment (£64.00)"))
        assertEquals("Previous payment of £64.00 went through ✓", previousPaymentText(PreviousPaymentNote(6400, StripeVerdict.TAKEN)).first)
        assertTrue(previousPaymentText(PreviousPaymentNote(6400, StripeVerdict.NOT_TAKEN)).first.contains("didn't go through"))
        assertTrue(previousPaymentText(PreviousPaymentNote(6400, StripeVerdict.UNKNOWN)).first.contains("Check the Stripe app"))
    }

    @Test fun `success shows amount and receipt email`() {
        val c = resultContent(ChargeOutcome.Approved(1250, "pi_1", "a@b.co"), 1250)
        assertEquals(listOf("£12.50", "A receipt will be emailed to a@b.co"), c.lines)
        assertEquals(listOf(ResultAction.NEW_PAYMENT), c.buttons.map { it.action })
    }
}
