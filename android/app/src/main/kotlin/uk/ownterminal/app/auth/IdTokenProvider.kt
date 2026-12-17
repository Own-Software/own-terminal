package uk.ownterminal.app.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.ownterminal.app.backend.IdTokenSource

/**
 * The Google ID token the app sends to the backend, kept in memory only (never written to disk or logged).
 *
 * - Reused while more than [REFRESH_MARGIN_MS] (5 min) of its life is left; Google issues it for 1 hour.
 * - Single-flight: callers that need a new token at the same time share one fetch.
 * - [invalidate] drops it, e.g. after the backend answered 401, so the next [token] fetches a fresh one.
 * - A failed fetch isn't remembered: the next call tries again. Errors are [AuthException]s.
 *
 * The expiry is read from the token's `exp` claim without checking the signature: the phone only needs to know
 * when to refresh; Cloud Run and the backend do the verifying.
 */
class IdTokenProvider(
    private val fetch: suspend () -> String,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /** Gets one line per fetch: how long it took and, on failure, the error's codes. Never the token. */
    private val log: (String) -> Unit = {},
) : IdTokenSource {
    private class Cached(val token: String, val expiresAtMillis: Long)

    private val mutex = Mutex()

    @Volatile private var cached: Cached? = null

    override suspend fun token(): String {
        fresh()?.let { return it }
        return mutex.withLock {
            fresh() ?: run {
                val started = System.nanoTime()
                val token = try {
                    fetch()
                } catch (e: AuthException) {
                    log("ID token: failed after ${elapsedMs(started)} ms: ${e.message}")
                    throw e
                }
                val exp = expiryMillis(token) ?: throw GoogleError("id-token", 200, "no-exp")
                cached = Cached(token, exp)
                log("ID token: renewed in ${elapsedMs(started)} ms, valid ${(exp - nowMillis()) / 60_000} min")
                token
            }
        }
    }

    private fun elapsedMs(startedNanos: Long) = (System.nanoTime() - startedNanos) / 1_000_000

    /** Forgets the cached token (only if it is still [rejected], when given, so a newer one isn't thrown away). */
    override fun invalidate(rejected: String?) {
        val c = cached ?: return
        if (rejected == null || c.token == rejected) cached = null
    }

    private fun fresh(): String? = cached?.takeIf { it.expiresAtMillis - nowMillis() > REFRESH_MARGIN_MS }?.token

    companion object {
        const val REFRESH_MARGIN_MS = 5 * 60_000L

        private val EXP = Regex(""""exp"\s*:\s*(\d{1,12})\b""")

        /** The `exp` claim of a JWT, in milliseconds; null if the token isn't a JWT or has none. Pure. */
        fun expiryMillis(jwt: String): Long? {
            val parts = jwt.split('.')
            if (parts.size != 3) return null
            val payload = try {
                String(DeviceJwt.b64urlDecode(parts[1]), Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return EXP.find(payload)?.groupValues?.get(1)?.toLong()?.times(1000)
        }

        /**
         * The real chain: device key -> device JWT -> STS -> generateIdToken for [audience] (the backend URL).
         * [issuer] and [provider] are the target's Workload Identity provider's issuer URI and canonical name.
         * A build without them ([configured] false) fails every fetch as [NotEnrolled] ("not-configured").
         */
        fun forDevice(
            key: DeviceKey,
            client: GoogleTokenClient,
            issuer: String,
            provider: String,
            audience: String,
            configured: Boolean = issuer.isNotBlank() && provider.isNotBlank() && audience.isNotBlank(),
            nowMillis: () -> Long = System::currentTimeMillis,
            log: (String) -> Unit = {},
        ): IdTokenProvider = IdTokenProvider(
            log = log,
            fetch = {
                if (!configured) throw NotEnrolled("config", 0, "not-configured")
                val k = key.ensure()
                withContext(Dispatchers.IO) {
                    val jwt = DeviceJwt.create(k.kid, issuer, provider, nowMillis() / 1000, key::signDer)
                    client.idToken(jwt, audience)
                }
            },
            nowMillis = nowMillis,
        )
    }
}
