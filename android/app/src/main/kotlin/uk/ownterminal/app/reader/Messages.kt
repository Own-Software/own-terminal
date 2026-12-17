package uk.ownterminal.app.reader

/**
 * Plain-English text for Stripe decline codes and reader situations.
 * Keyed by strings, not SDK enums, so it is unit-testable without the SDK.
 */
object Messages {
    fun declineReason(declineCode: String?): String = when (declineCode) {
        "insufficient_funds" -> "Not enough money on the card."
        "expired_card" -> "The card has expired."
        "incorrect_pin", "invalid_pin" -> "Wrong PIN."
        "pin_try_exceeded" -> "Too many wrong PIN attempts. Ask for another card."
        "lost_card", "stolen_card", "pickup_card", "restricted_card" -> "The bank won't accept this card. Ask for another card."
        "card_not_supported", "card_velocity_exceeded", "withdrawal_count_limit_exceeded" ->
            "The bank declined this card. Ask for another card."
        "offline_pin_required", "online_or_offline_pin_required" -> "The card needs a PIN. Insert the card instead of tapping."
        "processing_error" -> "The bank had a problem. Try again."
        "call_issuer" -> "The bank declined the card. The customer should call their bank, or use another card."
        // Stripe test mode rejects every real card; only Stripe's test card works.
        "test_mode_live_card" -> "This is a real card, but the app is in test mode. Use the Stripe test card."
        "do_not_honor", "generic_decline", null -> "The bank declined the card. Ask for another card."
        else -> "The bank declined the card. Ask for another card."
    }

    fun disconnectReason(reason: String): String = when (reason) {
        "POWERED_OFF", "IDLE_POWER_DOWN" -> "The card reader turned off. Turn it on and tap Connect."
        "CRITICALLY_LOW_BATTERY" -> "The card reader's battery is empty. Charge it, then tap Connect."
        "BLUETOOTH_DISABLED" -> "Bluetooth is off on this phone. Turn it on, then tap Connect."
        "BLUETOOTH_PEER_REMOVED_PAIRING_INFORMATION" -> "The reader forgot this phone. Tap Connect to pair again."
        "DISCONNECT_REQUESTED" -> "Card reader disconnected."
        else -> "Lost the connection to the card reader. Tap Connect."
    }

    fun readerDisplay(message: String): String = when (message) {
        "CHECK_MOBILE_DEVICE" -> "Check this phone."
        "RETRY_CARD" -> "Try the card again."
        "INSERT_CARD" -> "Insert the card."
        "INSERT_OR_SWIPE_CARD" -> "Insert or swipe the card."
        "SWIPE_CARD" -> "Swipe the card."
        "REMOVE_CARD" -> "Remove the card."
        "MULTIPLE_CONTACTLESS_CARDS_DETECTED" -> "More than one card detected. Tap just one card."
        "TRY_ANOTHER_READ_METHOD" -> "Try inserting the card instead."
        "TRY_ANOTHER_CARD" -> "Try another card."
        "CARD_REMOVED_TOO_EARLY" -> "Card removed too early. Insert it again and leave it in."
        else -> "Follow the instructions on the card reader."
    }

    fun unknownHint(cause: UnknownCause): String = when (cause) {
        UnknownCause.NO_ANSWER -> NO_INTERNET
        UnknownCause.SERVER_PROBLEM -> SERVER_PROBLEM
        UnknownCause.STILL_PROCESSING -> "Stripe is still processing this payment. Wait a minute."
        UnknownCause.APP_PROBLEM -> "The app couldn't start Stripe on this phone. Close the app and open it again."
        UnknownCause.NOT_ENROLLED -> NOT_ENROLLED
        UnknownCause.CLOCK_WRONG -> CLOCK_WRONG
    }

    /** The reader screen's text when the reader can't connect because the connection token couldn't be had. */
    fun tokenProblem(problem: TokenProblem): String = when (problem) {
        TokenProblem.NOT_ENROLLED -> NOT_ENROLLED
        TokenProblem.CLOCK_WRONG -> CLOCK_WRONG
        TokenProblem.SERVER_REFUSED -> SERVER_PROBLEM
        TokenProblem.UNREACHABLE, TokenProblem.NONE -> PAYMENT_SERVER_UNREACHABLE
    }

    const val NO_INTERNET = "Couldn't reach Stripe. Check the internet connection."

    const val PAYMENT_SERVER_UNREACHABLE =
        "Can't reach the payment server. Check the phone's internet connection, then tap Connect."

    /** Our backend answered with an error (e.g. the budget kill switch): checking the internet won't help. */
    const val SERVER_PROBLEM = "Our payment server isn't working (the internet is fine). Call for help."

    /** Google doesn't accept this phone's key (yet): it needs enrolling (owner-approved wording). */
    const val NOT_ENROLLED = "This phone isn't set up for payments yet. Ask the person who set up the app."

    /** The phone's clock is too far off for Google to accept its sign-in (owner-approved wording). */
    const val CLOCK_WRONG = "The phone's date or time is wrong. Turn on automatic date and time."

    const val CHECK_STRIPE = "Before charging this customer again, check the Stripe app."
}
