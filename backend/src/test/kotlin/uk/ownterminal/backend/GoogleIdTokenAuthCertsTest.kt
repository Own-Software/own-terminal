package uk.ownterminal.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import uk.ownterminal.backend.FakeGoogleCerts.Companion.GOOGLE_CERTS_URL
import uk.ownterminal.backend.GoogleIdTokenAuth.Result.Accepted
import uk.ownterminal.backend.GoogleIdTokenAuth.Result.Rejected
import uk.ownterminal.backend.TestIdTokens.INVOKER
import uk.ownterminal.backend.TestIdTokens.googleKey
import uk.ownterminal.backend.TestIdTokens.otherKey
import uk.ownterminal.backend.TestIdTokens.token
import java.io.IOException
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The production cert path: no public key is pinned, so TokenVerifier fetches Google's JWK set (from a fake
 * transport, see [FakeGoogleCerts]), caches it and picks the key by the token's `kid`.
 */
class GoogleIdTokenAuthCertsTest {
    private val accepted = Accepted("invoker:ownterminal-test-invoker")

    private val certs = FakeGoogleCerts(
        mapOf("test-kid" to googleKey.public as RSAPublicKey, "other-kid" to otherKey.public as RSAPublicKey),
    )

    /** A fresh verifier (so a fresh cert cache) on [certs], as [GoogleIdTokenAuth.create] builds it for production. */
    private val auth = GoogleIdTokenAuth.create(
        TestIdTokens.AUDIENCE,
        setOf(INVOKER),
        clock = TestIdTokens.clock,
        transportFactory = certs,
    )

    private fun check(t: String) = runBlocking { auth.check(t) }

    @Test
    fun `fetches Google's certs and accepts a token whose kid is in them`() {
        assertEquals(accepted, check(token()))
        assertEquals(listOf(GOOGLE_CERTS_URL), certs.requests)
    }

    @Test
    fun `the kid picks the key`() {
        assertEquals(accepted, check(token(key = otherKey.private, kid = "other-kid")))
        // Signed by a key Google publishes, but not the one its kid names.
        assertEquals(Rejected("sig"), check(token(key = otherKey.private, kid = "test-kid")))
        assertEquals(Rejected("sig"), check(token(key = googleKey.private, kid = "other-kid")))
    }

    @Test
    fun `a kid that isn't in Google's certs is refused`() =
        assertEquals(Rejected("sig"), check(token(kid = "rotated-away")))

    @Test
    fun `certs are fetched once and cached`() {
        repeat(3) { assertEquals(accepted, check(token())) }
        check(token(kid = "rotated-away"))
        assertEquals(1, certs.requests.size)
    }

    @Test
    fun `cert fetch failure is certs-unavailable`() {
        certs.failWith = IOException("connection refused")
        assertEquals(Rejected("certs-unavailable"), check(token()))
    }

    @Test
    fun `cert endpoint error status is certs-unavailable`() {
        // TokenVerifier retries a non-200 twice with backoff (~3 s), then gives up.
        certs.status = 503
        assertEquals(Rejected("certs-unavailable"), check(token()))
        assertEquals(3, certs.requests.size)
    }

    @Test
    fun `a failed fetch isn't cached, so the next request recovers`() {
        certs.failWith = IOException("connection refused")
        assertEquals(Rejected("certs-unavailable"), check(token()))
        certs.failWith = null
        assertEquals(accepted, check(token()))
    }

    @Test
    fun `an empty key set is certs-unavailable`() {
        certs.keys = emptyMap()
        assertEquals(Rejected("certs-unavailable"), check(token()))
    }

    @Test
    fun `cancellation during the cert fetch is rethrown, not turned into a rejection`() {
        val fetching = CountDownLatch(1)
        val release = CountDownLatch(1)
        certs.onRequest = { fetching.countDown(); release.await(10, TimeUnit.SECONDS) }
        var outcome: Any? = null
        runBlocking {
            val job = launch(Dispatchers.Default) {
                outcome = try {
                    auth.check(token())
                } catch (e: CancellationException) {
                    "cancelled"
                }
            }
            assertTrue(fetching.await(10, TimeUnit.SECONDS), "the cert fetch never started")
            job.cancel()
            release.countDown()
            job.join()
        }
        assertEquals("cancelled", outcome)
    }
}
