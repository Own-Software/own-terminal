package uk.ownterminal.backend

/**
 * Backend configuration, read from environment variables only.
 * The Stripe key never appears in logs, toString(), or error messages; nor do the API token or invoker emails.
 */
class AppConfig(
    val stripeSecretKey: String,
    /** Legacy static bearer token (migration only). Null = the legacy provider isn't registered. */
    val apiToken: String? = null,
    val port: Int = 8080,
    /** Optional `tml_...`: scopes connection tokens to this Terminal Location. */
    val stripeLocationId: String? = null,
    /** Max authenticated API calls per minute, per principal. */
    val rateLimitPerMinute: Int = 30,
    /** Expected `aud` of Google ID tokens: the service URL. Null = ID-token auth off. */
    val authAudience: String? = null,
    /** Invoker service-account emails (lowercase) whose Google ID tokens are accepted. */
    val allowedInvokers: Set<String> = emptySet(),
) {
    /** Human-readable key kind for startup logs, e.g. "restricted test key". Never the key itself. */
    val stripeKeyKind: String
        get() = when {
            stripeSecretKey.startsWith("rk_test_") -> "restricted test key"
            stripeSecretKey.startsWith("sk_test_") -> "standard test key"
            stripeSecretKey.startsWith("rk_live_") -> "restricted LIVE key"
            stripeSecretKey.startsWith("sk_live_") -> "standard LIVE key"
            else -> "unknown key type"
        }

    /** The one auth line logged at startup. No token, no emails. */
    val authSummary: String
        get() {
            val id = if (authAudience != null) "id-token (${allowedInvokers.size} invokers)" else "id-token: off"
            return "auth: $id, legacy-token: ${if (apiToken != null) "on" else "off"}"
        }

    override fun toString(): String =
        "AppConfig(port=$port, stripeKey=<$stripeKeyKind>, apiToken=${if (apiToken != null) "<redacted>" else "none"}, " +
            "stripeLocationId=$stripeLocationId, rateLimitPerMinute=$rateLimitPerMinute, " +
            "authAudience=${if (authAudience != null) "<set>" else "none"}, allowedInvokers=${allowedInvokers.size})"

    companion object {
        const val MIN_API_TOKEN_LENGTH = 32

        /** Service-account emails only: the allow-list is for invoker SAs, never people's accounts. */
        private val SERVICE_ACCOUNT_EMAIL = Regex("^[a-z0-9][a-z0-9._-]*@[a-z0-9][a-z0-9.-]*\\.gserviceaccount\\.com$")

        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            val key = env["STRIPE_SECRET_KEY"]?.trim().orEmpty()
            val allowLive = env["ALLOW_LIVE_KEYS"] == "true"

            val config = AppConfig(
                stripeSecretKey = key,
                apiToken = env["API_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() },
                port = env["PORT"]?.toIntOrNull() ?: 8080,
                stripeLocationId = env["STRIPE_LOCATION_ID"]?.trim()?.takeIf { it.isNotEmpty() },
                rateLimitPerMinute = env["RATE_LIMIT_PER_MINUTE"]?.toIntOrNull() ?: 30,
                authAudience = env["AUTH_AUDIENCE"]?.trim()?.takeIf { it.isNotEmpty() },
                allowedInvokers = parseInvokers(env["ALLOWED_INVOKERS"]),
            )
            config.validate(allowLive)
            return config
        }

        /** Comma-separated; trimmed, lowercased, empty entries dropped. Checked in [validate]. */
        internal fun parseInvokers(raw: String?): Set<String> =
            raw.orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    }

    fun validate(allowLive: Boolean = false) {
        require(stripeSecretKey.isNotEmpty()) {
            "STRIPE_SECRET_KEY is not set. Put a restricted test key (rk_test_...) in backend/.env."
        }
        require(
            stripeSecretKey.startsWith("rk_test_") || stripeSecretKey.startsWith("sk_test_") ||
                (allowLive && (stripeSecretKey.startsWith("rk_live_") || stripeSecretKey.startsWith("sk_live_")))
        ) {
            "STRIPE_SECRET_KEY must be a Stripe test key (rk_test_ or sk_test_). Got: $stripeKeyKind. " +
                "Live keys are refused unless ALLOW_LIVE_KEYS=true (owner approval required)."
        }
        require(authAudience != null || apiToken != null) {
            "No auth method configured: set AUTH_AUDIENCE + ALLOWED_INVOKERS (Google ID tokens) and/or API_TOKEN."
        }
        require(apiToken == null || apiToken.length >= MIN_API_TOKEN_LENGTH) {
            "API_TOKEN must be at least $MIN_API_TOKEN_LENGTH characters. Generate one with: openssl rand -hex 32"
        }
        if (authAudience != null) {
            require(allowedInvokers.isNotEmpty()) {
                "AUTH_AUDIENCE is set but ALLOWED_INVOKERS is empty: no ID token could ever be accepted."
            }
            require(authAudience.startsWith("https://") && authAudience.length > 8 && authAudience.none { it.isWhitespace() }) {
                "AUTH_AUDIENCE must be the service's https URL, e.g. https://<service>-<number>.<region>.run.app"
            }
            require(!authAudience.endsWith("/")) {
                "AUTH_AUDIENCE must not end with '/': the token's aud is compared exactly and Cloud Run's has no slash."
            }
        } else {
            require(allowedInvokers.isEmpty()) { "ALLOWED_INVOKERS is set but AUTH_AUDIENCE isn't." }
        }
        allowedInvokers.forEachIndexed { i, email ->
            // Position only, never the value: logs must not carry emails.
            require(SERVICE_ACCOUNT_EMAIL.matches(email)) {
                "ALLOWED_INVOKERS entry #${i + 1} is not a lowercase service-account email (...@....gserviceaccount.com)."
            }
        }
        require(stripeLocationId == null || stripeLocationId.startsWith("tml_")) {
            "STRIPE_LOCATION_ID must look like tml_..."
        }
        require(rateLimitPerMinute > 0) { "RATE_LIMIT_PER_MINUTE must be positive" }
    }
}
