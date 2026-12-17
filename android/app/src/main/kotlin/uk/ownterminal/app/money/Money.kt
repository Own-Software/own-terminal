package uk.ownterminal.app.money

/** Stripe's minimum charge for GBP is 30p. */
const val MIN_CHARGE_PENCE = 30L

/** Formats integer pence as pounds, e.g. 123456 -> "£1,234.56". No floating point anywhere. */
fun formatPence(pence: Long): String {
    val sign = if (pence < 0) "-" else ""
    val abs = kotlin.math.abs(pence)
    val pounds = (abs / 100).toString().reversed().chunked(3).joinToString(",").reversed()
    val p = (abs % 100).toString().padStart(2, '0')
    return "$sign£$pounds.$p"
}

/**
 * The amount keypad's text, in pounds as typed: "", "12", "12.", "12.5", "12.50".
 * All functions are pure so they can be unit tested without Android.
 */
object AmountInput {
    /** Up to £99,999.99 can be typed; the configurable maximum is enforced separately. */
    private const val MAX_POUND_DIGITS = 5

    fun press(current: String, key: Char): String = when {
        key == '.' -> when {
            current.contains('.') -> current
            current.isEmpty() -> "0."
            else -> "$current."
        }
        key.isDigit() -> {
            val dot = current.indexOf('.')
            when {
                dot >= 0 && current.length - dot - 1 >= 2 -> current // already two decimals
                dot < 0 && current == "0" -> key.toString()        // no leading zeros
                dot < 0 && current.length >= MAX_POUND_DIGITS -> current
                else -> current + key
            }
        }
        else -> current
    }

    fun backspace(current: String): String = current.dropLast(1)

    /** "12.5" -> 1250, "" -> null. Returns null for anything that isn't a well-formed amount. */
    fun toPence(input: String): Long? {
        val s = input.trim()
        if (s.isEmpty() || !s.matches(Regex("""\d{1,7}(\.\d{0,2})?"""))) return null
        val pounds = s.substringBefore('.').toLong()
        val frac = s.substringAfter('.', "").padEnd(2, '0')
        return pounds * 100 + frac.toLong()
    }

    /** The keypad text for an amount, e.g. 6400 -> "64.00", to fill the form again. */
    fun fromPence(pence: Long): String = "${pence / 100}.${(pence % 100).toString().padStart(2, '0')}"

    /** What the big amount display shows while typing, e.g. "" -> "£0.00", "12.5" -> "£12.50". */
    fun display(input: String): String = formatPence(toPence(input) ?: 0L)
}

sealed interface AmountCheck {
    data class Ok(val pence: Long) : AmountCheck
    data object Empty : AmountCheck
    data object TooSmall : AmountCheck
    data class TooLarge(val maxPence: Long) : AmountCheck
}

fun checkAmount(input: String, maxPence: Long): AmountCheck {
    val pence = AmountInput.toPence(input) ?: return AmountCheck.Empty
    return when {
        pence == 0L -> AmountCheck.Empty
        pence < MIN_CHARGE_PENCE -> AmountCheck.TooSmall
        pence > maxPence -> AmountCheck.TooLarge(maxPence)
        else -> AmountCheck.Ok(pence)
    }
}

fun AmountCheck.message(): String? = when (this) {
    is AmountCheck.Ok -> null
    AmountCheck.Empty -> "Type the amount first."
    AmountCheck.TooSmall -> "The smallest card payment is ${formatPence(MIN_CHARGE_PENCE)}."
    is AmountCheck.TooLarge -> "That's more than the ${formatPence(maxPence)} limit. Check the amount."
}

private val EMAIL = Regex("""^[A-Za-z0-9._%+'-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}$""")

/** Empty is fine (the receipt is optional). */
fun isValidOptionalEmail(email: String): Boolean = email.isBlank() || EMAIL.matches(email.trim())
