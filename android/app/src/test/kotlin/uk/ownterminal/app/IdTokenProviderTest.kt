package uk.ownterminal.app

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import uk.ownterminal.app.auth.DeviceJwt
import uk.ownterminal.app.auth.GoogleError
import uk.ownterminal.app.auth.IdTokenProvider
import uk.ownterminal.app.auth.NotEnrolled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdTokenProviderTest {
    private var now = 1_800_000_000_000L
    private var fetches = 0

    /** An unsigned JWT-shaped token that expires [lifetimeS] after "now"; numbered so each fetch is distinguishable. */
    private fun token(lifetimeS: Long = 3600): String {
        fetches++
        val exp = now / 1000 + lifetimeS
        val payload = DeviceJwt.b64url("""{"iss":"https://accounts.google.com","n":$fetches,"exp":$exp}""".toByteArray())
        return "eyJhbGciOiJSUzI1NiJ9.$payload.sig$fetches"
    }

    private fun provider(fetch: suspend () -> String = { token() }) = IdTokenProvider(fetch, nowMillis = { now })

    @Test fun `each fetch logs its timing or error codes, never the token`() = runTest {
        val lines = mutableListOf<String>()
        IdTokenProvider({ token() }, nowMillis = { now }, log = { lines += it }).token()
        val refused = IdTokenProvider({ throw NotEnrolled("sts", 400, "invalid_grant") }, log = { lines += it })
        assertFailsWith<NotEnrolled> { refused.token() }
        assertEquals(2, lines.size, lines.toString())
        kotlin.test.assertTrue(lines[0].startsWith("ID token: renewed in ") && lines[0].endsWith("valid 60 min"), lines[0])
        kotlin.test.assertTrue(lines[1].startsWith("ID token: failed after ") && "invalid_grant" in lines[1], lines[1])
        kotlin.test.assertTrue(lines.none { "eyJ" in it || "sig" in it }, lines.toString())
    }

    @Test fun `a token is reused while more than 5 minutes are left`() = runTest {
        val p = provider()
        val first = p.token()
        now += 54 * 60_000L // 6 minutes left
        assertEquals(first, p.token())
        assertEquals(1, fetches)
    }

    @Test fun `a token with less than 5 minutes left is replaced`() = runTest {
        val p = provider()
        val first = p.token()
        now += 55 * 60_000L + 1 // just under 5 minutes left
        val second = p.token()
        assertEquals(2, fetches)
        assert(first != second)
        assertEquals(second, p.token())
    }

    @Test fun `concurrent callers share one fetch`() = runTest {
        val p = provider {
            delay(1000) // STS + generateIdToken take a while
            token()
        }
        val tokens = List(10) { async { p.token() } }.awaitAll()
        assertEquals(1, fetches)
        assertEquals(1, tokens.toSet().size)
    }

    @Test fun `invalidate makes the next call fetch a new token`() = runTest {
        val p = provider()
        val first = p.token()
        p.invalidate()
        val second = p.token()
        assertEquals(2, fetches)
        assert(first != second)
    }

    @Test fun `invalidate with a token that was already replaced keeps the newer one`() = runTest {
        val p = provider()
        val old = p.token()
        p.invalidate(old)
        val newer = p.token()
        p.invalidate(old) // a late 401 for the old token
        assertEquals(newer, p.token())
        assertEquals(2, fetches)
    }

    @Test fun `a failed fetch isn't remembered`() = runTest {
        var fail = true
        val p = provider {
            if (fail) throw NotEnrolled("sts", 400, "invalid_grant")
            token()
        }
        assertFailsWith<NotEnrolled> { p.token() }
        fail = false
        p.token()
        assertEquals(1, fetches)
    }

    @Test fun `a token without exp is refused`() = runTest {
        val p = provider { "eyJhbGciOiJSUzI1NiJ9.${DeviceJwt.b64url("{}".toByteArray())}.sig" }
        assertFailsWith<GoogleError> { p.token() }
    }

    @Test fun `expiry is read from the payload`() {
        val t = token(lifetimeS = 3600)
        assertEquals(now + 3_600_000L, IdTokenProvider.expiryMillis(t))
        assertNull(IdTokenProvider.expiryMillis("not-a-jwt"))
        assertNull(IdTokenProvider.expiryMillis("a.!!!.c"))
    }
}
