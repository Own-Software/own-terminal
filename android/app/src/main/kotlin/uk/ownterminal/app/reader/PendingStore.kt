package uk.ownterminal.app.reader

import android.content.Context

/**
 * The unfinished payment attempt, saved on the phone so that a retry after the app was closed (or killed by
 * Android) reuses the same PaymentIntent instead of creating a second one. The client secret is needed to fetch
 * the PaymentIntent from Stripe again; it only works for this one PaymentIntent, stays in app-private storage,
 * and app backups are disabled (see AndroidManifest / data_extraction_rules).
 */
data class PendingRecord(
    val request: ChargeRequest,
    val paymentIntentId: String,
    val clientSecret: String,
    val state: AttemptState = AttemptState.IN_DOUBT,
    /** When the attempt was last started (epoch ms), shown as "Payment from 11:02" after a restart. */
    val startedAt: Long? = null,
) {
    fun toMap(): Map<String, String> = buildMap {
        put(K_AMOUNT, request.amountPence.toString())
        request.receiptEmail?.let { put(K_EMAIL, it) }
        put(K_DESCRIPTION, request.description)
        put(K_ID, paymentIntentId)
        put(K_SECRET, clientSecret)
        put(K_STATE, state.name)
        startedAt?.let { put(K_STARTED_AT, it.toString()) }
    }

    companion object {
        const val K_AMOUNT = "pending_amount_pence"
        const val K_EMAIL = "pending_receipt_email"
        const val K_DESCRIPTION = "pending_description"
        const val K_ID = "pending_pi_id"
        const val K_SECRET = "pending_pi_client_secret"
        const val K_SCOPE = "pending_backend"
        const val K_STATE = "pending_state"
        const val K_STARTED_AT = "pending_started_at"
        val KEYS = listOf(K_AMOUNT, K_EMAIL, K_DESCRIPTION, K_ID, K_SECRET, K_SCOPE, K_STATE, K_STARTED_AT)

        /**
         * Like [fromMap], but only for a record saved by a build talking to the same backend ([scope]). A test-mode
         * attempt must never be looked up from a live build (Stripe wouldn't find it, blocking every charge), and
         * vice versa.
         */
        fun fromStored(m: Map<String, String?>, scope: String): PendingRecord? =
            if (m[K_SCOPE] == scope) fromMap(m) else null

        /** Returns null for anything incomplete or malformed, so a damaged record can never be acted on. */
        fun fromMap(m: Map<String, String?>): PendingRecord? {
            val amount = m[K_AMOUNT]?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            val description = m[K_DESCRIPTION] ?: return null
            val id = m[K_ID]?.takeIf { it.startsWith("pi_") } ?: return null
            val secret = m[K_SECRET]?.takeIf { it.isNotBlank() } ?: return null
            // Records saved before the state was kept, or with a state this build doesn't know: assume the worst.
            val state = AttemptState.entries.firstOrNull { it.name == m[K_STATE] } ?: AttemptState.IN_DOUBT
            val startedAt = m[K_STARTED_AT]?.toLongOrNull()
            return PendingRecord(ChargeRequest(amount, m[K_EMAIL], description), id, secret, state, startedAt)
        }
    }
}

/** What the app knew about the unfinished attempt when it was last saved. */
enum class AttemptState {
    /**
     * Money may have been taken: the payment was under way (the app may have been killed mid-payment), or Stripe
     * couldn't confirm the result. On app start the user is shown what Stripe says about it.
     */
    IN_DOUBT,

    /** Stripe confirmed no money was taken (declined, card not read, cancelled). "Retry payment" reuses it. */
    NOT_TAKEN,

    /** The user moved on to a new payment. Cancelled if no money was taken, otherwise just forgotten. */
    ABANDONED,
}

interface PendingStore {
    fun load(): PendingRecord?
    fun save(record: PendingRecord)
    fun clear()
}

/**
 * Writes synchronously (`commit`), so the record is on disk before the reader starts waiting for a card.
 * [scope] is the backend URL: a record from a build that used another backend (test vs live) is discarded.
 */
class PrefsPendingStore(context: Context, private val scope: String) : PendingStore {
    private val prefs = context.applicationContext.getSharedPreferences("pending_payment", Context.MODE_PRIVATE)

    override fun load(): PendingRecord? {
        val stored = PendingRecord.KEYS.associateWith { prefs.getString(it, null) }
        val record = PendingRecord.fromStored(stored, scope)
        if (record == null && stored.values.any { it != null }) clear() // other backend or damaged: drop it
        return record
    }

    override fun save(record: PendingRecord) {
        val e = prefs.edit().clear()
        record.toMap().forEach { (k, v) -> e.putString(k, v) }
        e.putString(PendingRecord.K_SCOPE, scope)
        e.commit()
    }

    override fun clear() {
        prefs.edit().clear().commit()
    }
}

/** What to do with an attempt saved by an earlier run of the app, given its status at Stripe now. */
enum class ResumeAction {
    /** Still waiting for a card: use it for this charge (or cancel it if this charge is different). */
    REUSE,

    /** It was cancelled: forget it and start a new PaymentIntent. */
    START_NEW,

    /** Money was taken before the app closed. Tell the user; do not charge again automatically. */
    ALREADY_SUCCEEDED,

    /** Stripe couldn't be reached, or a state we don't expect: don't create a new PaymentIntent. */
    CHECK,
}

object ResumePolicy {
    /** [status] is the SDK's PaymentIntentStatus name, or null if Stripe couldn't be asked. */
    fun decide(status: String?): ResumeAction = when (status) {
        "REQUIRES_PAYMENT_METHOD", "REQUIRES_CONFIRMATION" -> ResumeAction.REUSE
        "CANCELED" -> ResumeAction.START_NEW
        "SUCCEEDED" -> ResumeAction.ALREADY_SUCCEEDED
        else -> ResumeAction.CHECK
    }
}
