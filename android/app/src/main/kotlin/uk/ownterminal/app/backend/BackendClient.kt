package uk.ownterminal.app.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.ownterminal.app.auth.AuthException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * [serverAnswered] is true when our backend (or Google's front door in front of it) was reached but refused or
 * answered wrongly: an HTTP error such as Cloud Run's 403 when the service is closed or the budget kill switch fired,
 * or a bad body. The phone's internet works; the problem is on the server side. [httpCode] is the status, if any.
 */
class BackendException(
    message: String,
    cause: Throwable? = null,
    val serverAnswered: Boolean = false,
    val httpCode: Int? = null,
) : IOException(message, cause)

/** Where [BackendClient] gets the phone's Google ID token ([uk.ownterminal.app.auth.IdTokenProvider] in the app). */
interface IdTokenSource {
    /** A valid ID token; throws [AuthException] if the phone can't get one. */
    suspend fun token(): String

    /** Forget [rejected] (the backend refused it; null: whatever is cached), so the next [token] fetches a new one. */
    fun invalidate(rejected: String? = null)
}

/**
 * Talks to our own backend (never to Stripe directly with a secret key).
 * Plain HttpURLConnection: two tiny endpoints don't justify an HTTP library.
 *
 * Every request carries the phone's Google ID token twice: `X-Serverless-Authorization` is what Cloud Run checks
 * (it then lets the request reach the backend at all), `Authorization` is what the backend checks itself. On a 401
 * the token is dropped and the request is sent once more with a fresh one; a second 401 is final (never a loop).
 * A 403 (service closed, kill switch) is never retried: a new token can't change it.
 *
 * [log] gets codes and timings only, never a token.
 */
class BackendClient(
    val baseUrl: String,
    private val tokens: IdTokenSource,
    private val log: (String) -> Unit = {},
) {
    /**
     * POST /connection_token -> the `secret` the Terminal SDK needs. Throws [AuthException] when the phone couldn't
     * get an ID token (not enrolled, clock wrong, offline...) and [BackendException] for everything after that.
     */
    suspend fun fetchConnectionToken(): String = withContext(Dispatchers.IO) {
        var token = tokens.token()
        var code = postConnectionToken(token)
        if (code.status == 401) {
            log("Backend: HTTP 401, renewing the ID token and trying once more")
            tokens.invalidate(token)
            token = tokens.token()
            code = postConnectionToken(token)
            if (code.status == 401) log("Backend: HTTP 401 again with a new ID token; giving up")
        }
        if (code.status != 200) {
            throw BackendException("Backend returned HTTP ${code.status}", serverAnswered = true, httpCode = code.status)
        }
        parseSecret(code.body) ?: throw BackendException("Backend response had no secret", serverAnswered = true, httpCode = 200)
    }

    private class Answer(val status: Int, val body: String)

    private fun postConnectionToken(token: String): Answer {
        val conn = open("/connection_token", "POST", token)
        try {
            conn.doOutput = true
            conn.outputStream.use { it.write(ByteArray(0)) }
            val code = conn.responseCode
            val body = if (code == 200) conn.inputStream.bufferedReader().use { it.readText() } else ""
            return Answer(code, body)
        } catch (e: IOException) {
            throw BackendException("Can't reach the payment server", e)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * GET /health at app start, to wake the server up (Cloud Run cold start) and get the phone's ID token ready before
     * the reader asks for a connection token. The service is private, so it needs the token too. Never throws.
     */
    suspend fun warmUp(): Boolean = withContext(Dispatchers.IO) {
        val token = try {
            tokens.token()
        } catch (e: AuthException) {
            log("Warm-up: no ID token (${e.message})")
            return@withContext false
        }
        try {
            val conn = open("/health", "GET", token)
            try {
                val code = conn.responseCode
                if (code == 401) tokens.invalidate(token) // the next request fetches a fresh one
                if (code != 200) log("Warm-up: HTTP $code")
                code == 200
            } finally {
                conn.disconnect()
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun open(path: String, method: String, idToken: String): HttpURLConnection =
        (URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000 // allows for a server cold start
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer $idToken")
            setRequestProperty("X-Serverless-Authorization", "Bearer $idToken")
        }

    companion object {
        private val SECRET = Regex(""""secret"\s*:\s*"([^"\\]+)"""")

        /** Extracts `secret` from `{"secret":"pst_..."}`. Pure, for unit tests. */
        fun parseSecret(json: String): String? = SECRET.find(json)?.groupValues?.get(1)
    }
}
