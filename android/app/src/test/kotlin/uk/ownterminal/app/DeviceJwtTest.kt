package uk.ownterminal.app

import uk.ownterminal.app.auth.DeviceJwt
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DeviceJwtTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun signDer(key: PrivateKey): (ByteArray) -> ByteArray = { data ->
        Signature.getInstance("SHA256withECDSA").run { initSign(key); update(data); sign() }
    }

    private val provider =
        "//iam.googleapis.com/projects/123456789/locations/global/workloadIdentityPools/ownterminal-test-devices/providers/phones"
    private val issuer = "https://ownterminal-test-devices.invalid"
    private val kid = "test-phone-c71d01700f"

    private fun jwt(now: Long = 1_800_000_000L) = DeviceJwt.create(kid, issuer, provider, now, signDer(keys.private))

    private fun decode(part: String) = String(DeviceJwt.b64urlDecode(part), Charsets.UTF_8)

    @Test fun `header and claims are what Google STS needs`() {
        val parts = jwt().split('.')
        assertEquals(3, parts.size)
        parts.forEach { assertTrue(Regex("[A-Za-z0-9_-]+").matches(it), "base64url without padding: $it") }
        assertEquals("""{"alg":"ES256","typ":"JWT","kid":"$kid"}""", decode(parts[0]))
        assertEquals(
            """{"iss":"$issuer","sub":"$kid","aud":"$provider","iat":1799999970,"exp":1800000300}""",
            decode(parts[1]),
        )
    }

    @Test fun `lifetime is 5 minutes, issued 30 s in the past`() {
        val claims = decode(jwt(now = 1000L).split('.')[1])
        assertTrue(claims.contains("\"iat\":970"))
        assertTrue(claims.contains("\"exp\":1300"))
        assertEquals(300L, DeviceJwt.LIFETIME_SECONDS)
    }

    @Test fun `signature verifies with the public key as ES256 (JOSE r and s)`() {
        repeat(20) { // different signatures have r/s of different DER lengths
            val parts = jwt().split('.')
            val sig = DeviceJwt.b64urlDecode(parts[2])
            assertEquals(64, sig.size)
            val ok = Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(keys.public)
                update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
                verify(sig)
            }
            assertTrue(ok)
        }
    }

    private fun der(r: ByteArray, s: ByteArray): ByteArray {
        val body = byteArrayOf(0x02, r.size.toByte()) + r + byteArrayOf(0x02, s.size.toByte()) + s
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    @Test fun `DER to JOSE handles 33-byte (sign byte) and 31-byte (short) integers`() {
        val r33 = byteArrayOf(0) + ByteArray(32) { 0x80.toByte() } // high bit set -> DER adds 0x00
        val s31 = ByteArray(31) { 0x11 } // top byte was zero -> DER drops it
        val jose = DeviceJwt.derToJose(der(r33, s31))
        assertContentEquals(ByteArray(32) { 0x80.toByte() }, jose.copyOfRange(0, 32))
        assertContentEquals(byteArrayOf(0) + ByteArray(31) { 0x11 }, jose.copyOfRange(32, 64))
    }

    @Test fun `DER to JOSE round-trips with the JVM's own P1363 encoding`() {
        repeat(20) {
            val data = "data $it".toByteArray()
            val derSig = signDer(keys.private)(data)
            val ok = Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(keys.public); update(data); verify(DeviceJwt.derToJose(derSig))
            }
            assertTrue(ok)
        }
    }

    @Test fun `malformed DER is refused`() {
        val good = der(ByteArray(32) { 1 }, ByteArray(32) { 2 })
        assertFailsWith<IllegalArgumentException> { DeviceJwt.derToJose(good.copyOf(good.size - 1)) }
        assertFailsWith<IllegalArgumentException> { DeviceJwt.derToJose(byteArrayOf(0x31) + good.copyOfRange(1, good.size)) }
        assertFailsWith<IllegalArgumentException> { DeviceJwt.derToJose(good + byteArrayOf(0)) }
        // 33 bytes that don't start with the sign byte: more than 256 bits.
        assertFailsWith<IllegalArgumentException> { DeviceJwt.derToJose(der(ByteArray(33) { 1 }, ByteArray(32) { 2 })) }
    }

    @Test fun `fixed32 pads and strips to exactly 32 bytes`() {
        assertEquals(32, DeviceJwt.fixed32(BigInteger.ONE).size)
        assertEquals(32, DeviceJwt.fixed32(BigInteger.TWO.pow(256) - BigInteger.ONE).size)
        assertFailsWith<IllegalArgumentException> { DeviceJwt.fixed32(BigInteger.TWO.pow(256)) }
    }

    @Test fun `JSON strings are escaped`() {
        assertEquals("\"a\\\"b\\\\c\\u000a\"", DeviceJwt.jsonString("a\"b\\c\n"))
    }
}
