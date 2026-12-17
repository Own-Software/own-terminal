package uk.ownterminal.app

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.ownterminal.app.reader.CHECKING_LAST_PROMPT
import uk.ownterminal.app.reader.CHECKING_ON_START_PROMPT
import uk.ownterminal.app.reader.CHECKING_PREVIOUS_PROMPT
import uk.ownterminal.app.reader.CHECKING_PROMPT
import uk.ownterminal.app.reader.ChargeOutcome
import uk.ownterminal.app.reader.LAST_NOT_THROUGH
import uk.ownterminal.app.reader.Messages
import uk.ownterminal.app.reader.ReaderState
import uk.ownterminal.app.reader.SimulatedTestCard
import uk.ownterminal.app.reader.StripeVerdict
import uk.ownterminal.app.reader.UnknownCause
import uk.ownterminal.app.reader.WAITING_FOR_STRIPE_PROMPT
import uk.ownterminal.app.ui.OwnTerminalTheme
import uk.ownterminal.app.ui.ChargeScreen
import uk.ownterminal.app.ui.ChargingOverlay
import uk.ownterminal.app.ui.DeviceReadiness
import uk.ownterminal.app.ui.PreviousPaymentNote
import uk.ownterminal.app.ui.ReaderScreen
import uk.ownterminal.app.ui.ResultScreen
import uk.ownterminal.app.ui.UiState
import uk.ownterminal.app.ui.chargingContent
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

