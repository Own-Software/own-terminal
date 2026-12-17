package uk.ownterminal.backend

import com.google.api.client.http.HttpTransport
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.auth.http.HttpTransportFactory
import java.io.IOException
import java.math.BigInteger
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Google's cert endpoint, faked at the HTTP transport: [TokenVerifier][com.google.auth.oauth2.TokenVerifier] fetches,
 * parses and caches the JWK set itself and looks the token's `kid` up in it, exactly as in production, but the
 * request never leaves the JVM. Serves [keys] (kid -> RSA public key) as a JWK set, or fails with [failWith] or a
 * non-200 [status]. [onRequest] runs inside each fetch (on the verifier's thread), e.g. to block it.
 */
class FakeGoogleCerts(
    @Volatile var keys: Map<String, RSAPublicKey>,
) : HttpTransportFactory {
    /** Every URL fetched, in order. */
    val requests: MutableList<String> = CopyOnWriteArrayList()

    @Volatile var failWith: IOException? = null

    @Volatile var status: Int = 200

    @Volatile var onRequest: () -> Unit = {}

    override fun create(): HttpTransport = object : MockHttpTransport() {
        override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
            object : MockLowLevelHttpRequest(url) {
                override fun execute(): LowLevelHttpResponse {
                    requests += url
                    onRequest()
                    failWith?.let { throw it }
                    return MockLowLevelHttpResponse()
                        .setStatusCode(status)
                        .setContentType("application/json; charset=UTF-8")
                        .setContent(jwks())
                }
            }
    }

    fun jwks(): String = keys.entries.joinToString(",", """{"keys":[""", "]}") { (kid, k) ->
        """{"kty":"RSA","alg":"RS256","use":"sig","kid":"$kid","n":"${b64(k.modulus)}","e":"${b64(k.publicExponent)}"}"""
    }

    private fun b64(i: BigInteger): String {
        val bytes = i.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        /** Where TokenVerifier fetches Google's RS256 certs by default (what the production verifier uses). */
        const val GOOGLE_CERTS_URL = "https://www.googleapis.com/oauth2/v3/certs"
    }
}
