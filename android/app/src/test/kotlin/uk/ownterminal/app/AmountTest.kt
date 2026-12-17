package uk.ownterminal.app

import uk.ownterminal.app.money.AmountCheck
import uk.ownterminal.app.money.AmountInput
import uk.ownterminal.app.money.checkAmount
import uk.ownterminal.app.money.formatPence
import uk.ownterminal.app.money.isValidOptionalEmail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AmountTest {
    private fun type(keys: String) = keys.fold("") { acc, c -> AmountInput.press(acc, c) }

    @Test fun `typing builds pounds and pence`() {
        assertEquals("12.50", type("12.50"))
        assertEquals(1250L, AmountInput.toPence(type("12.50")))
        assertEquals(1250L, AmountInput.toPence(type("12.5")))
        assertEquals(1200L, AmountInput.toPence(type("12.")))
        assertEquals(1200L, AmountInput.toPence(type("12")))
    }

    @Test fun `no more than two decimals and one point`() {
        assertEquals("1.23", type("1.234"))
        assertEquals("1.2", type("1..2"))
    }

    @Test fun `leading point and leading zeros`() {
        assertEquals("0.5", type(".5"))
        assertEquals(50L, AmountInput.toPence(type(".5")))
        assertEquals("5", type("005"))
    }

    @Test fun `pound digits are capped`() {
        assertEquals("99999", type("9999999"))
    }

    @Test fun `backspace and display`() {
        assertEquals("12.", AmountInput.backspace("12.5"))
        assertEquals("", AmountInput.backspace(""))
        assertEquals("£0.00", AmountInput.display(""))
        assertEquals("£12.50", AmountInput.display("12.5"))
    }

    @Test fun `rejects non numeric input`() {
        assertNull(AmountInput.toPence("abc"))
        assertNull(AmountInput.toPence("1,000"))
        assertNull(AmountInput.toPence("-5"))
        assertNull(AmountInput.toPence("1.234"))
        assertNull(AmountInput.toPence(""))
        assertEquals("12", type("1a2"))
    }

    @Test fun `limits`() {
        assertEquals(AmountCheck.Empty, checkAmount("", 100_000))
        assertEquals(AmountCheck.Empty, checkAmount("0.00", 100_000))
        assertEquals(AmountCheck.TooSmall, checkAmount("0.29", 100_000))
        assertEquals(AmountCheck.Ok(30), checkAmount("0.30", 100_000))
        assertEquals(AmountCheck.Ok(100_000), checkAmount("1000", 100_000))
        assertEquals(AmountCheck.TooLarge(100_000), checkAmount("1000.01", 100_000))
    }

    @Test fun `formatting uses integer pence`() {
        assertEquals("£0.30", formatPence(30))
        assertEquals("£1,234.56", formatPence(123_456))
        assertEquals("£1,000,000.00", formatPence(100_000_000))
    }

    @Test fun `email is optional but must look valid`() {
        assertTrue(isValidOptionalEmail(""))
        assertTrue(isValidOptionalEmail("  "))
        assertTrue(isValidOptionalEmail("jo.bloggs+shop@example.co.uk"))
        assertTrue(isValidOptionalEmail(" a@b.io "))
        assertFalse(isValidOptionalEmail("jo@"))
        assertFalse(isValidOptionalEmail("jo@example"))
        assertFalse(isValidOptionalEmail("jo example.com"))
    }
}
