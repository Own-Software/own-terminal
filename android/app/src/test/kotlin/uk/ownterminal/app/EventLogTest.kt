package uk.ownterminal.app

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uk.ownterminal.app.diag.EventLog
import uk.ownterminal.app.diag.EventLogFile
import java.io.File
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EventLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun formatsOneLineWithLocalTimeAndOffset() {
        // 2026-11-20T12:14:35.123Z
        val line = EventLog.format(1_795_176_875_123L, 'I', "CardReader", "Connected:\nWISEPAD_3", ZoneId.of("Europe/London"))
        assertEquals("2026-11-20 12:14:35.123 +0000 I CardReader: Connected: WISEPAD_3", line)
    }

    @Test
    fun scrubMasksPersonalAndSecretData() {
        val s = EventLog.scrub(
            "email jo.bloggs+x@example.co.uk secret pi_3Abc_secret_XyZ123 key sk_live_abc rk_test_1 " +
                "token pst_live_ABC auth Bearer abc.def card 4242 4242 4242 4242 and 4000000000000002",
        )
        listOf("jo.bloggs", "example.co.uk", "_secret_XyZ", "sk_live", "rk_test", "pst_live", "abc.def", "4242", "4000000000000002")
            .forEach { assertFalse(it in s, "leaked $it in: $s") }
        assertTrue("<email>" in s && "<secret>" in s && "<key>" in s && "<number>" in s && "Bearer <token>" in s, s)
    }

    @Test
    fun scrubMasksJwtsAndGoogleAccessTokens() {
        val idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImFiYyJ9.eyJhdWQiOiJodHRwczovL3guYXBwIiwiZXhwIjoxfQ.c2lnbmF0dXJl-_x"
        val unsigned = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJwaXhlbCJ9." // signature stripped (Cloud Run's XSA form)
        val access = "ya29.c.b0AXv0zTPq-Abc_123.def/ghi"
        val s = EventLog.scrub("id $idToken; xsa $unsigned; sts $access; sa ownterminal-test-invoker@p.iam.gserviceaccount.com")
        listOf("eyJ", "ya29", "c2lnbmF0dXJl", "AXv0", "gserviceaccount", "ownterminal-test-invoker").forEach {
            assertFalse(it in s, "leaked $it in: $s")
        }
        // A ya29 token runs to the next space (it can't contain one), so the ';' after it goes too.
        assertEquals("id <jwt>; xsa <jwt>; sts <token> sa <email>", s)
    }

    @Test
    fun scrubKeepsAuthCodesAndTimings() {
        val msg = "ID token: failed after 412 ms: not enrolled (generateIdToken HTTP 403 PERMISSION_DENIED); " +
            "ID token: renewed in 835 ms, valid 59 min; kid=test-phone-0123456789"
        assertEquals(msg, EventLog.scrub(msg))
    }

    @Test
    fun scrubKeepsWhatWeNeedForInvestigations() {
        val msg = "Charge result: approved 7900p pi_3AbCdEfGhIjKlMnOpQrStUvW; Connected: WISEPAD_3/WPC00000000001, " +
            "battery 80%; Payment failed: code=BLUETOOTH_DISCONNECTED"
        assertEquals(msg, EventLog.scrub(msg))
    }

    @Test
    fun appendsAndRotatesKeepingANewestFirstHistory() {
        val dir = File(tmp.root, "logs")
        val log = EventLogFile(dir, maxBytes = 30, keep = 2)
        (1..8).forEach { log.append("line $it ".padEnd(12, '.')) } // 13 bytes each with the newline: 2 per file

        assertEquals(listOf("events.1.log", "events.2.log", "events.log"), dir.list()!!.sorted())
        assertEquals(listOf("line 7", "line 8"), lines(dir, "events.log"))
        assertEquals(listOf("line 5", "line 6"), lines(dir, "events.1.log"))
        assertEquals(listOf("line 3", "line 4"), lines(dir, "events.2.log")) // lines 1-2 dropped
    }

    @Test
    fun aSingleLongLineStillGetsWritten() {
        val dir = File(tmp.root, "logs")
        val log = EventLogFile(dir, maxBytes = 10)
        log.append("x".repeat(50))
        assertEquals(1, lines(dir, "events.log").size)
    }

    private fun lines(dir: File, name: String) = File(dir, name).readLines().map { it.trimEnd('.').trim() }

    @Test fun `the log goes to shared storage only from Android 10, where other apps can't read it`() {
        val external = File("/sdcard/Android/data/uk.ownterminal.app/files/logs")
        val private = File("/data/user/0/uk.ownterminal.app/files/logs")
        assertEquals(private, EventLog.logDir(28, { external }, private), "Android 9: shared storage is readable by other apps")
        assertEquals(external, EventLog.logDir(29, { external }, private))
        assertEquals(private, EventLog.logDir(35, { null }, private), "no shared storage mounted")
    }
}
