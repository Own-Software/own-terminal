package uk.ownterminal.backend

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Talks to Stripe test mode for real. Skipped unless STRIPE_SECRET_KEY is set
 * (from the environment or backend/.env). Refuses to run with a live key.
 */
class StripeIntegrationTest {
    @Test
    fun `creates a real test-mode connection token`() {
        val key = System.getenv("STRIPE_SECRET_KEY")
        assumeTrue(!key.isNullOrBlank(), "STRIPE_SECRET_KEY not set; skipping Stripe integration test")
        assumeTrue(key!!.startsWith("rk_test_") || key.startsWith("sk_test_"), "Not a test key; refusing to run")

        val location = System.getenv("STRIPE_LOCATION_ID")?.takeIf { it.isNotBlank() }
        val secret = StripeJavaGateway(key).createConnectionToken(location)

        assertTrue(secret.startsWith("pst_test_"), "expected a test-mode connection token")
    }
}
