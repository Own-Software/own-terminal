package uk.ownterminal.app

import uk.ownterminal.app.auth.DeviceKeys
import uk.ownterminal.app.auth.SecurityLevel
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The kid and enrol file must be exactly what `infra/jwks.py` recomputes at enrolment, or `mode.sh enrol` refuses
 * the phone. Every expected value here was computed with infra/jwks.py (2026-11-24).
 */
class DeviceKeyTest {
    // The P-256 base point G (the public key of private key 1): a fixed, valid public key.
    private val gx = BigInteger("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16)
    private val gy = BigInteger("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16)

    // jwks.b64url_encode of the coordinates, jwks.kid_suffix and jwks.thumbprint of {kty, crv, x, y}.
    private val x = "axfR8uEsQkf4vOblY6RA8ncDfYEt6zOg9KE5RdiYwpY"
    private val y = "T-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU"

    private fun publicKey(): ECPublicKey {
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(gx, gy), params)) as ECPublicKey
    }

    @Test fun `kid suffix is the first 10 hex chars of the RFC 7638 thumbprint digest, as jwks py computes it`() {
        assertEquals("""{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}""", DeviceKeys.thumbprintInput(x, y))
        assertEquals("c71d01700f", DeviceKeys.kidSuffix(x, y))
        assertEquals("test-phone-c71d01700f", DeviceKeys.kid("Test Phone", x, y))
    }

    @Test fun `public JWK from a Java EC key matches the jwks py vector`() {
        val jwk = DeviceKeys.publicJwk(publicKey(), "Test Phone")
        assertEquals(x, jwk.x)
        assertEquals(y, jwk.y)
        assertEquals("test-phone-c71d01700f", jwk.kid)
        assertEquals(
            """{"kty":"EC","crv":"P-256","alg":"ES256","use":"sig","kid":"test-phone-c71d01700f","x":"$x","y":"$y"}""",
            jwk.toJson(),
        )
    }

    @Test fun `model slug follows jwks model_slug`() {
        // python3 infra/jwks.py slug MODEL, for each of these.
        val vectors = mapOf(
            "Test Phone" to "test-phone",
            "TP-100F" to "tp-100f",
            "" to "phone",
            "!!!" to "phone",
            "  --Generic Phone Ultra (5G)--  " to "generic-phone-ultra-5g",
            "A Very Long Model Name With Many Words 12345" to "a-very-long-model-name-with-m",
            "abcdefghijklmnopqrstuvwxyz12-x" to "abcdefghijklmnopqrstuvwxyz12", // cut to 29, then the "-" trimmed
            "X".repeat(64) to "x".repeat(29),
        )
        vectors.forEach { (model, slug) -> assertEquals(slug, DeviceKeys.slug(model), "slug of '$model'") }
    }

    @Test fun `model text is made printable ASCII, 1 to 64 chars, as the enrol file requires`() {
        assertEquals("Test Phone", DeviceKeys.cleanModel("Test Phone"))
        assertEquals("Caf? ?", DeviceKeys.cleanModel("Café \u0007"))
        assertEquals("unknown", DeviceKeys.cleanModel(null))
        assertEquals("unknown", DeviceKeys.cleanModel("   "))
        assertEquals(64, DeviceKeys.cleanModel("M".repeat(100)).length)
    }

    @Test fun `enrol file has exactly the members jwks py read_enrol accepts`() {
        // `python3 infra/jwks.py enrol-file FILE debug OUT` accepts this exact text and prints
        // "test-phone-c71d01700f  Test Phone  STRONGBOX  0.2.0  xx0BcA-wMohw8atYDJOe6peGModklG2wRHBlXHMvl0M".
        val jwk = DeviceKeys.publicJwk(publicKey(), "Test Phone")
        assertEquals(
            """{"version":1,"target":"debug","model":"Test Phone","securityLevel":"STRONGBOX","appVersion":"0.2.0",""" +
                """"jwk":{"kty":"EC","crv":"P-256","alg":"ES256","use":"sig","kid":"test-phone-c71d01700f",""" +
                """"x":"$x","y":"$y"}}""",
            DeviceKeys.enrolFileJson("debug", "Test Phone", SecurityLevel.STRONGBOX, "0.2.0", jwk),
        )
    }

    @Test fun `a coordinate with leading zero bytes still takes 43 base64url chars`() {
        val small = DeviceKeys.publicJwk(
            object : ECPublicKey by publicKey() {
                override fun getW() = ECPoint(BigInteger.ONE, BigInteger.TWO)
            },
            "x",
        )
        assertEquals(43, small.x.length)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE", small.x)
    }
}
