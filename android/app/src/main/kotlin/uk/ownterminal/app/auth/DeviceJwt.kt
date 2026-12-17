package uk.ownterminal.app.auth

import java.math.BigInteger
import java.util.Base64

/**
 * The short JWT a phone signs with its device key and swaps at Google STS (Workload Identity Federation) for a
 * federated token. Pure JVM, so it is unit-tested without a phone.
 *
 * Header `{"alg":"ES256","typ":"JWT","kid":<kid>}`; payload `{"iss":<provider's issuer>,"sub":<kid>,
 * "aud":<provider's canonical name>,"iat":now-30,"exp":now+300}`. The provider has no allowed audiences, so Google
 * requires `aud` to be its full canonical name (`//iam.googleapis.com/projects/<number>/locations/global/
 * workloadIdentityPools/<pool>/providers/<provider>`), the same string as the STS `audience`. `iat` is set 30 s in
 * the past so a phone clock that is slightly fast isn't refused; the JWT lives 5 minutes.
 */
object DeviceJwt {
    const val LIFETIME_SECONDS = 300L
    const val BACKDATE_SECONDS = 30L

    /**
     * Builds and signs the JWT. [signDer] signs the bytes with SHA256withECDSA and returns the DER signature (what
     * the Android Keystore produces); it is converted to the JOSE form ES256 needs.
     */
    fun create(kid: String, issuer: String, audience: String, nowSeconds: Long, signDer: (ByteArray) -> ByteArray): String {
        val header = b64url(headerJson(kid).toByteArray(Charsets.UTF_8))
        val payload = b64url(payloadJson(kid, issuer, audience, nowSeconds).toByteArray(Charsets.UTF_8))
        val signingInput = "$header.$payload"
        val signature = derToJose(signDer(signingInput.toByteArray(Charsets.US_ASCII)))
        return "$signingInput.${b64url(signature)}"
    }

    fun headerJson(kid: String): String = """{"alg":"ES256","typ":"JWT","kid":${jsonString(kid)}}"""

    fun payloadJson(kid: String, issuer: String, audience: String, nowSeconds: Long): String =
        """{"iss":${jsonString(issuer)},"sub":${jsonString(kid)},"aud":${jsonString(audience)},""" +
            """"iat":${nowSeconds - BACKDATE_SECONDS},"exp":${nowSeconds + LIFETIME_SECONDS}}"""

    /**
     * ECDSA P-256 signature: DER `SEQUENCE { INTEGER r, INTEGER s }` -> JOSE `r || s`, each exactly 32 bytes
     * (RFC 7518 §3.4). DER integers are minimal and signed, so r or s may take 33 bytes (a leading 0x00) or fewer
     * than 32 (leading zero bytes dropped). Throws IllegalArgumentException on anything else.
     */
    fun derToJose(der: ByteArray): ByteArray {
        var i = 0
        fun byte(): Int {
            require(i < der.size) { "DER signature truncated" }
            return der[i++].toInt() and 0xff
        }
        fun length(): Int {
            val first = byte()
            return when {
                first < 0x80 -> first
                first == 0x81 -> byte().also { require(it >= 0x80) { "DER length not minimal" } }
                else -> throw IllegalArgumentException("DER length form not expected for P-256")
            }
        }
        require(byte() == 0x30) { "DER signature is not a SEQUENCE" }
        val seqLen = length()
        require(i + seqLen == der.size) { "DER SEQUENCE length doesn't match" }
        val out = ByteArray(64)
        for (k in 0..1) {
            require(byte() == 0x02) { "DER signature part is not an INTEGER" }
            val len = length()
            require(len in 1..33 && i + len <= der.size) { "DER INTEGER length $len" }
            val v = BigInteger(1, der.copyOfRange(i, i + len))
            i += len
            fixed32(v).copyInto(out, k * 32)
        }
        require(i == der.size) { "trailing bytes after the DER signature" }
        return out
    }

    /** An unsigned big-endian integer in exactly 32 bytes (P-256 coordinates and signature halves). */
    fun fixed32(v: BigInteger): ByteArray {
        require(v.signum() >= 0 && v.bitLength() <= 256) { "value doesn't fit in 32 bytes" }
        val b = v.toByteArray() // minimal two's complement: may have a leading 0x00
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun b64urlDecode(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    /** A JSON string literal. The values here are kids, URLs and model names; escaping keeps any of them valid. */
    fun jsonString(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
}
