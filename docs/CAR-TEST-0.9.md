# Car test for 0.9.0

The mod now decides about warming the battery in one place, for Android Auto and for Apple
CarPlay. It passed its tests on a computer. This page checks it in a real car. You don't need
to be a developer.

| Part | You need | Time |
|---|---|---|
| **1. Android phone** (A) | an Android phone | about 45 minutes, parked |
| **2. iPhone** (B, C, D) | an iPhone | about 2 hours, with some driving |

Do part 1 first. If something in it fails, stop there and send us what you saw.
You can do part 2 on another day.

**Safety:** do every step parked unless it says "drive". While you drive, a passenger looks
at the screen and takes notes, not the driver.

## Before you start

1. The car must be an Ioniq 5, Ioniq 6 or EV6 with HMG-API 2.0.
2. The battery must be **cold: below 20 °C (68 °F)**. Let the car stand outside for a few hours on a cool day. A warm battery isn't warmed further, so there is nothing to see.
3. In the car's own EV settings, turn **Battery Conditioning** on.
4. If you have a newer test version of this mod, remove it first (HMG-API app → **Mods**). HMG-API doesn't go back to an older version by itself.
5. Put the mod's zip in the folder `HMGAPI/updates/` on a USB stick, plug it in, then HMG-API app → **Get mods** → **Check the USB stick**.
6. Tap **Apply changes**. The question "Apply these changes?" lists **conditioning** for this mod: leave that switch on. Restart when asked.
7. For the iPhone part, ordinary CarPlay must work already, with the Wireless CarPlay + Android Auto mod (3.0 beta) and its **Shared CarPlay identity** on.
8. Pick a **fast charger (more than 50 kW) that is 20 to 60 minutes away**. Not closer: under 18 minutes the car has only 2 minutes to answer (5 on an EV6), and if it doesn't, nothing starts again until the next drive.

**Where to look.** HMG-API app → **Mods** → this mod → **View log**. Scroll to "service relay".
It shows only the last 40 lines, so look right after each step, and take a photo of it. Lines
with `[aa]` are about the Android phone, lines with `[cp]` about the iPhone. The car also shows
its own battery conditioning sign when the battery is being warmed.

Keep a USB stick with an empty folder named `egmp-aa-ev-logs` for the end: plug it in after the
test and wait for the message that the logs were copied.

---

# Part 1: Android phone

## A. Android Auto (about 45 minutes, parked)

The car must be READY (as if you were about to drive), in P. Connect the phone.

| Step | Do this | Pass |
|---|---|---|
| A1 | In Google Maps on the car's screen, start a route with your fast charger as the next stop. Wait up to 3 minutes. | The log says `start:`, then `REQUESTED`. The car's sign comes on and the log says `ACTIVE`. (More than 20 minutes away, the car may wait before it warms: `REQUESTED` is enough then.) |
| A2 | End the route. Wait 30 seconds. | The log says `cancel:` and `cancel confirmed`. The sign goes off. |
| A3 | Start the route again and wait for `start:`. Then unplug the phone (wireless: turn its Bluetooth and Wi-Fi off). Wait 1 minute. | `cancel:` again. The sign goes off. |
| A4 | Connect again. Turn **Battery Conditioning** off in the car's EV settings. Start the route. | No `start:`. One message on the screen says that Battery conditioning is off. It doesn't come again on this route. |
| A5 | Turn **Battery Conditioning** on again. End the route and start it once more. | `start:` again. |
| A6 | In the mod's settings, turn **Precondition the battery on the way to a DC fast charger** off. Wait 20 seconds. | `cancel:`, and no new `start:`. Turn the setting on again afterwards. |

**If the log says "the pack is warm":** the battery is too warm today. That isn't a failure. Try on a colder day.

**With a computer (adb), two more.** Skip them if that means nothing to you.

| Step | Do this | Pass |
|---|---|---|
| A7 | With a request running, stop Google's Android Auto app (`com.google.android.projection.sink`). | `cancel:` within about 35 seconds. |
| A8 | With a request running: `hmgapid service-restart egmp-aa-ev relay` | It cancels at once and doesn't start again on this route (`restarted`). A new route starts. |

**Part 1 passed when A1 to A6 all passed.** If one failed: turn the preconditioning setting off,
drive on as usual, and send us the photos and the step's number.

---

# Part 2: iPhone

This part finds out something nobody knows yet: whether an iPhone tells these cars which
charger comes next. It is off when you install the mod. Write down your iOS version.

## If CarPlay misbehaves: the way back

