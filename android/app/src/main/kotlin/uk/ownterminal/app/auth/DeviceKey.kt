package uk.ownterminal.app.auth

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Locale

/** Where the device key lives. SOFTWARE keys can be copied off a rooted phone, so the app refuses them. */
enum class SecurityLevel { STRONGBOX, TEE, SOFTWARE }

/** This phone has no secure hardware for keys (only a SOFTWARE key could be made), so it can't take payments. */
class PhoneNotSupported(val level: SecurityLevel) : AuthException("phone not supported (key level $level)")

/** The Android Keystore failed (codes only: the exception's class name). */
class DeviceKeyError(cause: Throwable) : AuthException("device key error (${cause.javaClass.simpleName})", cause)

/**
 * The phone's own signing key: EC P-256 in the Android Keystore (StrongBox when the phone has it, else the TEE),
 * non-exportable, one per build target (alias `ownterminal-device-<target>`; the debug app is a separate package, so its
 * key is separate too). Nothing else identifies the phone: its kid is derived from the public key.
 *
 * [ensure] creates the key on first use and writes the PUBLIC key to the enrol file
 * `<getExternalFilesDir("enrol")>/<target>.jwk.json`, which `infra/mode.sh enrol` reads over adb (format in
 * `infra/jwks.py`, "ENROL FILE"). The file is rewritten whenever its content would change (new key, new app
 * version), never deleted. Keystore work runs on [Dispatchers.IO].
 *
 * @param target `debug`, `test` or `live` (BuildConfig.AUTH_TARGET).
 */
class DeviceKey(
    private val context: Context,
    val target: String,
    private val appVersion: String,
) {
    class Info(
        val kid: String,
        val level: SecurityLevel,
        val model: String,
        /** The enrol file, or null if it couldn't be written (the key still works). */
        val enrolFile: File?,
        internal val privateKey: PrivateKey,
    )

    init {
        require(target in DeviceKeys.TARGETS) { "target must be one of ${DeviceKeys.TARGETS}" }
    }

    val alias = "ownterminal-device-$target"

    private val mutex = Mutex()

    @Volatile private var info: Info? = null

    /** The key's details, creating the key first if there is none. Throws [PhoneNotSupported] or [DeviceKeyError]. */
    suspend fun ensure(): Info = info ?: mutex.withLock {
        info ?: withContext(Dispatchers.IO) { load() }.also { info = it }
    }

    /** Signs [data] with SHA256withECDSA; returns the DER signature. Blocking; call [ensure] first. */
    fun signDer(data: ByteArray): ByteArray {
        val key = checkNotNull(info) { "DeviceKey.ensure() not called" }.privateKey
        return try {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(data)
                sign()
            }
        } catch (e: GeneralSecurityException) {
            throw DeviceKeyError(e)
        } catch (e: ProviderException) {
            throw DeviceKeyError(e)
        }
    }

    private fun load(): Info = try {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(alias)) generate()
        val entry = ks.getEntry(alias, null) as? KeyStore.PrivateKeyEntry
            ?: throw GeneralSecurityException("not a private key entry")
        val level = securityLevel(entry.privateKey)
        if (level == SecurityLevel.SOFTWARE) throw PhoneNotSupported(level)
        val model = DeviceKeys.cleanModel(Build.MODEL)
        val jwk = DeviceKeys.publicJwk(entry.certificate.publicKey as ECPublicKey, model)
        val enrol = DeviceKeys.enrolFileJson(target, model, level, appVersion, jwk)
        Info(jwk.kid, level, model, writeEnrolFile(enrol), entry.privateKey)
    } catch (e: AuthException) {
        throw e
    } catch (e: Exception) {
        // GeneralSecurityException, ProviderException, IOException, or a vendor Keystore's odd RuntimeException.
        throw DeviceKeyError(e)
    }

    /** StrongBox first (API 28+, when the phone declares it); on any StrongBox failure, the TEE. */
    private fun generate() {
        val strongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        if (strongBox) {
            try {
                generate(strongBox = true)
                return
            } catch (_: ProviderException) {
                // StrongBoxUnavailableException is a ProviderException; some phones throw a plain one. Use the TEE.
                runCatching { KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(alias) }
            }
        }
        generate(strongBox = false)
    }

    private fun generate(strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .apply { if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true) }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply { initialize(spec) }.generateKeyPair()
    }

    /**
     * API 31+: KeyInfo.getSecurityLevel() (an unknown secure level counts as TEE, an unknown one as SOFTWARE).
     * Before 31 only "inside secure hardware" is known, reported as TEE (StrongBox is secure hardware too).
     */
    private fun securityLevel(key: PrivateKey): SecurityLevel {
        val ki = KeyFactory.getInstance(key.algorithm, KEYSTORE).getKeySpec(key, KeyInfo::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (ki.securityLevel) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> SecurityLevel.STRONGBOX
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> SecurityLevel.TEE
                else -> SecurityLevel.SOFTWARE
            }
        } else {
            @Suppress("DEPRECATION")
            if (ki.isInsideSecureHardware) SecurityLevel.TEE else SecurityLevel.SOFTWARE
        }
    }

    /** Writes the enrol file if its content changed (temp file + rename). Null if external storage isn't there. */
    private fun writeEnrolFile(content: String): File? {
        val dir = context.getExternalFilesDir(DeviceKeys.ENROL_DIR) ?: return null
        val file = File(dir, "$target.jwk.json")
        return try {
            if (!(file.isFile && file.readText() == content)) {
                val tmp = File(dir, "$target.jwk.json.tmp")
                tmp.writeText(content)
                if (!tmp.renameTo(file)) throw java.io.IOException("rename failed")
            }
            file
        } catch (_: java.io.IOException) {
            null
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
    }
}

