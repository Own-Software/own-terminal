package uk.ownterminal.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import uk.ownterminal.app.auth.DeviceJwt
import uk.ownterminal.app.auth.IdTokenProvider
import uk.ownterminal.app.auth.NotEnrolled
import uk.ownterminal.app.backend.BackendClient
import uk.ownterminal.app.backend.BackendException
import uk.ownterminal.app.reader.TokenProblem
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The phone's ID token in both headers, one retry after a 401 with a fresh token (never more), none after a 403, and
 * whether a failure means "our server refused" (internet fine) or "couldn't reach it".
 */
class BackendClientTest {
    /** One request as the server saw it. */
    private data class Seen(val path: String, val authorization: String?, val serverless: String?)

    private val seen: MutableList<Seen> = Collections.synchronizedList(mutableListOf())
    private var fetches = 0

    /** A JWT-shaped ID token valid for an hour, numbered per fetch so a renewed one is told apart. */
    private fun newToken(): String {
        fetches++
        val exp = System.currentTimeMillis() / 1000 + 3600
        return "eyJhbGciOiJSUzI1NiJ9." + DeviceJwt.b64url("""{"n":$fetches,"exp":$exp}""".toByteArray()) + ".sig$fetches"
    }

    private val tokens = IdTokenProvider(fetch = { newToken() })

    /** Serves [statuses] in order (the last one repeats) with [body] on 200. */
    private fun withServer(vararg statuses: Int, body: String = """{"secret":"pst_test_abc"}""", test: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val n = seen.size
            seen += Seen(
                ex.requestURI.path,
                ex.requestHeaders.getFirst("Authorization"),
                ex.requestHeaders.getFirst("X-Serverless-Authorization"),
            )
            val status = statuses[minOf(n, statuses.size - 1)]
            val bytes = (if (status == 200) body else "refused").toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun client(url: String) = BackendClient(url, tokens)

    @Test fun `the ID token goes in both Authorization and X-Serverless-Authorization`() = withServer(200) { url ->
        assertEquals("pst_test_abc", runBlocking { client(url).fetchConnectionToken() })
        val s = seen.single()
        assertEquals("/connection_token", s.path)
        assertTrue(s.authorization!!.startsWith("Bearer eyJ"))
        assertEquals(s.authorization, s.serverless)
    }

    @Test fun `a 401 renews the token and retries once`() = withServer(401, 200) { url ->
        assertEquals("pst_test_abc", runBlocking { client(url).fetchConnectionToken() })
        assertEquals(2, seen.size)
        assertEquals(2, fetches)
        assertNotEquals(seen[0].authorization, seen[1].authorization, "the retry must use a new token")
        assertEquals(seen[1].authorization, seen[1].serverless)
    }

    @Test fun `a second 401 is final, never a loop, and means the phone isn't accepted`() = withServer(401) { url ->
        val e = assertFailsWith<BackendException> { runBlocking { client(url).fetchConnectionToken() } }
        assertEquals(2, seen.size)
        assertEquals(401, e.httpCode)
        assertTrue(e.serverAnswered)
        assertEquals(TokenProblem.NOT_ENROLLED, TokenProblem.of(e))
    }

    @Test fun `a 403 (closed or kill switch) is not retried and means the server refuses`() = withServer(403) { url ->
        val e = assertFailsWith<BackendException> { runBlocking { client(url).fetchConnectionToken() } }
        assertEquals(1, seen.size)
        assertEquals(1, fetches)
        assertTrue(e.serverAnswered)
        assertEquals(TokenProblem.SERVER_REFUSED, TokenProblem.of(e))
    }

    @Test fun `the token is reused for the next request`() = withServer(200) { url ->
        runBlocking {
            client(url).fetchConnectionToken()
            client(url).fetchConnectionToken()
        }
        assertEquals(1, fetches)
        assertEquals(seen[0].authorization, seen[1].authorization)
    }

    @Test fun `nothing listening means the server could not be reached`() {
        val freePort = ServerSocket(0).use { it.localPort }
        val e = assertFailsWith<BackendException> { runBlocking { client("http://127.0.0.1:$freePort").fetchConnectionToken() } }
        assertFalse(e.serverAnswered)
        assertEquals(TokenProblem.UNREACHABLE, TokenProblem.of(e))
    }

    @Test fun `without a token no request is sent and the sign-in failure is passed on as it is`() = withServer(200) { url ->
        val refused = IdTokenProvider(fetch = { throw NotEnrolled("generateIdToken", 403, "PERMISSION_DENIED") })
        assertFailsWith<NotEnrolled> { runBlocking { BackendClient(url, refused).fetchConnectionToken() } }
        assertTrue(seen.isEmpty())
    }

    @Test fun `the health warm-up sends the token too, and so fetches it early`() = withServer(200) { url ->
        assertTrue(runBlocking { client(url).warmUp() })
        val s = seen.single()
        assertEquals("/health", s.path)
        assertTrue(s.authorization!!.startsWith("Bearer eyJ"))
        assertEquals(s.authorization, s.serverless)
        runBlocking { client(url).fetchConnectionToken() }
        assertEquals(1, fetches, "the connection-token request reuses the warm-up's token")
    }

    @Test fun `the warm-up never throws, also without a token`() = withServer(200) { url ->
        val refused = IdTokenProvider(fetch = { throw NotEnrolled("sts", 400, "invalid_grant") })
        assertFalse(runBlocking { BackendClient(url, refused).warmUp() })
        assertTrue(seen.isEmpty())
    }

    @Test fun `the log gets codes, never the token`() = withServer(401, 200) { url ->
        val lines = mutableListOf<String>()
        runBlocking { BackendClient(url, tokens, log = { lines += it }).fetchConnectionToken() }
        assertTrue(lines.any { "401" in it }, lines.toString())
        assertTrue(lines.none { "eyJ" in it }, lines.toString())
    }
}
