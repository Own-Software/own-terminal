package uk.ownterminal.app

import org.junit.Test
import uk.ownterminal.app.reader.AttemptState
import uk.ownterminal.app.reader.ChargeOutcome
import uk.ownterminal.app.reader.ChargeRequest
import uk.ownterminal.app.reader.PendingRecord
import uk.ownterminal.app.reader.ResumeAction
import uk.ownterminal.app.reader.ResumePolicy
import uk.ownterminal.app.ui.ResultAction
import uk.ownterminal.app.ui.resultContent
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingStoreTest {
    private val withEmail = PendingRecord(
        ChargeRequest(1100, "jo@example.com", "Card payment – jo@example.com"), "pi_123", "pi_123_secret_abc",
    )
    private val noEmail = PendingRecord(ChargeRequest(30, null, "Card payment"), "pi_456", "pi_456_secret_def")

    @Test fun `record survives a save and load`() {
        assertEquals(withEmail, PendingRecord.fromMap(withEmail.toMap()))
        assertEquals(noEmail, PendingRecord.fromMap(noEmail.toMap()))
    }

    @Test fun `restored request equals the retried request, so the PaymentIntent is reused`() {
        val restored = PendingRecord.fromMap(withEmail.toMap())!!
        assertEquals(ChargeRequest(1100, "jo@example.com", "Card payment – jo@example.com"), restored.request)
    }

    @Test fun `nothing saved means nothing restored`() {
        assertNull(PendingRecord.fromMap(PendingRecord.KEYS.associateWith { null }))
    }

    @Test fun `damaged or partial records are ignored`() {
        val good = withEmail.toMap()
        val optional = setOf(PendingRecord.K_EMAIL, PendingRecord.K_SCOPE, PendingRecord.K_STATE, PendingRecord.K_STARTED_AT)
        PendingRecord.KEYS.filter { it !in optional }.forEach { k ->
            assertNull(PendingRecord.fromMap(good - k), "missing $k")
        }
        assertNull(PendingRecord.fromMap(good + (PendingRecord.K_AMOUNT to "12.50")))
        assertNull(PendingRecord.fromMap(good + (PendingRecord.K_AMOUNT to "0")))
        assertNull(PendingRecord.fromMap(good + (PendingRecord.K_ID to "seti_1")))
        assertNull(PendingRecord.fromMap(good + (PendingRecord.K_SECRET to " ")))
    }

    @Test fun `a saved attempt is only used by a build talking to the same backend`() {
        val test = "https://ownterminal-backend-test.example"
        val live = "https://ownterminal-backend-live.example"
        val stored = withEmail.toMap() + (PendingRecord.K_SCOPE to test)
        assertEquals(withEmail, PendingRecord.fromStored(stored, test))
        assertNull(PendingRecord.fromStored(stored, live), "test-mode attempt must be ignored by a live build")
        assertNull(PendingRecord.fromStored(withEmail.toMap(), live), "records without a backend are ignored")
    }

    @Test fun `resume decision for each PaymentIntent status`() {
        assertEquals(ResumeAction.REUSE, ResumePolicy.decide("REQUIRES_PAYMENT_METHOD"))
        assertEquals(ResumeAction.REUSE, ResumePolicy.decide("REQUIRES_CONFIRMATION"))
        assertEquals(ResumeAction.START_NEW, ResumePolicy.decide("CANCELED"))
        assertEquals(ResumeAction.ALREADY_SUCCEEDED, ResumePolicy.decide("SUCCEEDED"))
        // Anything unexpected must never lead to a second PaymentIntent.
        assertEquals(ResumeAction.CHECK, ResumePolicy.decide("PROCESSING"))
        assertEquals(ResumeAction.CHECK, ResumePolicy.decide("REQUIRES_CAPTURE"))
        assertEquals(ResumeAction.CHECK, ResumePolicy.decide(null))
    }

    @Test fun `already-paid screen shows the earlier amount and says nothing new was charged`() {
        val c = resultContent(ChargeOutcome.EarlierPaymentWentThrough(1100, "pi_123"), 500)
        assertEquals("This customer has already paid", c.title)
        assertTrue(c.lines[0].startsWith("£11.00"), c.lines[0])
        assertTrue(c.lines.any { it.contains("Nothing new was charged") })
        assertEquals("pi_123", c.reference)
        assertEquals(listOf(ResultAction.NEW_PAYMENT), c.buttons.map { it.action })
    }

    @Test fun `attempt state and start time survive a save and load`() {
        val r = withEmail.copy(state = AttemptState.ABANDONED, startedAt = 1_763_550_120_000L)
        assertEquals(r, PendingRecord.fromMap(r.toMap()))
    }

    @Test fun `a record without a known state is treated as in doubt`() {
        val m = noEmail.toMap() - PendingRecord.K_STATE - PendingRecord.K_STARTED_AT
        assertEquals(AttemptState.IN_DOUBT, PendingRecord.fromMap(m)!!.state)
        assertEquals(AttemptState.IN_DOUBT, PendingRecord.fromMap(m + (PendingRecord.K_STATE to "SOMETHING_NEW"))!!.state)
        assertNull(PendingRecord.fromMap(m)!!.startedAt)
    }
}
