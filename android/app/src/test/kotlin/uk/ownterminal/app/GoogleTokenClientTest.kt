package uk.ownterminal.app

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import uk.ownterminal.app.auth.ClockWrong
import uk.ownterminal.app.auth.GoogleError
import uk.ownterminal.app.auth.GoogleTokenClient
import uk.ownterminal.app.auth.NotEnrolled
import uk.ownterminal.app.auth.Offline
import uk.ownterminal.app.auth.UrlConnectionHttp
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Runs under Robolectric only for org.json (the plain unit-test android.jar stubs it out). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class GoogleTokenClientTest {
    private val provider =
        "//iam.googleapis.com/projects/123456789/locations/global/workloadIdentityPools/ownterminal-test-devices/providers/phones"
    private val sa = "ownterminal-test-invoker@my-project.iam.gserviceaccount.com"
    private val backend = "https://ownterminal-backend-test-abc.europe-west2.run.app"
    private val deviceJwt = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln"
    private val now = 1_800_000_000_000L

    private class Call(val url: String, val headers: Map<String, String>, val body: String)

    /** A fake Google: answers STS and generateIdToken from the given responses, records every request. */
    private class FakeGoogle(
        val sts: GoogleTokenClient.Response,
        val iam: GoogleTokenClient.Response = GoogleTokenClient.Response(200, """{"token":"ID.TOKEN.SIG"}""", null),
    ) : GoogleTokenClient.Http {
        val calls = mutableListOf<Call>()
        override fun post(url: String, headers: Map<String, String>, body: ByteArray): GoogleTokenClient.Response {
            calls += Call(url, headers, String(body))
            return if (url.startsWith("https://sts.")) sts else iam
        }
    }

    private fun ok(body: String) = GoogleTokenClient.Response(200, body, now)
    private fun err(code: Int, body: String, date: Long? = now) = GoogleTokenClient.Response(code, body, date)
    private val stsOk = ok("""{"access_token":"ya29.federated","issued_token_type":"x","token_type":"Bearer","expires_in":3599}""")

    private fun client(http: GoogleTokenClient.Http) = GoogleTokenClient(provider, sa, http, nowMillis = { now })

    private fun form(body: String): Map<String, String> = body.split('&').associate {
        val (k, v) = it.split('=', limit = 2)
        k to URLDecoder.decode(v, "UTF-8")
    }

    @Test fun `STS exchange then generateIdToken, with the requests Google documents`() {
        val google = FakeGoogle(stsOk)
        assertEquals("ID.TOKEN.SIG", client(google).idToken(deviceJwt, backend))
        assertEquals(2, google.calls.size)

        val sts = google.calls[0]
        assertEquals("https://sts.googleapis.com/v1/token", sts.url)
        assertEquals("application/x-www-form-urlencoded", sts.headers["Content-Type"])
        assertFalse(sts.headers.containsKey("Authorization"))
        assertEquals(
            mapOf(
                "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
                "audience" to provider,
                "scope" to "https://www.googleapis.com/auth/cloud-platform",
                "requested_token_type" to "urn:ietf:params:oauth:token-type:access_token",
                "subject_token_type" to "urn:ietf:params:oauth:token-type:jwt",
                "subject_token" to deviceJwt,
            ),
            form(sts.body),
        )

        val iam = google.calls[1]
        assertEquals("https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/$sa:generateIdToken", iam.url)
        assertEquals("Bearer ya29.federated", iam.headers["Authorization"])
        assertEquals("application/json", iam.headers["Content-Type"])
        val json = JSONObject(iam.body)
        assertEquals(backend, json.getString("audience"))
        assertTrue(json.getBoolean("includeEmail"))
        assertFalse(iam.body.contains(deviceJwt), "the device JWT goes to STS only")
    }

    @Test fun `unknown or revoked key (STS invalid_grant) means not enrolled`() {
        val google = FakeGoogle(
            err(400, """{"error":"invalid_grant","error_description":"Error connecting to the given credential's issuer."}"""),
        )
        val e = assertFailsWith<NotEnrolled> { client(google).idToken(deviceJwt, backend) }
        assertEquals("sts", e.step)
        assertEquals(400, e.httpCode)
        assertEquals("invalid_grant", e.reason)
        assertEquals(1, google.calls.size, "no generateIdToken without a federated token")
        assertFalse(e.message!!.contains("issuer"), "codes only, never Google's description")
    }

    @Test fun `disabled provider (STS invalid_target) means not enrolled`() {
        val e = assertFailsWith<NotEnrolled> {
            client(FakeGoogle(err(400, """{"error":"invalid_target","error_description":"The target is disabled."}""")))
                .idToken(deviceJwt, backend)
        }
        assertEquals("invalid_target", e.reason)
    }

    @Test fun `STS 401 and 403 mean not enrolled`() {
        for (code in listOf(401, 403)) {
            assertFailsWith<NotEnrolled> { client(FakeGoogle(err(code, "{}"))).idToken(deviceJwt, backend) }
        }
    }

    @Test fun `binding missing or still propagating (generateIdToken 403 PERMISSION_DENIED) means not enrolled`() {
        val google = FakeGoogle(
            stsOk,
            err(403, """{"error":{"code":403,"message":"Permission 'iam.serviceAccounts.getOpenIdToken' denied","status":"PERMISSION_DENIED"}}"""),
        )
        val e = assertFailsWith<NotEnrolled> { client(google).idToken(deviceJwt, backend) }
        assertEquals("generateIdToken", e.step)
        assertEquals("PERMISSION_DENIED", e.reason)
        assertFalse(e.message!!.contains("ya29"), "the federated token never appears in an error")
    }

    @Test fun `other STS 400s, 5xx and other generateIdToken errors are Google errors`() {
        val badRequest = assertFailsWith<GoogleError> {
            client(FakeGoogle(err(400, """{"error":"invalid_request","error_description":"x"}"""))).idToken(deviceJwt, backend)
        }
        assertEquals("invalid_request", badRequest.reason)
        val unavailable = assertFailsWith<GoogleError> { client(FakeGoogle(err(503, "<html>"))).idToken(deviceJwt, backend) }
        assertEquals(503, unavailable.httpCode)
        assertEquals("unknown", unavailable.reason)
        val notFound = assertFailsWith<GoogleError> {
            client(FakeGoogle(stsOk, err(404, """{"error":{"code":404,"status":"NOT_FOUND"}}"""))).idToken(deviceJwt, backend)
        }
        assertEquals("NOT_FOUND", notFound.reason)
    }

    @Test fun `a 200 without a token is a Google error`() {
        assertFailsWith<GoogleError> { client(FakeGoogle(ok("{}"))).idToken(deviceJwt, backend) }
        assertFailsWith<GoogleError> { client(FakeGoogle(stsOk, ok("""{"token":""}"""))).idToken(deviceJwt, backend) }
    }

    @Test fun `a refusal while the phone clock is more than 4 minutes off means the clock is wrong`() {
        val invalidGrant = """{"error":"invalid_grant","error_description":"x"}"""
        val slow = assertFailsWith<ClockWrong> {
            client(FakeGoogle(err(400, invalidGrant, date = now + 6 * 60_000))).idToken(deviceJwt, backend)
        }
        assertEquals(-360L, slow.skewSeconds)
        assertFailsWith<ClockWrong> {
            client(FakeGoogle(err(400, invalidGrant, date = now - 5 * 60_000))).idToken(deviceJwt, backend)
        }
        // 3 minutes off is within the allowance: the real reason stands.
        assertFailsWith<NotEnrolled> {
            client(FakeGoogle(err(400, invalidGrant, date = now + 3 * 60_000))).idToken(deviceJwt, backend)
        }
        // No Date header: can't tell, so the real reason stands.
        assertFailsWith<NotEnrolled> { client(FakeGoogle(err(400, invalidGrant, date = null))).idToken(deviceJwt, backend) }
    }

    @Test fun `no connection means offline`() {
        val e = assertFailsWith<Offline> {
            client { _, _, _ -> throw java.net.UnknownHostException("sts.googleapis.com") }.idToken(deviceJwt, backend)
        }
        assertIs<IOException>(e.cause)
    }

    @Test fun `error codes are taken from both Google error shapes, nothing else`() {
        assertEquals("invalid_grant", GoogleTokenClient.errorCode("""{"error":"invalid_grant"}"""))
        assertEquals("PERMISSION_DENIED", GoogleTokenClient.errorCode("""{"error":{"status":"PERMISSION_DENIED"}}"""))
        assertEquals("unknown", GoogleTokenClient.errorCode("not json"))
        assertEquals("unknown", GoogleTokenClient.errorCode("""{"error":"has spaces and is free text"}"""))
    }

    // ---------------------------------------------------------------- the real HTTP layer, against a local server
    // The JDK's HttpServer always stamps its own Date header (the real time), so these compare with the real clock.

    private fun withServer(status: Int, body: String, test: (String, () -> String) -> Unit) {
        var received = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            received = ex.requestBody.readBytes().decodeToString()
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}/token") { received }
        } finally {
            server.stop(0)
        }
    }

    @Test fun `HttpURLConnection layer returns the error body and the Date header`() =
        withServer(400, """{"error":"invalid_grant"}""") { url, received ->
            val r = UrlConnectionHttp().post(url, mapOf("Content-Type" to "text/plain"), "hello".toByteArray())
            assertEquals(400, r.code)
            assertEquals("""{"error":"invalid_grant"}""", r.body)
            assertTrue(abs(System.currentTimeMillis() - r.dateMillis!!) < 5_000, "Date header read")
            assertEquals("hello", received())
        }

    @Test fun `HttpURLConnection layer returns a success body`() =
        withServer(200, """{"access_token":"a"}""") { url, _ ->
            val r = UrlConnectionHttp().post(url, emptyMap(), ByteArray(0))
            assertEquals(200, r.code)
            assertEquals("""{"access_token":"a"}""", r.body)
        }

    @Test fun `a local port with nothing listening is offline`() {
        val freePort = ServerSocket(0).use { it.localPort }
        val c = GoogleTokenClient(provider, sa, stsUrl = "http://127.0.0.1:$freePort/token")
        assertFailsWith<Offline> { c.idToken(deviceJwt, backend) }
    }

    @Test fun `ClockWrong is decided from the real Date header`() =
        withServer(400, """{"error":"invalid_grant"}""") { url, _ ->
            val c = GoogleTokenClient(provider, sa, nowMillis = { System.currentTimeMillis() + 10 * 60_000 }, stsUrl = url)
            val e = assertFailsWith<ClockWrong> { c.idToken(deviceJwt, backend) }
            assertTrue(e.skewSeconds in 595..605, "skew ${e.skewSeconds}")
        }
}
