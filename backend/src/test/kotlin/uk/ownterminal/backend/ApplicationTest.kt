package uk.ownterminal.backend

import com.stripe.exception.ApiConnectionException
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val TOKEN = "test-api-token-0123456789abcdef0123456789abcdef"

/** Mocked Stripe client: records calls, returns a canned secret or throws. */
class FakeStripeGateway(
    private val secret: String = "pst_test_fake_secret",
    private val failWith: Exception? = null,
) : StripeGateway {
    val calls = mutableListOf<String?>()

    override fun createConnectionToken(locationId: String?): String {
        calls += locationId
        failWith?.let { throw it }
        return secret
    }
}

class ApplicationTest {
    private fun config(rateLimit: Int = 30, location: String? = null) = AppConfig(
        stripeSecretKey = "rk_test_not_a_real_key",
        apiToken = TOKEN,
        stripeLocationId = location,
        rateLimitPerMinute = rateLimit,
    )

    /** ID-token auth on; the legacy token only if [legacy]. */
    private fun idConfig(legacy: Boolean, rateLimit: Int = 30) = AppConfig(
        stripeSecretKey = "rk_test_not_a_real_key",
        apiToken = if (legacy) TOKEN else null,
        rateLimitPerMinute = rateLimit,
        authAudience = TestIdTokens.AUDIENCE,
        allowedInvokers = setOf(TestIdTokens.INVOKER),
    )

    private fun withApp(
        stripe: StripeGateway = FakeStripeGateway(),
        cfg: AppConfig = config(),
        auth: GoogleIdTokenAuth? = if (cfg.authAudience != null) TestIdTokens.auth() else null,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        application { module(cfg, stripe, auth) }
        block()
    }

    @Test
    fun `health is public`() = withApp {
        val res = client.get("/health")
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("""{"status":"ok"}""", res.bodyAsText())
    }

