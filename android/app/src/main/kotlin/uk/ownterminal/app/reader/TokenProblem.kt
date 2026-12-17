package uk.ownterminal.app.reader

import uk.ownterminal.app.auth.ClockWrong
import uk.ownterminal.app.auth.DeviceKeyError
import uk.ownterminal.app.auth.GoogleError
import uk.ownterminal.app.auth.NotEnrolled
import uk.ownterminal.app.auth.Offline
import uk.ownterminal.app.auth.PhoneNotSupported
import uk.ownterminal.app.backend.BackendException

/**
 * Why the last connection-token request failed, as far as the user can do something about it. Decides the message
 * on the reader screen and the hint on a not-sure result. Pure (no SDK types), unit-tested.
 */
enum class TokenProblem {
    /** The last request worked (or none was made yet). */
    NONE,

    /** Neither Google nor our backend could be reached: usually the phone's internet. */
    UNREACHABLE,

    /**
     * Reached, but refused or broken on the server side: Cloud Run's 403 (service closed or the budget kill switch),
     * a backend error, or a Google/Keystore error the user can't fix. "Call for help".
     */
    SERVER_REFUSED,

    /**
     * This phone's key isn't (yet) allowed: Google refuses it (not enrolled, revoked, enrolment still spreading, no
     * secure key storage, build without sign-in settings) or the backend refused a freshly fetched ID token (401
     * twice: the backend doesn't accept this phone's sign-in).
     */
    NOT_ENROLLED,

    /** The phone's clock is too far from Google's for its sign-in to be accepted. */
    CLOCK_WRONG;

    companion object {
        fun of(e: Throwable?): TokenProblem = when (e) {
            null -> NONE
            is NotEnrolled, is PhoneNotSupported -> NOT_ENROLLED
            is ClockWrong -> CLOCK_WRONG
            is Offline -> UNREACHABLE
            is GoogleError, is DeviceKeyError -> SERVER_REFUSED
            is BackendException -> when {
                e.httpCode == 401 -> NOT_ENROLLED
                e.serverAnswered -> SERVER_REFUSED
                else -> UNREACHABLE
            }
            else -> UNREACHABLE
        }
    }
}