1. HMG-API app → **Mods** → this mod → settings → **Precondition the battery for Apple Maps** → **Off**.
2. **Apply changes** and restart the head unit.
3. Still wrong? Turn **EV routing for Apple Maps** off too, apply, restart.
4. Still wrong? Turn the whole mod off, apply, restart. Nothing on the head unit was changed for good.

After two crashes in a row the mod stops reading Apple Maps' route by itself and says so in the
log. To try again: set it to Off, restart, then set it back and restart.

## B. "Watch only" (about 1 hour)

The mod only reads and writes down. It asks nothing of the car.

Set **Precondition the battery for Apple Maps** to **Watch only**, apply, restart. For these steps look at the
lines with `CarPlayEV` at the top of **View log**.

| Step | Do this | Pass |
|---|---|---|
| B1 | Connect the iPhone. Use CarPlay for 5 minutes: music, Maps, a phone call. | CarPlay stays connected. The log has `status sent: result=0`, and no line `next stop: not read`. |
| B2 | Wait 2 minutes with no route. | Take a photo of the last `next stop:` line. Nothing to pass, we need the numbers. |
| B3 | Start a route to an **ordinary address** nearby. Wait 2 minutes, take a photo, end the route. | `dc=0 W` |
| B4 | The same with a **slow (AC) charger**. | `dc=0 W` |
| B5 | The same with a **fast charger you pick yourself**. | Photo. `dc=` shows its real power (150 kW is `150000`), or 0. Both are useful to know. |
| B6 | A route so **far away that Apple Maps adds charging stops** by itself. Wait 2 minutes, take a photo. | `type=2` or `type=3`, `dc=` is that charger's power, and `m=` is the distance in metres to the **first charger**, not to the end. |
| B7 | **Drive** a few kilometres on the route of B6. Take one wrong turn on purpose. | The turns still show as usual. `m=` gets smaller. The number after `gen=` stays the same. |

In all of B, "service relay" must show **no** line with `[cp] start:`. `[cp] charger ahead: … (watch only)` is right.

**B passed when B1, B3, B4, B6 and B7 passed.** If not, set it to Off and stop here.

**If the log says `next stop: not read` with a number from -30 to -35:** turn the Phone
Turn-by-Turn mod off, restart, start a route in Apple Maps, and tell us whether the cluster or
any screen shows something odd. Then turn it on again.

## C. "On" (about 45 minutes, only when B passed)

Set it to **On**, apply, restart. The battery must be cold again, and the car READY.

| Step | Do this | Pass |
|---|---|---|
| C1 | Start the route of B6, with its first charger 20 to 60 minutes away. | "service relay" says `[cp] start:`. The sign comes on, or the log stays at `REQUESTED`. |
| C2 | End the route. | `cancel:` within half a minute, and the sign goes off. |
| C3 | Start it again, then unplug the iPhone (wireless: Bluetooth and Wi-Fi off). | `cancel:` within a minute. |
| C4 | Only if both phones can be connected: guide with the Android phone first, then start a route on the iPhone. | The log keeps saying `[aa]`. The Android phone keeps the request. |
| C5 | **Drive** to a fast charger, with either phone. | The request ends when you're about 200 m from it. Write down the battery temperature at the start and at the end, if you can see it. |
| C6 | Turn the Phone Turn-by-Turn mod off, restart, start the route of B6. | Nothing odd on the cluster. Turn the mod on again. |

## D. Consumption (about 15 minutes, parked)

| Step | Do this | Write down |
|---|---|---|
| D1 | Turn **Apple Maps: use this car's learned consumption** on (it is off by default), apply, restart. Look at a long motorway route in Apple Maps. | the battery % on arrival |
| D2 | Turn it off, apply, restart. The same route. | the battery % on arrival |
| D3 | Leave it off, or turn it on again to go on testing. | |
| D4 | Compare the battery % on the dash and in Apple Maps. | both numbers; now and then they may differ by 1 |

There is no right or wrong here. The difference tells us how much the learning does.

---

## What to send us

- which steps passed and which didn't
- the car's model, the head unit's software version, HMG-API's version, the iOS version
- the photos of the log
- the `egmp-*.csv` files from the USB stick. They hold no place, no time of day and no VIN.
- if something broke: HMG-API app → **Logs** → **Record a problem** (with a USB stick in). Read the file before you send it: it can hold your phone's name or a song title.

Look at your photos before you post them: the screen can show an address.

## What the result decides

| Result | 0.9.0 ships with |
|---|---|
| A, B and C passed | everything, and preconditioning for Apple Maps **on** |
| A passed, B or C didn't | everything, and preconditioning for Apple Maps **off** |
| A didn't pass | the new controller waits; the rest ships |