    @Test
    fun `connection token without auth is 401 and does not call Stripe`() {
        val fake = FakeStripeGateway()
        withApp(stripe = fake) {
            val res = client.post("/connection_token")
            assertEquals(HttpStatusCode.Unauthorized, res.status)
        }
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun `connection token with wrong token is 401`() = withApp {
        val res = client.post("/connection_token") { bearerAuth("wrong-token") }
        assertEquals(HttpStatusCode.Unauthorized, res.status)
    }

    @Test
    fun `connection token with valid token returns secret and no-store`() = withApp {
        val res = client.post("/connection_token") { bearerAuth(TOKEN) }
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("""{"secret":"pst_test_fake_secret"}""", res.bodyAsText())
        assertEquals("no-store", res.headers[HttpHeaders.CacheControl])
        assertTrue(res.headers[HttpHeaders.XRequestId]!!.isNotBlank())
    }

    @Test
    fun `connection token is scoped to the configured location`() {
        val fake = FakeStripeGateway()
        withApp(stripe = fake, cfg = config(location = "tml_123")) {
            client.post("/connection_token") { bearerAuth(TOKEN) }
        }
        assertEquals(listOf<String?>("tml_123"), fake.calls)
    }

    @Test
    fun `GET on connection token is not allowed`() = withApp {
        val res = client.get("/connection_token") { bearerAuth(TOKEN) }
        assertFalse(res.status.isSuccess())
    }

    @Test
    fun `Stripe failure maps to 502 without leaking details`() =
        withApp(stripe = FakeStripeGateway(failWith = ApiConnectionException("boom rk_test_secretpart"))) {
            val res = client.post("/connection_token") { bearerAuth(TOKEN) }
            assertEquals(HttpStatusCode.BadGateway, res.status)
            val body = res.bodyAsText()
            assertEquals("""{"error":"stripe_error"}""", body)
            assertFalse(body.contains("rk_test"))
        }

    @Test
    fun `unexpected failure maps to 500`() =
        withApp(stripe = FakeStripeGateway(failWith = IllegalStateException("x"))) {
            val res = client.post("/connection_token") { bearerAuth(TOKEN) }
            assertEquals(HttpStatusCode.InternalServerError, res.status)
            assertEquals("""{"error":"internal_error"}""", res.bodyAsText())
        }

    @Test
    fun `rate limit returns 429 once the bucket is empty`() = withApp(cfg = config(rateLimit = 3)) {
        repeat(3) {
            assertEquals(HttpStatusCode.OK, client.post("/connection_token") { bearerAuth(TOKEN) }.status)
        }
        val res = client.post("/connection_token") { bearerAuth(TOKEN) }
        assertEquals(HttpStatusCode.TooManyRequests, res.status)
    }

    @Test
    fun `failed auth does not drain the rate limit`() = withApp {
        repeat(40) {
            val res = client.post("/connection_token") { bearerAuth("wrong-token-$it") }
            assertEquals(HttpStatusCode.Unauthorized, res.status, "wrong-token request #${it + 1}")
        }
        repeat(3) {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/connection_token").status, "no-token request")
        }
        val res = client.post("/connection_token") { bearerAuth(TOKEN) }
        assertEquals(HttpStatusCode.OK, res.status)
    }

    @Test
    fun `31st valid request in a minute is 429 with Retry-After`() = withApp {
        repeat(30) {
            val res = client.post("/connection_token") { bearerAuth(TOKEN) }
            assertEquals(HttpStatusCode.OK, res.status, "valid request #${it + 1}")
        }
        val res = client.post("/connection_token") { bearerAuth(TOKEN) }
        assertEquals(HttpStatusCode.TooManyRequests, res.status)
        assertEquals("""{"error":"rate_limited"}""", res.bodyAsText())
        val retryAfter = res.headers[HttpHeaders.RetryAfter]
        assertTrue(retryAfter != null && retryAfter.toLong() in 1..60, "Retry-After was $retryAfter")
    }

    // ---- Google ID tokens ----

    @Test
    fun `valid ID token returns a connection token`() = withApp(cfg = idConfig(legacy = true)) {
        val res = client.post("/connection_token") { bearerAuth(TestIdTokens.token()) }
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("""{"secret":"pst_test_fake_secret"}""", res.bodyAsText())
    }

    @Test
    fun `invalid ID tokens are 401 and never call Stripe`() {
        val fake = FakeStripeGateway()
        withApp(stripe = fake, cfg = idConfig(legacy = true)) {
            val bad = listOf(
                TestIdTokens.token(TestIdTokens.claims("aud" to "https://wrong.invalid")),
                TestIdTokens.token(TestIdTokens.claims("exp" to TestIdTokens.NOW_S - 1)),
                TestIdTokens.token(TestIdTokens.claims("email" to "x@example-project.iam.gserviceaccount.com")),
                TestIdTokens.token(alg = "none"),
                TestIdTokens.token(key = TestIdTokens.otherKey.private),
                "junk.junk.junk",
            )
            for (t in bad) assertEquals(HttpStatusCode.Unauthorized, client.post("/connection_token") { bearerAuth(t) }.status)
        }
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun `legacy token is accepted alongside ID tokens while configured`() = withApp(cfg = idConfig(legacy = true)) {
        assertEquals(HttpStatusCode.OK, client.post("/connection_token") { bearerAuth(TOKEN) }.status)
        assertEquals(HttpStatusCode.OK, client.post("/connection_token") { bearerAuth(TestIdTokens.token()) }.status)
    }

    @Test
    fun `legacy token is refused when API_TOKEN is not set`() = withApp(cfg = idConfig(legacy = false)) {
        assertEquals(HttpStatusCode.Unauthorized, client.post("/connection_token") { bearerAuth(TOKEN) }.status)
        assertEquals(HttpStatusCode.OK, client.post("/connection_token") { bearerAuth(TestIdTokens.token()) }.status)
    }

    @Test
    fun `failed ID-token auth does not drain the rate limit`() = withApp(cfg = idConfig(legacy = true)) {
        val wrongAud = TestIdTokens.token(TestIdTokens.claims("aud" to "https://wrong.invalid"))
        repeat(40) {
            val t = if (it % 2 == 0) wrongAud else "wrong-token-$it"
            assertEquals(HttpStatusCode.Unauthorized, client.post("/connection_token") { bearerAuth(t) }.status)
        }
        assertEquals(HttpStatusCode.OK, client.post("/connection_token") { bearerAuth(TestIdTokens.token()) }.status)
    }

    @Test
    fun `each principal has its own bucket`() = withApp(cfg = idConfig(legacy = true, rateLimit = 2)) {
        repeat(2) { assertEquals(HttpStatusCode.OK, client.post("/connection_token") { bearerAuth(TOKEN) }.status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/connection_token") { bearerAuth(TOKEN) }.status)
        val id = TestIdTokens.token()
        repeat(2) { assertEquals(HttpStatusCode.OK, client.post("/connection_token") { bearerAuth(id) }.status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/connection_token") { bearerAuth(id) }.status)
    }

    @Test
    fun `logs carry reason codes and principals but never tokens or emails`() {
        val good = TestIdTokens.token()
        val wrongAud = TestIdTokens.token(TestIdTokens.claims("aud" to "https://wrong.invalid"))
        val unlisted = TestIdTokens.token(TestIdTokens.claims("email" to "intruder@example-project.iam.gserviceaccount.com"))
        val stripped = good.substringBeforeLast('.') + "." + GoogleIdTokenAuth.STRIPPED_SIGNATURE
        val sent = listOf(good, wrongAud, unlisted, stripped, TOKEN, "wrong-legacy-token-value-0123456789")
        val lines = captureLogs {
            withApp(cfg = idConfig(legacy = true)) {
                for (t in sent) client.post("/connection_token") { bearerAuth(t) }
            }
        }
        val all = lines.joinToString("\n")
        for (t in sent) {
            assertFalse(all.contains(t), "a token leaked into the logs")
            assertFalse(all.contains(t.substringBefore('.')), "a token part leaked into the logs")
        }
        assertFalse(all.contains('@'), "an email leaked into the logs:\n$all")
        assertFalse(all.contains("eyJ"), "a JWT fragment leaked into the logs")
        for (reason in listOf("reason=aud", "reason=not-allowed", "reason=stripped", "reason=mismatch")) {
            assertTrue(all.contains(reason), "missing $reason in:\n$all")
        }
        assertTrue(all.contains("-> 200 (invoker:ownterminal-test-invoker)"), all)
        assertTrue(all.contains("-> 200 (legacy)"), all)
        // A legacy token sent while ID-token auth is on must not also log an ID-token rejection.
        assertEquals(4, lines.count { "auth rejected" in it }, all)
    }

    @Test
    fun `Google's certs unavailable is 401 certs-unavailable and never calls Stripe`() {
        val fake = FakeStripeGateway()
        val certs = FakeGoogleCerts(emptyMap()).apply { failWith = java.io.IOException("connection refused") }
        val auth = GoogleIdTokenAuth.create(
            TestIdTokens.AUDIENCE,
            setOf(TestIdTokens.INVOKER),
            clock = TestIdTokens.clock,
            transportFactory = certs,
        )
        val lines = captureLogs {
            withApp(stripe = fake, cfg = idConfig(legacy = false), auth = auth) {
                val res = client.post("/connection_token") { bearerAuth(TestIdTokens.token()) }
                assertEquals(HttpStatusCode.Unauthorized, res.status)
            }
        }
        assertTrue(fake.calls.isEmpty())
        assertEquals(listOf(FakeGoogleCerts.GOOGLE_CERTS_URL), certs.requests)
        assertTrue(lines.any { "auth rejected: provider=google-id reason=certs-unavailable" in it }, lines.joinToString("\n"))
    }

    @Test
    fun `module refuses an ID-token config without a verifier`() {
        assertFailsWith<IllegalArgumentException> {
            testApplication {
                application { module(idConfig(legacy = true), FakeStripeGateway(), null) }
                client.get("/health")
            }
        }
    }
}

private fun HttpStatusCode.isSuccess() = value in 200..299
