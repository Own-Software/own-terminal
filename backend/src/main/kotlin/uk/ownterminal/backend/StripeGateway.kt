package uk.ownterminal.backend

import com.stripe.StripeClient
import com.stripe.param.terminal.ConnectionTokenCreateParams

/**
 * The only Stripe operations the backend performs. Tests replace this with a fake,
 * so no test (other than the opt-in integration test) talks to Stripe.
 */
interface StripeGateway {
    /** Returns a Terminal connection token secret (`pst_test_...` in test mode). */
    fun createConnectionToken(locationId: String?): String
}

class StripeJavaGateway(apiKey: String) : StripeGateway {
    private val client: StripeClient = StripeClient.builder()
        .setApiKey(apiKey)
        .setMaxNetworkRetries(2)
        .setConnectTimeout(10_000)
        .setReadTimeout(20_000)
        .build()

    override fun createConnectionToken(locationId: String?): String {
        val params = ConnectionTokenCreateParams.builder()
            .apply { if (locationId != null) setLocation(locationId) }
            .build()
        return client.v1().terminal().connectionTokens().create(params).secret
    }
}