/** A phone's public key as a JWK, the members `infra/jwks.py` requires (kty EC, crv P-256, alg ES256, use sig). */
class PublicJwk(val kid: String, val x: String, val y: String) {
    fun toJson(): String = """{"kty":"EC","crv":"P-256","alg":"ES256","use":"sig","kid":${DeviceJwt.jsonString(kid)},""" +
        """"x":${DeviceJwt.jsonString(x)},"y":${DeviceJwt.jsonString(y)}}"""
}

/** The rules `infra/jwks.py` checks at enrolment, mirrored exactly. Pure, for unit tests. */
object DeviceKeys {
    val TARGETS = listOf("debug", "test", "live")
    const val ENROL_DIR = "enrol"
    const val ENROL_VERSION = 1
    const val KID_SUFFIX_LEN = 10
    const val SLUG_MAX = 40 - 1 - KID_SUFFIX_LEN // a kid is at most 40 chars: slug + "-" + suffix
    private const val TEXT_MAX = 64

    /** Build.MODEL as jwks.py accepts it: printable ASCII only (others become '?'), 1-64 chars. */
    fun cleanModel(raw: String?): String = cleanText(raw)

    /** Text jwks.py accepts for `model` and `appVersion`: printable ASCII (others become '?'), 1-64 chars. */
    fun cleanText(raw: String?): String =
        raw.orEmpty().map { if (it in ' '..'~') it else '?' }.joinToString("").trim().take(TEXT_MAX).ifEmpty { "unknown" }

    /** jwks.model_slug: lowercase, each run outside [a-z0-9] -> "-", trimmed, at most 29 chars, "phone" if empty. */
    fun slug(model: String): String =
        model.lowercase(Locale.ROOT).replace(NOT_SLUG, "-").trim('-').take(SLUG_MAX).trimEnd('-').ifEmpty { "phone" }

    /** RFC 7638 thumbprint input for an EC key: the required members in lexicographic order, no spaces. */
    fun thumbprintInput(x: String, y: String): String = """{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}"""

    /** jwks.kid_suffix: the first 10 lowercase hex chars of the thumbprint's SHA-256 digest. */
    fun kidSuffix(x: String, y: String): String =
        MessageDigest.getInstance("SHA-256").digest(thumbprintInput(x, y).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(KID_SUFFIX_LEN)

    fun kid(model: String, x: String, y: String): String = "${slug(model)}-${kidSuffix(x, y)}"

    fun publicJwk(key: ECPublicKey, model: String): PublicJwk {
        val x = DeviceJwt.b64url(DeviceJwt.fixed32(key.w.affineX))
        val y = DeviceJwt.b64url(DeviceJwt.fixed32(key.w.affineY))
        return PublicJwk(kid(model, x, y), x, y)
    }

    /** The enrol file: exactly the members jwks.py's read_enrol requires, and no others. */
    fun enrolFileJson(target: String, model: String, level: SecurityLevel, appVersion: String, jwk: PublicJwk): String {
        require(target in TARGETS)
        return """{"version":$ENROL_VERSION,"target":${DeviceJwt.jsonString(target)},"model":${DeviceJwt.jsonString(model)},""" +
            """"securityLevel":"${level.name}","appVersion":${DeviceJwt.jsonString(cleanText(appVersion))},""" +
            """"jwk":${jwk.toJson()}}"""
    }

    private val NOT_SLUG = Regex("[^a-z0-9]+")
}
