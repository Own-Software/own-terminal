package uk.ownterminal.backend

import com.google.auth.oauth2.TokenVerifier
import kotlinx.coroutines.runBlocking
import uk.ownterminal.backend.GoogleIdTokenAuth.Result.Accepted
import uk.ownterminal.backend.GoogleIdTokenAuth.Result.Rejected
import uk.ownterminal.backend.TestIdTokens.INVOKER
import uk.ownterminal.backend.TestIdTokens.NOW_S
import uk.ownterminal.backend.TestIdTokens.claims
import uk.ownterminal.backend.TestIdTokens.token
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class GoogleIdTokenAuthTest {
    private val auth = TestIdTokens.auth()

    private fun check(t: String) = runBlocking { auth.check(t) }

    private fun assertRejected(reason: String, t: String) = assertEquals(Rejected(reason), check(t))

    @Test
    fun `valid token is accepted with the service account name as principal`() =
        assertEquals(Accepted("invoker:ownterminal-test-invoker"), check(token()))

    @Test
    fun `wrong audience`() = assertRejected("aud", token(claims("aud" to "https://wrong.invalid")))

    @Test
    fun `audience with a trailing slash is a different audience`() =
        assertRejected("aud", token(claims("aud" to TestIdTokens.AUDIENCE + "/")))

    @Test
    fun `wrong issuer`() = assertRejected("iss", token(claims("iss" to "https://evil.example")))

    @Test
    fun `bare accounts google com issuer is not accepted`() =
        assertRejected("iss", token(claims("iss" to "accounts.google.com")))

    @Test
    fun `expired token`() = assertRejected("expired", token(claims("iat" to NOW_S - 7200, "exp" to NOW_S - 3600)))

    @Test
    fun `token expiring exactly now is expired`() = assertRejected("expired", token(claims("exp" to NOW_S)))

    @Test
    fun `token without exp is refused (TokenVerifier would skip the check)`() =
        assertRejected("no-exp", token(claims("exp" to null)))

    @Test
    fun `email not verified`() = assertRejected("email-unverified", token(claims("email_verified" to false)))

    @Test
    fun `email_verified missing`() = assertRejected("email-unverified", token(claims("email_verified" to null)))

    @Test
    fun `email_verified as the string true is accepted`() =
        assertEquals(Accepted("invoker:ownterminal-test-invoker"), check(token(claims("email_verified" to "true"))))

    @Test
    fun `unlisted email`() = assertRejected(
        "not-allowed",
        token(claims("email" to "someone-else@example-project.iam.gserviceaccount.com")),
    )

    @Test
    fun `missing email`() = assertRejected("not-allowed", token(claims("email" to null)))

    @Test
    fun `email comparison ignores case`() {
        assertEquals(Accepted("invoker:ownterminal-test-invoker"), check(token(claims("email" to INVOKER.uppercase()))))
        val upperList = TestIdTokens.auth(setOf(INVOKER.uppercase()))
        assertEquals(Accepted("invoker:ownterminal-test-invoker"), runBlocking { upperList.check(token()) })
    }

    @Test
    fun `alg none is refused`() = assertRejected("alg", token(alg = "none"))

    @Test
    fun `HS256 is refused`() = assertRejected("alg", token(alg = "HS256"))

    @Test
    fun `signature stripped by Cloud Run has its own reason`() {
        val t = token().substringBeforeLast('.') + "." + GoogleIdTokenAuth.STRIPPED_SIGNATURE
        assertRejected("stripped", t)
    }

    @Test
    fun `token signed by another key`() = assertRejected("sig", token(key = TestIdTokens.otherKey.private))

    @Test
    fun `tampered payload`() {
        val (h, _, s) = token().split('.')
        val forged = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"iss":"https://accounts.google.com","aud":"${TestIdTokens.AUDIENCE}","email":"$INVOKER","email_verified":true,"exp":${NOW_S + 600}}""".toByteArray())
        assertRejected("sig", "$h.$forged.$s")
    }

    @Test
    fun `garbage is malformed`() {
        for (t in listOf("", "abc", "a.b", "a.b.c.d", "abc.def.ghi", "!!!.@@@.###")) {
            assertRejected("malformed", t)
        }
    }

    @Test
    fun `verifier messages map to reason codes`() {
        // Pins TokenVerifier's wording: if a library bump rewords a message, this fails rather than the log going vague.
        val cases = mapOf(
            "Expected audience does not match" to "aud",
            "Expected issuer does not match" to "iss",
            "Token is expired" to "expired",
            "Unexpected signing algorithm: expected either RS256 or ES256" to "alg",
            "Error fetching PublicKey from certificate location" to "certs-unavailable",
            "Could not find PublicKey for provided keyId: x" to "sig",
            "Invalid signature" to "sig",
            "Error validating token" to "sig",
            "Error parsing JsonWebSignature token" to "malformed",
            "something new" to "invalid",
        )
        for ((msg, reason) in cases) {
            assertEquals(reason, GoogleIdTokenAuth.reasonFor(TokenVerifier.VerificationException(msg)), msg)
        }
    }

    @Test
    fun `empty allow-list is refused`() {
        assertFailsWith<IllegalArgumentException> { TestIdTokens.auth(emptySet()) }
    }

    @Test
    fun `results never carry the token or the email`() {
        val tokens = listOf(
            token(),
            token(claims("aud" to "https://wrong.invalid")),
            token(claims("email" to "someone-else@example-project.iam.gserviceaccount.com")),
            token(key = TestIdTokens.otherKey.private),
        )
        for (t in tokens) {
            val s = check(t).toString()
            assertFalse(s.contains(t) || s.contains('@') || s.contains("eyJ"), s)
        }
    }
}
