package uk.ownterminal.app

import uk.ownterminal.app.auth.ClockWrong
import uk.ownterminal.app.auth.DeviceKeyError
import uk.ownterminal.app.auth.GoogleError
import uk.ownterminal.app.auth.NotEnrolled
import uk.ownterminal.app.auth.Offline
import uk.ownterminal.app.auth.PhoneNotSupported
import uk.ownterminal.app.auth.SecurityLevel
import uk.ownterminal.app.backend.BackendException
import uk.ownterminal.app.reader.Messages
import uk.ownterminal.app.reader.TokenProblem
import uk.ownterminal.app.reader.UnknownCause
import java.io.IOException
import java.net.UnknownHostException
import java.security.ProviderException
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which advice the user gets when the reader can't get a connection token. */
class TokenProblemTest {
    @Test fun `each sign-in or server failure maps to the advice that helps`() {
        val cases = mapOf(
            null to TokenProblem.NONE,
            NotEnrolled("sts", 400, "invalid_grant") to TokenProblem.NOT_ENROLLED,
            NotEnrolled("generateIdToken", 403, "PERMISSION_DENIED") to TokenProblem.NOT_ENROLLED, // enrolment spreading
            NotEnrolled("config", 0, "not-configured") to TokenProblem.NOT_ENROLLED,
            PhoneNotSupported(SecurityLevel.SOFTWARE) to TokenProblem.NOT_ENROLLED,
            ClockWrong(-600) to TokenProblem.CLOCK_WRONG,
            Offline(UnknownHostException()) to TokenProblem.UNREACHABLE,
            GoogleError("sts", 503, "unknown") to TokenProblem.SERVER_REFUSED,
            DeviceKeyError(ProviderException()) to TokenProblem.SERVER_REFUSED,
            BackendException("x", serverAnswered = true, httpCode = 401) to TokenProblem.NOT_ENROLLED,
            BackendException("x", serverAnswered = true, httpCode = 403) to TokenProblem.SERVER_REFUSED,
            BackendException("x", serverAnswered = true, httpCode = 500) to TokenProblem.SERVER_REFUSED,
            BackendException("x", IOException()) to TokenProblem.UNREACHABLE,
            IllegalStateException() to TokenProblem.UNREACHABLE,
        )
        cases.forEach { (e, want) -> assertEquals(want, TokenProblem.of(e), "for $e") }
    }

    @Test fun `the reader screen says it in the owner-approved words`() {
        assertEquals(
            "This phone isn't set up for payments yet. Ask the person who set up the app.",
            Messages.tokenProblem(TokenProblem.NOT_ENROLLED),
        )
        assertEquals(
            "The phone's date or time is wrong. Turn on automatic date and time.",
            Messages.tokenProblem(TokenProblem.CLOCK_WRONG),
        )
        assertEquals(Messages.SERVER_PROBLEM, Messages.tokenProblem(TokenProblem.SERVER_REFUSED))
        assertEquals(
            "Can't reach the payment server. Check the phone's internet connection, then tap Connect.",
            Messages.tokenProblem(TokenProblem.UNREACHABLE),
        )
    }

    @Test fun `a not-sure result gives the same advice when sign-in is what stopped the check`() {
        assertEquals(Messages.NOT_ENROLLED, Messages.unknownHint(UnknownCause.NOT_ENROLLED))
        assertEquals(Messages.CLOCK_WRONG, Messages.unknownHint(UnknownCause.CLOCK_WRONG))
    }
}
