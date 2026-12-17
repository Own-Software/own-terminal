package uk.ownterminal.app.auth

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Why the phone couldn't get an ID token. Messages carry codes only (step, HTTP status, Google's error code),
 * never a token, a JWT or Google's free-text description, so they are safe for the event log.
 */
sealed class AuthException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Google couldn't be reached: no internet, DNS, timeout, TLS. */
class Offline(cause: IOException) : AuthException("offline (${cause.javaClass.simpleName})", cause)

/**
 * Google doesn't (yet) accept this phone's key: the key isn't in the provider's key list or was revoked (STS 400
 * `invalid_grant`), the provider is disabled (STS 400 `invalid_target`), or the key's permission to act as the
 * invoker service account is missing or still propagating (`generateIdToken` 403 `PERMISSION_DENIED`, measured
 * 70-90 s after `mode.sh enrol`).
 */
class NotEnrolled(val step: String, val httpCode: Int, val reason: String) :
    AuthException("not enrolled ($step HTTP $httpCode $reason)")

/** The phone's clock differs from Google's by more than [GoogleTokenClient.MAX_CLOCK_SKEW_SECONDS]. */
class ClockWrong(val skewSeconds: Long) : AuthException("phone clock is off by ${skewSeconds}s")

/** Anything else from Google: 5xx, an unexpected 4xx, or a 200 without a token. */
class GoogleError(val step: String, val httpCode: Int, val reason: String) :
    AuthException("Google error ($step HTTP $httpCode $reason)")

/**
 * Swaps a device JWT for a Google-signed ID token: STS token exchange (Workload Identity Federation) -> federated
 * access token -> IAM Credentials `generateIdToken` for the invoker service account. Plain HttpURLConnection and
 * org.json, no Play services. The federated token only ever lives in a local variable. Blocking: call off the main
 * thread.
 *
 * @param provider the provider's canonical name, `//iam.googleapis.com/projects/<number>/locations/global/
 *   workloadIdentityPools/<pool>/providers/<provider>` (the STS audience, and the device JWT's `aud`).
 * @param invokerServiceAccount e.g. `ownterminal-test-invoker@<project>.iam.gserviceaccount.com`.
 */
class GoogleTokenClient(
    private val provider: String,
    private val invokerServiceAccount: String,
    private val http: Http = UrlConnectionHttp(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val stsUrl: String = STS_URL,
    private val iamCredentialsUrl: String = IAM_CREDENTIALS_URL,
) {
    /** One HTTP answer. [dateMillis] is the response's `Date` header, used to tell a wrong phone clock apart. */
    class Response(val code: Int, val body: String, val dateMillis: Long?)

    fun interface Http {
        /** POSTs [body]; throws IOException when the server can't be reached. */
        fun post(url: String, headers: Map<String, String>, body: ByteArray): Response
    }

    /**
     * Returns an ID token for [audience] (the backend's URL), with `email` and `email_verified` claims.
     * Throws [Offline], [NotEnrolled], [ClockWrong] or [GoogleError].
     */
    fun idToken(deviceJwt: String, audience: String): String {
        val form = listOf(
            "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
            "audience" to provider,
            "scope" to "https://www.googleapis.com/auth/cloud-platform",
            "requested_token_type" to "urn:ietf:params:oauth:token-type:access_token",
            "subject_token_type" to "urn:ietf:params:oauth:token-type:jwt",
            "subject_token" to deviceJwt,
        ).joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
        val sts = post(stsUrl, mapOf("Content-Type" to "application/x-www-form-urlencoded"), form)
        if (sts.code != 200) throw failure(STEP_STS, sts)
        val federated = field(sts.body, "access_token") ?: throw GoogleError(STEP_STS, sts.code, "no-token")

        val request = JSONObject().put("audience", audience).put("includeEmail", true).toString()
        val iam = post(
            "${iamCredentialsUrl.trimEnd('/')}/projects/-/serviceAccounts/$invokerServiceAccount:generateIdToken",
            mapOf("Authorization" to "Bearer $federated", "Content-Type" to "application/json"),
            request,
        )
        if (iam.code != 200) throw failure(STEP_IAM, iam)
        return field(iam.body, "token") ?: throw GoogleError(STEP_IAM, iam.code, "no-token")
    }

    private fun post(url: String, headers: Map<String, String>, body: String): Response = try {
        http.post(url, headers + ("Accept" to "application/json"), body.toByteArray(Charsets.UTF_8))
    } catch (e: IOException) {
        throw Offline(e)
    }

    private fun failure(step: String, r: Response): AuthException {
        val reason = errorCode(r.body)
        if (r.code in 400..499) {
            // An expired or not-yet-valid JWT also gets invalid_grant: say "fix the clock", not "not set up".
            val date = r.dateMillis
            if (date != null) {
                val skew = (nowMillis() - date) / 1000
                if (abs(skew) > MAX_CLOCK_SKEW_SECONDS) return ClockWrong(skew)
            }
        }
        val notEnrolled = when (step) {
            STEP_STS -> (r.code == 400 && reason in STS_NOT_ENROLLED) || r.code == 401 || r.code == 403
            else -> r.code == 403
        }
        return if (notEnrolled) NotEnrolled(step, r.code, reason) else GoogleError(step, r.code, reason)
    }

    companion object {
        const val STS_URL = "https://sts.googleapis.com/v1/token"
        const val IAM_CREDENTIALS_URL = "https://iamcredentials.googleapis.com/v1"
        const val MAX_CLOCK_SKEW_SECONDS = 240L
        const val STEP_STS = "sts"
        const val STEP_IAM = "generateIdToken"

        /** STS 400 codes that mean "this key may not sign in": unknown or revoked key; disabled provider. */
        private val STS_NOT_ENROLLED = setOf("invalid_grant", "invalid_target")

        private val CODE = Regex("[A-Za-z0-9_.-]{1,40}")

        /**
         * Google's error code: STS answers `{"error":"invalid_grant","error_description":…}`, IAM Credentials
         * `{"error":{"code":403,"status":"PERMISSION_DENIED","message":…}}`. Only the code is kept (descriptions
         * are free text). "unknown" when there is none.
         */
        fun errorCode(body: String): String {
            val code = try {
                when (val e = JSONObject(body).opt("error")) {
                    is JSONObject -> e.optString("status")
                    is String -> e
                    else -> ""
                }
            } catch (_: JSONException) {
                ""
            }
            return if (CODE.matches(code)) code else "unknown"
        }

        private fun field(body: String, name: String): String? = try {
            JSONObject(body).optString(name).takeIf { it.isNotBlank() }
        } catch (_: JSONException) {
            null
        }
    }
}

/** The real HTTP layer for [GoogleTokenClient]. */
class UrlConnectionHttp(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 20_000,
) : GoogleTokenClient.Http {
    override fun post(url: String, headers: Map<String, String>, body: ByteArray): GoogleTokenClient.Response {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.useCaches = false
            c.requestMethod = "POST"
            c.doOutput = true
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val date = c.getHeaderFieldDate("Date", 0L).takeIf { it > 0L }
            return GoogleTokenClient.Response(code, text, date)
        } finally {
            c.disconnect()
        }
    }
}
