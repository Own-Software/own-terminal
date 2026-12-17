package uk.ownterminal.app

import uk.ownterminal.app.reader.AttemptPolicy
import uk.ownterminal.app.reader.AttemptState
import uk.ownterminal.app.reader.ChargeRequest
import uk.ownterminal.app.reader.PendingRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AttemptPolicyTest {
    @Test fun `Cancel during setup is saved as not taken and never comes back as not sure`() {
        val state = AttemptPolicy.stateAfterSetup(cancelRequested = true)
        assertEquals(AttemptState.NOT_TAKEN, state)
        // The cancel request to Stripe failed or the app was closed: the attempt is still saved on the phone.
        val saved = PendingRecord(ChargeRequest(800, null, "Card payment"), "pi_1", "pi_1_secret_x", state, 1L)
        val afterRestart = PendingRecord.fromMap(saved.toMap())!!
        assertFalse(AttemptPolicy.mayHaveTakenMoney(afterRestart.state), "no 'not sure' on start or before a retry")
    }

    @Test fun `a payment under way may have taken money`() {
        val state = AttemptPolicy.stateAfterSetup(cancelRequested = false)
        assertEquals(AttemptState.IN_DOUBT, state)
        assertTrue(AttemptPolicy.mayHaveTakenMoney(state))
    }

    @Test fun `only an attempt in doubt is shown to the user, the rest are settled quietly`() {
        assertFalse(AttemptPolicy.mayHaveTakenMoney(AttemptState.NOT_TAKEN))
        assertFalse(AttemptPolicy.mayHaveTakenMoney(AttemptState.ABANDONED))
    }

    @Test fun `Stripe unreachable before a retry - the kept attempt's reference only if it is for the same amount`() {
        // Declined £9, Retry £9 offline: the screen's reference is the attempt the retry would reuse.
        assertEquals("pi_1", AttemptPolicy.referenceForUnreachedRetry("pi_1", 900, 900))
        // Declined £31, Retry changed to £30 offline: the screen says £30, and no £30 payment exists yet.
        assertEquals(null, AttemptPolicy.referenceForUnreachedRetry("pi_1", 3100, 3000))
    }
}
