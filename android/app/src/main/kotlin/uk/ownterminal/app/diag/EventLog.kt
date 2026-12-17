package uk.ownterminal.app.diag

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * The app's own event trail: what happened to the reader connection, Bluetooth and payments, kept in a small set of
 * rotating text files on the phone so an incident can be investigated days later (logcat only keeps a few hours and
 * is wiped by a restart).
 *
 * Where: on Android 10 and later, the app's folder on shared storage, readable over adb without root and not by
 * other apps (scoped storage):
 *   adb pull /sdcard/Android/data/uk.ownterminal.app/files/logs
 * On Android 8-9 that folder is readable by any app with storage permission, so the log stays in the app's private
 * storage instead (not pullable from a release build). It is deleted when the app is uninstalled.
 *
 * What goes in: timestamps, reader model/serial/battery, connection states and Stripe error codes, phone Bluetooth
 * on/off, app on screen/in background, payment amounts, PaymentIntent ids and outcomes.
 * Phone sign-in (tag `Auth`): how long each ID-token renewal took and, on failure, the step, HTTP status and Google's
 * error code; never the device JWT, the federated access token, the ID token or the service account's email.
 * What never goes in: card details, receipt emails, client secrets, connection tokens, API keys. Callers simply
 * don't pass them; [scrub] masks anything that looks like one as a second line of defence.
 */
object EventLog {
    private const val DIR = "logs"

    @Volatile private var file: EventLogFile? = null

    /** One background thread, so writing never blocks the UI or the SDK's callbacks and lines stay in order. */
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "event-log").apply { isDaemon = true } }

    fun init(context: Context) {
        file = EventLogFile(logDir(Build.VERSION.SDK_INT, { context.getExternalFilesDir(DIR) }, File(context.filesDir, DIR)))
    }

    /** Shared storage only where other apps can't read it (Android 10+, scoped storage); else private storage. */
    internal fun logDir(sdkInt: Int, external: () -> File?, private: File): File =
        if (sdkInt >= Build.VERSION_CODES.Q) external() ?: private else private

    fun i(tag: String, message: String) {
        Log.i(tag, message)
        write('I', tag, message)
    }

    fun w(tag: String, message: String) {
        Log.w(tag, message)
        write('W', tag, message)
    }

    private fun write(level: Char, tag: String, message: String) {
        val f = file ?: return
        val now = System.currentTimeMillis()
        writer.execute {
            try {
                f.append(format(now, level, tag, message))
            } catch (e: Exception) {
                Log.w("EventLog", "Couldn't write the event log: ${e.javaClass.simpleName}")
            }
        }
    }

    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS xx")

    /** `2026-11-20 12:14:35.123 +0000 I CardReader: message` — local time with its offset, one line per event. */
    fun format(epochMs: Long, level: Char, tag: String, message: String, zone: ZoneId = ZoneId.systemDefault()): String =
        "${TIME.format(Instant.ofEpochMilli(epochMs).atZone(zone))} $level $tag: ${scrub(message).replace('\n', ' ')}"

    private val SCRUBBERS = listOf(
        // JWTs: the device JWT and Google ID tokens (header always starts {" = eyJ). Before <email>: they carry one.
        Regex("""eyJ[\w-]+\.[\w-]+\.[\w-]*""") to "<jwt>",
        Regex("""ya29\.\S+""") to "<token>", // Google access tokens (the federated token from STS)
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""") to "<email>",
        Regex("""\b\w+_secret_\w+""") to "<secret>", // PaymentIntent client secrets: pi_..._secret_...
        Regex("""\b(?:sk|rk|pk|pst)_\w+""") to "<key>", // Stripe keys and connection tokens
        Regex("""(?i)bearer\s+\S+""") to "Bearer <token>",
        Regex("""\b(?:\d[ -]?){12,19}\b""") to "<number>", // anything as long as a card number
    )

    /** Masks anything that looks like personal or secret data. Pure, for unit tests. */
    fun scrub(message: String): String = SCRUBBERS.fold(message) { s, (re, mask) -> re.replace(s, mask) }
}

/**
 * Appends lines to `events.log` in [dir]. When it would grow past [maxBytes] it becomes `events.1.log` (older ones
 * shift up to `events.<keep>.log`, the oldest is dropped), so the whole trail never takes more than about
 * (keep + 1) x maxBytes: 2.5 MB by default, which is weeks of normal use.
 */
class EventLogFile(
    private val dir: File,
    private val maxBytes: Long = 512 * 1024,
    private val keep: Int = 4,
) {
    private val current = File(dir, "events.log")

    @Synchronized
    fun append(line: String) {
        if (!dir.isDirectory) dir.mkdirs()
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        if (current.length() > 0 && current.length() + bytes.size > maxBytes) rotate()
        current.appendBytes(bytes)
    }

    private fun rotate() {
        File(dir, "events.$keep.log").delete()
        for (n in keep - 1 downTo 1) File(dir, "events.$n.log").takeIf { it.exists() }?.renameTo(File(dir, "events.${n + 1}.log"))
        current.renameTo(File(dir, "events.1.log"))
    }
}
