package uk.ownterminal.backend

import com.stripe.Stripe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigTest {
    private val goodToken = "a".repeat(64)

    private fun env(vararg pairs: Pair<String, String>) =
        mapOf("STRIPE_SECRET_KEY" to "rk_test_abc", "API_TOKEN" to goodToken) + pairs

    @Test
    fun `accepts restricted test key with defaults`() {
        val c = AppConfig.fromEnv(env())
        assertEquals(8080, c.port)
        assertEquals(30, c.rateLimitPerMinute)
        assertEquals(null, c.stripeLocationId)
        assertEquals("restricted test key", c.stripeKeyKind)
    }

    @Test
    fun `reads PORT and location`() {
        val c = AppConfig.fromEnv(env("PORT" to "9000", "STRIPE_LOCATION_ID" to "tml_abc"))
        assertEquals(9000, c.port)
        assertEquals("tml_abc", c.stripeLocationId)
    }

    @Test
    fun `missing key is rejected`() {
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(mapOf("API_TOKEN" to goodToken)) }
    }

    @Test
    fun `live keys are refused by default`() {
        for (k in listOf("sk_live_x", "rk_live_x")) {
            val e = assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(env("STRIPE_SECRET_KEY" to k)) }
            assertFalse(e.message!!.contains(k), "error message must not echo the key")
        }
    }

    @Test
    fun `live keys need explicit opt in`() {
        val c = AppConfig.fromEnv(env("STRIPE_SECRET_KEY" to "rk_live_x", "ALLOW_LIVE_KEYS" to "true"))
        assertEquals("restricted LIVE key", c.stripeKeyKind)
    }

    @Test
    fun `publishable or garbage keys are rejected`() {
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(env("STRIPE_SECRET_KEY" to "pk_test_x")) }
    }

    @Test
    fun `short api token is rejected`() {
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(env("API_TOKEN" to "short")) }
    }

    @Test
    fun `bad location id is rejected`() {
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(env("STRIPE_LOCATION_ID" to "loc_1")) }
    }

    @Test
    fun `toString never contains secrets`() {
        val s = AppConfig.fromEnv(env()).toString()
        assertFalse(s.contains("rk_test_abc"))
        assertFalse(s.contains(goodToken))
    }

    private val aud = "https://ownterminal-backend-test-123.europe-west2.run.app"
    private val sa = "ownterminal-test-invoker@example-project.iam.gserviceaccount.com"

    private fun idOnly(vararg pairs: Pair<String, String>) =
        mapOf("STRIPE_SECRET_KEY" to "rk_test_abc", "AUTH_AUDIENCE" to aud, "ALLOWED_INVOKERS" to sa) + pairs

    @Test
    fun `legacy token only, as before`() {
        val c = AppConfig.fromEnv(env())
        assertEquals(goodToken, c.apiToken)
        assertEquals(null, c.authAudience)
        assertEquals("auth: id-token: off, legacy-token: on", c.authSummary)
    }

    @Test
    fun `API_TOKEN is optional with ID-token auth`() {
        val c = AppConfig.fromEnv(idOnly())
        assertEquals(null, c.apiToken)
        assertEquals(aud, c.authAudience)
        assertEquals(setOf(sa), c.allowedInvokers)
        assertEquals("auth: id-token (1 invokers), legacy-token: off", c.authSummary)
    }

    @Test
    fun `both methods during the migration`() {
        val c = AppConfig.fromEnv(idOnly("API_TOKEN" to goodToken))
        assertEquals("auth: id-token (1 invokers), legacy-token: on", c.authSummary)
    }

    @Test
    fun `no auth method is refused`() {
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(mapOf("STRIPE_SECRET_KEY" to "rk_test_abc")) }
        assertFailsWith<IllegalArgumentException> {
            AppConfig.fromEnv(mapOf("STRIPE_SECRET_KEY" to "rk_test_abc", "API_TOKEN" to " ", "AUTH_AUDIENCE" to ""))
        }
    }

    @Test
    fun `audience without allow-list is refused`() {
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(idOnly("ALLOWED_INVOKERS" to "")) }
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(idOnly("ALLOWED_INVOKERS" to " , ")) }
        assertFailsWith<IllegalArgumentException> {
            AppConfig.fromEnv(env("AUTH_AUDIENCE" to aud))
        }
    }

    @Test
    fun `allow-list without audience is refused`() {
        assertFailsWith<IllegalArgumentException> { AppConfig.fromEnv(env("ALLOWED_INVOKERS" to sa)) }
    }

    @Test
    fun `audience must be an https URL without trailing slash`() {
        for (bad in listOf("http://x.run.app", "ownterminal-backend-test", "https://", "https://a b", "$aud/")) {
            assertFailsWith<IllegalArgumentException>(bad) { AppConfig.fromEnv(idOnly("AUTH_AUDIENCE" to bad)) }
        }
    }

    @Test
    fun `invokers are trimmed, lowercased and deduplicated`() {
        val other = "ownterminal-other@example-project.iam.gserviceaccount.com"
        val c = AppConfig.fromEnv(idOnly("ALLOWED_INVOKERS" to " ${sa.uppercase()} ,$other,,$sa "))
        assertEquals(setOf(sa, other), c.allowedInvokers)
    }

    @Test
    fun `only service-account emails are allowed invokers, and errors don't echo them`() {
        for (bad in listOf("someone@example.com", "not-an-email", "a@b@c.iam.gserviceaccount.com", "@x.gserviceaccount.com")) {
            val e = assertFailsWith<IllegalArgumentException>(bad) {
                AppConfig.fromEnv(idOnly("ALLOWED_INVOKERS" to bad))
            }
            assertFalse(e.message!!.contains(bad), "error message must not echo the entry")
        }
    }

    @Test
    fun `toString and auth summary never contain the token or emails`() {
        val c = AppConfig.fromEnv(idOnly("API_TOKEN" to goodToken))
        for (s in listOf(c.toString(), c.authSummary)) {
            assertFalse(s.contains(goodToken))
            assertFalse(s.contains('@'))
            assertFalse(s.contains(aud))
        }
    }

    @Test
    fun `constant time compare`() {
        assertTrue(constantTimeEquals("abc", "abc"))
        assertFalse(constantTimeEquals("abc", "abd"))
        assertFalse(constantTimeEquals("abc", "abcd"))
    }

    @Test
    fun `Stripe API version is pinned`() {
        // Changing stripe-java changes the Stripe API version. Update this deliberately,
        // after reading Stripe's API changelog, together with docs/decisions.md.
        assertEquals("2026-10-28.endive", Stripe.API_VERSION)
    }
}
