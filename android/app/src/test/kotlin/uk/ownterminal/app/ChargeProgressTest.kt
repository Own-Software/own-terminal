package uk.ownterminal.app

import uk.ownterminal.app.reader.ChargeProgress
import uk.ownterminal.app.reader.WAITING_FOR_STRIPE_PROMPT
import uk.ownterminal.app.ui.chargingContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChargeProgressTest {
    private fun cardRead() = ChargeProgress().apply {
        processingStarted()
        onPaymentStatus("WAITING_FOR_INPUT")
        onReaderInput("Insert, tap or swipe the card")
        onReaderMessage("Remove the card.")
    }

    @Test fun `while waiting for a card the reader's words are shown and Cancel is available`() {
        val p = cardRead()
        assertEquals("Remove the card.", p.prompt.value)
        assertFalse(p.verifying.value)
    }

    @Test fun `once the card is sent the screen says it is waiting for Stripe, not the reader's last message`() {
        val p = cardRead()
        p.onPaymentStatus("PROCESSING")
        assertEquals(WAITING_FOR_STRIPE_PROMPT, p.prompt.value)
        assertTrue(p.verifying.value)
        assertNull(p.readerNote.value, "the reader's message from before is stale")
    }

    @Test fun `a reader message during the wait is shown under the main prompt`() {
        val p = cardRead()
        p.onPaymentStatus("PROCESSING")
        p.onReaderMessage("Remove the card.")
        assertEquals(WAITING_FOR_STRIPE_PROMPT, p.prompt.value)
        assertEquals("Remove the card.", p.readerNote.value)
    }

    @Test fun `if the reader asks for the card again, Cancel comes back`() {
        val p = cardRead()
        p.onPaymentStatus("PROCESSING")
        p.onPaymentStatus("WAITING_FOR_INPUT")
        p.onReaderInput("Insert the card.")
        assertFalse(p.verifying.value)
        assertEquals("Insert the card.", p.prompt.value)
    }

    @Test fun `PROCESSING outside a payment, like a stray event after it ended, changes nothing`() {
        val p = ChargeProgress()
        p.onPaymentStatus("PROCESSING")
        assertFalse(p.verifying.value)
        assertNull(p.prompt.value)
    }

    @Test fun `after the SDK fails the screen stays in the waiting state until the app's own check takes over`() {
        val p = cardRead()
        p.onPaymentStatus("PROCESSING")
        p.onReaderMessage("Remove the card.")
        p.processingEnded()
        assertTrue(p.verifying.value, "Cancel must not flash back between the SDK's failure and the check")
        assertNull(p.readerNote.value)
        p.onPaymentStatus("READY")
        assertTrue(p.verifying.value)

        p.checking("Checking with Stripe…")
        assertEquals("Checking with Stripe…", p.prompt.value)
        p.onReaderMessage("Payment declined") // the reader's word is not final while the app checks
        assertEquals("Checking with Stripe…", p.prompt.value)
        assertNull(p.readerNote.value)
        p.checkDone()
        assertFalse(p.verifying.value)
    }

    @Test fun `reset clears everything for the next payment`() {
        val p = cardRead()
        p.onPaymentStatus("PROCESSING")
        p.onReaderMessage("Remove the card.")
        p.reset()
        assertFalse(p.verifying.value)
        assertNull(p.prompt.value)
        assertNull(p.readerNote.value)
        p.onPaymentStatus("PROCESSING")
        assertFalse(p.verifying.value, "no payment in flight after reset")
    }

    @Test fun `charging panel hides Cancel and shows the reader's note only while waiting on Stripe`() {
        val waiting = chargingContent(WAITING_FOR_STRIPE_PROMPT, verifying = true, readerNote = "Remove the card.", cancelRequested = false)
        assertEquals("Waiting for Stripe…", waiting.headline)
        assertEquals("Card reader: Remove the card.", waiting.readerNote)
        assertFalse(waiting.showCancel)
        assertTrue(waiting.hint.contains("this phone will show the real result"))

        val collecting = chargingContent("Insert the card.", verifying = false, readerNote = null, cancelRequested = false)
        assertTrue(collecting.showCancel)
        assertNull(collecting.readerNote)
        assertEquals("Cancel", collecting.cancelLabel)

        val cancelling = chargingContent(null, verifying = false, readerNote = null, cancelRequested = true)
        assertEquals("Getting the card reader ready…", cancelling.headline)
        assertEquals("Cancelling…", cancelling.cancelLabel)
        assertFalse(cancelling.cancelEnabled)
    }
}
