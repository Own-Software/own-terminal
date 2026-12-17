<!-- Print this page in LARGE print: at least 18 pt, bold headings. It is meant to fit on one or two sheets. -->

# Taking a card payment

## 1. Get ready

- **Switch on the card reader.** Hold its button until the screen lights up.
- Keep the reader **close to the phone**.
- Open the **Own Terminal** app on the phone.
- Wait for **✓ Connected** at the top. This takes a few seconds.

## 2. Take the payment

1. Type the **amount** in pounds, for example **12.50**.
2. If the customer wants a receipt, type their **email**. (You can leave it empty.)
3. Press the big **Charge** button.
4. Ask the customer to **tap, insert or swipe** their card on the reader.
   - If the reader asks for a **PIN**, the customer types it on the reader.
5. Keep the app open until you see the result.
   - If the phone says **"Waiting for Stripe…"**, the card has been read and the phone is waiting for Stripe's
     answer. There is no Cancel button then: the payment can't be stopped any more. If the internet is slow this can
     take a minute or two. Do what the card reader asks (for example "Remove the card"), but keep the app open.
   - If the phone then says **"Checking with Stripe…"**, wait (up to 20 seconds). The card reader may say the payment
     failed when it actually went through. **The phone shows the real result**, not the reader.

## 3. The result

- **✓ Payment successful.** Done. Press **New payment**.
- **✕ Card declined.** No money was taken. Ask for another card.
- **Payment didn't go through.** No money was taken. Read the message.
- **Payment cancelled.** No money was taken.

Every failure screen shows the amount of the payment it is about, under the title. Check it: after **Retry payment**
or **Check again** it may be an earlier try, not the amount you just typed.

After a failure there are two buttons:
- **Retry payment**: the **same customer** tries again, same amount (with another card if needed).
- **New payment**: you're serving the **next customer**. The form is cleared.

- **? Not sure if the payment went through.** The phone couldn't get an answer from Stripe in time (usually the
  internet dropped). **Don't charge this customer again yet.** Press **Check again**, or look in the **Stripe app** for
  this amount. If you press **Retry payment**, the phone asks Stripe first and never charges twice. If you press
  **New payment** (next customer), a line at the top of the screen tells you what happened to the previous payment
  ("went through ✓", "didn't go through", or "still not known – check the Stripe app"). If not sure, call me.
- **✓ This customer has already paid.** After **Retry payment**: the money was taken on the last try after all.
  Nothing new was charged. Press **New payment**.
- **When you open the app** after it was closed in the middle of a payment, it first checks that payment with Stripe
  and shows the result with "Payment from 11:02, before the app was closed." Then press **New payment**.

To stop a payment: press **Cancel** in the app, or the **red ✕** on the reader. This only works until the card has
been read; after that the phone shows "Waiting for Stripe…" and the payment can't be stopped.

## 4. If something is wrong

- **"Reader not connected"**: switch the reader on, keep it close, press **Connect**.
- **"Our payment server isn't working (the internet is fine)"**: nothing you can fix on the phone. Call me. Payments
  can't be taken until it's fixed.
- **"This phone isn't set up for payments yet. Ask the person who set up the app."**: the payment server doesn't know
  this phone (yet). Nothing you can fix on the phone. Call me. (Right after I have set it up, it can take a minute or
  two: close the app and open it again, or press **Connect**.)
- **"The phone's date or time is wrong. Turn on automatic date and time."**: open the phone's **Settings → General
  management → Date and time** and turn on **Automatic date and time**. Then come back to the app and press
  **Connect**.
- **"The app couldn't start Stripe on this phone"**: close the app (swipe it away) and open it again. If it keeps
  happening, call me.
- **"Bluetooth is off"**: press **Turn on Bluetooth**.
- **"Location is off"**: press **Open Location settings** and turn Location on.
- **"Can't reach the payment server"**: check the phone has internet (Wi-Fi or mobile data), then press **Connect**.
- **"Updating the card reader"**: wait. Do not close the app. Keep the reader switched on and close by.
- **"Battery is low"**: charge the reader soon (USB cable).

## 5. Who to call

If you are unsure, **do not charge again**. Call:

**Name:** ______________________

**Phone:** ______________________

If the card reader won't work, use **Tap to Pay in the Stripe app** instead (if it is set up on this phone).