/**
 * Screenshot tests: every app screen drawn on the JVM (Robolectric + Roborazzi) at a typical phone size, from
 * fixed data, so an image changes only when the UI does. Numbers and names match the device screenshots in
 * the committed screenshots (captured with the device-test skill's capture_screens.sh); never renumber, add new ones at the end.
 * 26+ are states the simulated reader can't produce on the phone.
 *
 *   ./gradlew :app:recordRoborazziDebug   update src/test/screenshots/ after an intended UI change (commit them)
 *   ./gradlew :app:compareRoborazziDebug  write *_compare.png diffs to build/outputs/roborazzi/
 *   ./gradlew :app:verifyRoborazziDebug   fail if any screen changed
 *   ./screens_diff.sh [BASE]               old | diff | new for every screen changed since BASE (default HEAD), as an
 *                                          HTML report; works for committed changes too (e.g. BASE = HEAD~1)
 * A plain testDebugUnitTest runs these too but doesn't compare.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// 412x915 dp (a generic medium phone, as in Android Studio) at 560 dpi. SDK 35 keeps the tests on JDK 17 (Robolectric needs 21 for 36).
// The plain Application keeps OwnTerminalApp's start-up (event log, Stripe SDK) out of the tests.
@Config(sdk = [35], qualifiers = "w412dp-h915dp-port-560dpi", application = Application::class)
class ScreensTest {
    @get:Rule val compose = createComposeRule()

    @Before fun londonTime() = TimeZone.setDefault(TimeZone.getTimeZone("Europe/London"))

    /** Draws [content] the way MainActivity does, inside the phone's status bar (41 dp) and gesture bar (24 dp). */
    private fun screen(name: String, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false // spinners frozen at the same frame every run
        compose.setContent {
            OwnTerminalTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.padding(top = 41.dp, bottom = 24.dp)) { content() }
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onRoot().captureRoboImage("$name.png")
    }

    private fun overlay(name: String, pence: Long, prompt: String, verifying: Boolean = true, readerNote: String? = null) =
        screen(name) { ChargingOverlay(pence, chargingContent(prompt, verifying, readerNote, cancelRequested = false)) {} }

    private fun result(name: String, outcome: ChargeOutcome, pence: Long, rechecking: Boolean = false) =
        screen(name) { ResultScreen(outcome, pence, rechecking, {}, {}, {}) }

    private fun charge(name: String, ui: UiState, reader: ReaderState) =
        screen(name) { ChargeScreen(ui, reader, {}, {}, {}, {}, {}, {}) }

    private fun reader(name: String, state: ReaderState) = screen(name) {
        ReaderScreen(READY, state, isSimulated = true, SimulatedTestCard.APPROVED, {}, {}, {}, {}, {}, {}, {})
    }

    private fun previous(pence: Long, verdict: StripeVerdict?) = UiState(readiness = READY, previousPayment = PreviousPaymentNote(pence, verdict))

    @Test fun s01() = overlay("01-waiting-for-stripe", 2300, WAITING_FOR_STRIPE_PROMPT)
    @Test fun s02() = overlay("02-checking-with-stripe-after-failure", 2300, CHECKING_PROMPT)
    @Test fun s03() = result("03-not-sure", ChargeOutcome.Unknown(PI, 2300), 2300)
    @Test fun s04() = result("04-not-sure-checking-again", ChargeOutcome.Unknown(PI, 2300), 2300, rechecking = true)
    @Test fun s05() = charge("05-banner-checking-previous-payment", previous(2300, null), CONNECTED)
    @Test fun s06() = charge("06-banner-previous-payment-still-not-known", previous(2300, StripeVerdict.UNKNOWN), CONNECTED)
    @Test fun s07() = overlay("07-checking-previous-payment-before-charging", 1500, CHECKING_PREVIOUS_PROMPT)
    @Test fun s08() = overlay("08-checking-last-payment-on-start", 3100, CHECKING_ON_START_PROMPT)
    @Test fun s09() = result("09-not-sure-after-restart", ChargeOutcome.Unknown(PI, 3100, earlierAt = at(10, 48)), 3100)
    @Test fun s10() = charge("10-banner-previous-payment-went-through", previous(3100, StripeVerdict.TAKEN), DISCONNECTED)
    @Test fun s11() = charge("11-banner-previous-payment-didnt-go-through", previous(1700, StripeVerdict.NOT_TAKEN), DISCONNECTED)
    @Test fun s12() = result(
        "12-not-sure-server-not-working",
        ChargeOutcome.Unknown(PI, 2700, UnknownCause.SERVER_PROBLEM, earlierAt = at(10, 51)), 2700,
    )
    @Test fun s13() = reader("13-reader-screen-server-not-working", ReaderState.Disconnected(Messages.SERVER_PROBLEM))
    @Test fun s14() = overlay("14-checking-last-attempt-before-retry", 2700, CHECKING_LAST_PROMPT)
    @Test fun s15() = result("15-customer-already-paid", ChargeOutcome.EarlierPaymentWentThrough(2700, PI), 2700)
    @Test fun s16() = result("16-payment-successful-after-restart", ChargeOutcome.Approved(3100, PI, null, at(10, 52)), 3100)
    @Test fun s17() = result("17-didnt-go-through-after-restart", ChargeOutcome.NotCharged(LAST_NOT_THROUGH, PI, at(10, 53)), 1700)
    @Test fun s18() = result("18-payment-successful", ChargeOutcome.Approved(1500, PI, null), 1500)
    @Test fun s19() = result("19-payment-successful-with-receipt-email", ChargeOutcome.Approved(1250, PI, "jo@example.com"), 1250)
    @Test fun s20() = result("20-card-declined", ChargeOutcome.Declined(Messages.declineReason(null), PI), 900)
    @Test fun s21() = result("21-didnt-go-through-couldnt-reach-stripe", ChargeOutcome.NotCharged(Messages.NO_INTERNET, PI), 900)
    @Test fun s22() = result("22-payment-cancelled", ChargeOutcome.Cancelled, 800)
    @Test fun s23() = overlay("23-present-card", 1250, "Tap, insert or swipe the card on the reader", verifying = false)
    @Test fun s24() = charge("24-charge-screen", UiState(amountInput = "12.5", email = "jo@example.com", readiness = READY), CONNECTED)
    @Test fun s25() = reader("25-reader-screen-connected", CONNECTED)

    // Declined £31, Retry changed to £30, no internet: stopped before a £30 payment existed, so no reference.
    @Test fun s29() = result("29-didnt-go-through-retry-new-amount-couldnt-reach-stripe", ChargeOutcome.NotCharged(Messages.NO_INTERNET, null), 3000)

    // Phone sign-in refused (30-31). The phone shows 30 before `infra/mode.sh enrol`, 31 with its clock > 4 min off;
    // capture_screens.sh doesn't produce them (it needs an enrolled phone with the right time).
    @Test fun s30() = reader("30-reader-screen-phone-not-set-up", ReaderState.Disconnected(Messages.NOT_ENROLLED))
    @Test fun s31() = reader("31-reader-screen-date-or-time-wrong", ReaderState.Disconnected(Messages.CLOCK_WRONG))

    // Not reproducible with the simulated reader on the phone (26-28):
    @Test fun s26() = overlay("26-waiting-for-stripe-reader-says-remove-card", 2300, WAITING_FOR_STRIPE_PROMPT, readerNote = "Remove the card.")
    @Test fun s27() = result("27-not-sure-stripe-still-processing", ChargeOutcome.Unknown(PI, 2300, UnknownCause.STILL_PROCESSING), 2300)
    @Test fun s28() = result(
        "28-not-sure-after-restart-stripe-did-not-start",
        ChargeOutcome.Unknown(PI, 3100, UnknownCause.APP_PROBLEM, earlierAt = at(10, 48)), 3100,
    )

    private companion object {
        const val PI = "pi_3AbCdEfGhIjKlMnOpQrStUvW"
        val READY = DeviceReadiness(permissionsGranted = true, bluetoothOn = true, locationOn = true)
        val CONNECTED = ReaderState.Connected("Simulated reader", batteryPercent = 80, lowBattery = false, simulated = true)
        val DISCONNECTED = ReaderState.Disconnected()

        fun at(hour: Int, minute: Int): Long =
            LocalDateTime.of(2026, 11, 24, hour, minute).atZone(ZoneId.of("Europe/London")).toInstant().toEpochMilli()
    }
}
