package uk.ownterminal.backend

import com.google.api.client.util.Clock
import com.google.auth.http.HttpTransportFactory
import com.google.auth.oauth2.TokenVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.PublicKey
import kotlin.coroutines.cancellation.CancellationException

/**
 * Checks a Google-signed ID token (from IAM Credentials `generateIdToken` for an invoker service account).
 *
 * [TokenVerifier] checks the signature against Google's published certs (cached for 1 h per verifier, so keep one
 * instance), `aud` and `iss` (exact match) and `exp`. This class adds what TokenVerifier leaves out: a missing `exp`
 * (TokenVerifier skips the check then), `email_verified == true`, `email` in the allow-list, and a signature that
 * Cloud Run removed (`X-Serverless-Authorization` behaviour), which gets its own reason code.
 *
 * Results carry short reason codes only. Nothing here logs or returns the token or the email.
 */
class GoogleIdTokenAuth internal constructor(
    private val verifier: TokenVerifier,
    allowedInvokers: Set<String>,
) {
    private val allowed: Set<String> = allowedInvokers.map { it.lowercase() }.toSet()

    init {
        require(allowed.isNotEmpty()) { "at least one allowed invoker is required" }
    }

    sealed interface Result {
        /** [principal] is `invoker:<service account name>`, the part of the email before '@'. */
        data class Accepted(val principal: String) : Result

        data class Rejected(val reason: String) : Result
    }

    suspend fun check(token: String): Result {
        val parts = token.split('.')
        if (parts.size != 3) return Result.Rejected(MALFORMED)
        if (parts[2] == STRIPPED_SIGNATURE) return Result.Rejected(STRIPPED)

        val jws = try {
            // Signature check may fetch Google's certs over HTTP: keep it off the request threads.
            withContext(Dispatchers.IO) { verifier.verify(token) }
        } catch (e: TokenVerifier.VerificationException) {
            return Result.Rejected(reasonFor(e))
        } catch (e: CancellationException) {
            throw e // the call was cancelled (client gone, shutdown): not a bad token, and must not be swallowed
        } catch (e: Exception) {
            // JsonWebSignature.parse throws IllegalArgumentException etc. for tokens that aren't valid JWS.
            return Result.Rejected(MALFORMED)
        }

        val payload = jws.payload
        if (payload.expirationTimeSeconds == null) return Result.Rejected(NO_EXP)
        val verified = when (val v = payload["email_verified"]) {
            is Boolean -> v
            is String -> v == "true"
            else -> false
        }
        if (!verified) return Result.Rejected(EMAIL_UNVERIFIED)
        val email = (payload["email"] as? String)?.lowercase()
        if (email == null || email !in allowed) return Result.Rejected(NOT_ALLOWED)
        return Result.Accepted("invoker:" + email.substringBefore('@'))
    }

    companion object {
        /** The `iss` of a `generateIdToken` token (measured on a real token; the bare `accounts.google.com` form isn't used). */
        const val GOOGLE_ISSUER = "https://accounts.google.com"

        /** What Cloud Run puts in place of the signature of a token it passes on from `X-Serverless-Authorization`. */
        const val STRIPPED_SIGNATURE = "SIGNATURE_REMOVED_BY_GOOGLE"

        const val MALFORMED = "malformed"
        const val STRIPPED = "stripped"
        const val AUD = "aud"
        const val ISS = "iss"
        const val EXPIRED = "expired"
        const val NO_EXP = "no-exp"
        const val ALG = "alg"
        const val SIG = "sig"
        const val CERTS_UNAVAILABLE = "certs-unavailable"
        const val EMAIL_UNVERIFIED = "email-unverified"
        const val NOT_ALLOWED = "not-allowed"
        const val INVALID = "invalid"

        /**
         * Production verifier: Google's certs from their well-known location. [publicKey], [clock] and
         * [transportFactory] are for tests: a key generated in the test (with it set, no certs are fetched), a fixed
         * time, and a fake HTTP transport that serves the certs (the real cert path, without the network).
         */
        fun create(
            audience: String,
            allowedInvokers: Set<String>,
            publicKey: PublicKey? = null,
            clock: Clock? = null,
            transportFactory: HttpTransportFactory? = null,
        ): GoogleIdTokenAuth {
            val b = TokenVerifier.newBuilder().setAudience(audience).setIssuer(GOOGLE_ISSUER)
            if (publicKey != null) b.setPublicKey(publicKey)
            if (clock != null) b.setClock(clock)
            if (transportFactory != null) b.setHttpTransportFactory(transportFactory)
            return GoogleIdTokenAuth(b.build(), allowedInvokers)
        }

        /**
         * TokenVerifier signals every failure with the same exception type; the message is the only distinction.
         * GoogleIdTokenAuthTest pins this mapping, so a library bump that rewords a message fails the tests.
         */
        internal fun reasonFor(e: TokenVerifier.VerificationException): String {
            val m = e.message.orEmpty()
            return when {
                m.startsWith("Expected audience") -> AUD
                m.startsWith("Expected issuer") -> ISS
                m.startsWith("Token is expired") -> EXPIRED
                m.startsWith("Unexpected signing algorithm") || m.startsWith("Unknown algorithm") -> ALG
                m.startsWith("Error fetching PublicKey") -> CERTS_UNAVAILABLE
                m.startsWith("Could not find PublicKey") || m.startsWith("Invalid signature") ||
                    m.startsWith("Error validating token") -> SIG
                m.startsWith("Error parsing") -> MALFORMED
                else -> INVALID
            }
        }
    }
}
