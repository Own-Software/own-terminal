package uk.ownterminal.app

import uk.ownterminal.app.reader.FailurePolicy
import uk.ownterminal.app.reader.StripeVerdict
import kotlin.test.assertEquals
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FailurePolicyTest {
    @Test fun `cancel on the reader button is a real cancel`() {
        assertTrue(FailurePolicy.isGenuineCancel("CANCELED_BY_READER", cancelRequestedInApp = false))
    }

    @Test fun `cancel tapped in the app is a real cancel`() {
        assertTrue(FailurePolicy.isGenuineCancel("CANCELED", cancelRequestedInApp = true))
    }

    @Test fun `CANCELED nobody asked for (Bluetooth dropped mid-payment) is not a cancel`() {
        assertFalse(FailurePolicy.isGenuineCancel("CANCELED", cancelRequestedInApp = false))
    }

    @Test fun `other errors are never cancels`() {
        assertFalse(FailurePolicy.isGenuineCancel("BLUETOOTH_DISCONNECTED", cancelRequestedInApp = true))
        assertFalse(FailurePolicy.isGenuineCancel("DECLINED_BY_STRIPE_API", cancelRequestedInApp = true))
    }

    @Test fun `only never-read-card errors are trusted when Stripe can't be asked`() {
        listOf("CARD_READ_TIMED_OUT", "CARD_INSERT_NOT_READ", "CARD_SWIPE_NOT_READ").forEach {
            assertTrue(FailurePolicy.failsBeforeCardIsSent(it), it)
        }
        // The reader can show a failure while Stripe has approved the payment.
        listOf("CARD_REMOVED", "DECLINED_BY_READER", "REQUEST_TIMED_OUT", "STRIPE_API_CONNECTION_ERROR",
            "BLUETOOTH_DISCONNECTED", "READER_COMMUNICATION_ERROR", "CANCELED", "UNEXPECTED_SDK_ERROR").forEach {
            assertFalse(FailurePolicy.failsBeforeCardIsSent(it), it)
        }
    }

    @Test fun `only Stripe's own decline with the returned PaymentIntent skips the check`() {
        assertTrue(FailurePolicy.isStripesOwnDecline("DECLINED_BY_STRIPE_API", "REQUIRES_PAYMENT_METHOD"))
        assertFalse(FailurePolicy.isStripesOwnDecline("DECLINED_BY_STRIPE_API", null))
        assertFalse(FailurePolicy.isStripesOwnDecline("DECLINED_BY_READER", "REQUIRES_PAYMENT_METHOD"))
    }

    @Test fun `a card that was never read, or Stripe's own decline, is answered without asking Stripe`() {
        listOf("CARD_READ_TIMED_OUT", "CARD_INSERT_NOT_READ", "CARD_SWIPE_NOT_READ").forEach {
            assertFalse(FailurePolicy.needsStripeCheck(it, null), it)
        }
        assertFalse(FailurePolicy.needsStripeCheck("DECLINED_BY_STRIPE_API", "REQUIRES_PAYMENT_METHOD"))
        // Everything that may have reached Stripe is checked (the reader's failure doesn't prove nothing was taken).
        listOf("CARD_REMOVED", "DECLINED_BY_READER", "STRIPE_API_CONNECTION_ERROR", "CANCELED", "DECLINED_BY_STRIPE_API")
            .forEach { assertTrue(FailurePolicy.needsStripeCheck(it, null), it) }
    }

    @Test fun `Stripe's status decides what the user sees`() {
        assertEquals(StripeVerdict.TAKEN, FailurePolicy.verdict("SUCCEEDED"))
        assertEquals(StripeVerdict.NOT_TAKEN, FailurePolicy.verdict("REQUIRES_PAYMENT_METHOD"))
        assertEquals(StripeVerdict.NOT_TAKEN, FailurePolicy.verdict("REQUIRES_CONFIRMATION"))
        assertEquals(StripeVerdict.CANCELLED, FailurePolicy.verdict("CANCELED"))
        listOf(null, "PROCESSING", "REQUIRES_CAPTURE", "REQUIRES_ACTION", "REQUIRES_REAUTHORIZATION").forEach {
            assertEquals(StripeVerdict.UNKNOWN, FailurePolicy.verdict(it), "$it")
        }
    }
}
