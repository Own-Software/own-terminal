package uk.ownterminal.backend

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.api.client.util.Clock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64

/** Mints Google-shaped ID tokens signed with keys generated in the test. Nothing here touches the network. */
object TestIdTokens {
    const val AUDIENCE = "https://ownterminal-backend-test.example.run.app"
    const val INVOKER = "ownterminal-test-invoker@example-project.iam.gserviceaccount.com"

    /** 2026-11-24T12:00:00Z. The verifier is built with this as "now". */
    const val NOW_S = 1_795_521_600L
    val clock = Clock { NOW_S * 1000 }

    val googleKey: KeyPair = rsa()
    val otherKey: KeyPair = rsa()

    fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    fun auth(invokers: Set<String> = setOf(INVOKER)) =
        GoogleIdTokenAuth.create(AUDIENCE, invokers, publicKey = googleKey.public, clock = clock)

    /** The claims of a real generateIdToken token (shape measured on a real token), overridable per test. */
    fun claims(vararg overrides: Pair<String, Any?>): Map<String, Any?> = mapOf<String, Any?>(
        "iss" to GoogleIdTokenAuth.GOOGLE_ISSUER,
        "aud" to AUDIENCE,
        "azp" to "123456789012345678901",
        "sub" to "123456789012345678901",
        "email" to INVOKER,
        "email_verified" to true,
        "iat" to NOW_S - 60,
        "exp" to NOW_S - 60 + 3600,
    ) + overrides

    fun token(
        claims: Map<String, Any?> = claims(),
        alg: String = "RS256",
        key: PrivateKey = googleKey.private,
        kid: String = "test-kid",
    ): String {
        val header = b64(json(mapOf("alg" to alg, "kid" to kid, "typ" to "JWT")))
        val payload = b64(json(claims))
        val input = "$header.$payload"
        val sig = when (alg) {
            "RS256" -> Signature.getInstance("SHA256withRSA").run {
                initSign(key); update(input.toByteArray()); sign()
            }
            else -> ByteArray(0)
        }
        return "$input.${Base64.getUrlEncoder().withoutPadding().encodeToString(sig)}"
    }

    private fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

    private fun json(m: Map<String, Any?>): String =
        JsonObject(m.filterValues { it != null }.mapValues { (_, v) -> toJson(v!!) }).toString()

    private fun toJson(v: Any): JsonElement = when (v) {
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        else -> error("unsupported claim type ${v::class}")
    }
}

/** Captures every log event (all loggers) while [block] runs; returns the formatted lines plus MDC and throwables. */
fun captureLogs(block: () -> Unit): List<String> {
    val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    root.addAppender(appender)
    try {
        block()
    } finally {
        root.detachAppender(appender)
    }
    return appender.list.map { e ->
        buildString {
            append(e.loggerName).append(' ').append(e.formattedMessage)
            if (e.mdcPropertyMap.isNotEmpty()) append(' ').append(e.mdcPropertyMap)
            e.throwableProxy?.let { append(' ').append(it.className).append(": ").append(it.message) }
        }
    }
}
