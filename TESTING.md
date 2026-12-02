# Testing Tether v2 on the Oppo

This is the exact test to run on the real phone — the same test as
25 Nov, plus the new checks v2 adds. Do the Wi-Fi test first; USB mode
is the fallback if Wi-Fi mode still misbehaves.

## Get the APK

Same as v1: push this folder to the repo, open the repo → **Actions**
→ the latest "Build debug APK" run → download the
**tether-debug-apk** artifact → send `app-debug.apk` to the phone and
tap it to install. Allow **Install unknown apps** when asked.

Uninstall the v1 Tether first, or install over it — either works, but
a clean install avoids any old settings confusing the test.

## 0. ColorOS setup (first launch only)

Open Tether. The ColorOS checklist appears first. Do all three, in
order: **Battery → Unrestricted**, **Auto-launch ON**, **Lock Tether in
Recents**. Tap **Done — start sharing**. Skip these and ColorOS will
kill the app mid-session — that looks exactly like "the app turned my
data off".

## 1. Wi-Fi mode test (the main test)

1. On the main screen, make sure **Wi-Fi** is selected at the top
   (not "USB cable").
2. **Pre-flight checklist** — all four rows must be green before Start
   will work:
   - Wi-Fi is on
   - Location is on
   - Mobile data is on
   - Permissions granted

   If any row says FIX, tap it — it opens the exact Settings page.
   (If Location is off, ColorOS fails Wi-Fi Direct silently — this is
   the check v1 was missing.)
3. Tap **START SHARING**. Watch the big status card. You should see:
   - "Starting…" for a few seconds, then
   - **SHARING**, and underneath: **"Proxy self-test: OK in …ms"**.

   The self-test is the new proof: the phone fetched a page through
   its own proxy, so internet really flows. If the card instead says
   **"Not ready — …"** or **"Failed — …"**, read the reason — that is
   the diagnosis, not a mystery. Note the exact words and move to
   "What to report back" below.
4. The **Your network** card now shows the real network name, Wi-Fi
   password and proxy address, each with a **Copy** button. Tap Copy
   on the proxy address.
5. **On the PC:** join that Wi-Fi network with the password shown.
6. **On the PC:** Windows 11 → **Settings → Network & internet →
   Proxy → Manual proxy setup → Use a proxy server → ON**. Paste the
   proxy address (the IP before the colon) and the port (usually
   8080). Save.
7. Open a browser on the PC. It should load.
8. Look at the phone's **Devices** list — the PC should appear, with
   data used next to it. Browse / play a YouTube video for a few
   minutes and watch the number grow.
9. Lock the phone screen for 10 minutes mid-session, then check the
   PC still loads pages — ColorOS is most aggressive with the screen
   off.

### What to report back (Wi-Fi mode)

Answer these five, exactly:

1. **Group SSID seen on the PC?** Did the phone's network name show
   up in the PC's Wi-Fi list, and did the PC join it?
2. **Proxy self-test OK?** What did the status card say — "OK in
   …ms", or "Not ready — …" / "Failed — …" with what exact words?
3. **Devices listed?** Did the PC appear in the Devices list, with
   data used?
4. **Pages load?** After setting the Windows proxy, did the browser
   load? If not, what did the browser show (which error)?
5. **Watchdog log** — open **View watchdog log** on the phone and
   send what it says (especially any "restarting" lines and how many).

If the self-test says FAILED, also say: was mobile data still on
when it failed (check the phone's status bar — is the 4G/5G icon
there?), and did the phone's own browser still load a page?

## 2. USB mode test (fallback, if Wi-Fi mode fails)

1. On the main screen, tap **USB cable** at the top.
2. Tap **START SHARING**. The status card should go to SHARING with
   a passing self-test — no Wi-Fi network is involved at all.
3. On the phone: **Settings → About phone → tap Build number 7
   times**, then **Developer options → USB debugging ON**.
4. Connect the phone to the PC with a USB cable. Allow USB debugging
   on the phone when it asks.
5. On the PC (adb must be installed — it comes with Android Studio,
   or the standalone platform-tools): run
   `adb reverse tcp:8080 tcp:8080` (tap **Copy adb command** in the
   app for the exact line).
6. Set the PC proxy to **127.0.0.1:8080** (tap **Copy proxy address**
   in the app).
7. Open a browser — it should load.

Report back the same five things as the Wi-Fi test, plus whether
`adb reverse` printed any error.

## 3. What the results mean

- **SHARING + self-test OK + pages load:** v2 works. Use it.
- **SHARING + self-test OK + pages DON'T load:** the PC's proxy
  setting is wrong (step 2 in the app's "Set up the PC" card) — the
  most common problem. Re-check the address and port, and that
  Manual proxy setup is ON.
- **"Not ready — Proxy FAILED — …":** the proxy is up but no
  internet flows through it. Most likely mobile data dropped when
  the group started (the NetShare bug) — check whether the phone's
  own browser still loads a page while sharing. If the phone itself
  has no internet while sharing, that is the finding: the group
  steals the data connection, and the fix needs the Shizuku route
  (v3), not more proxy work.
- **"Failed — Couldn't create the Wi-Fi Direct group":** ColorOS is
  blocking the group — usually Wi-Fi or Location off (the pre-flight
  checklist catches this), or the ColorOS setup steps were skipped.
- **Devices list empty but pages load:** the proxy works but the
  device list can't see the PC (ARP table unreadable on this build).
  Annoying, not fatal — report it.

## 4. Test the updater

This build (0.2.1) is the first one with in-app updates — so the
check itself can be tested now, even though there is no newer version
to download yet.

1. Install 0.2.1 (this build — from the Actions artifact, the last
   time you need a link).
2. Open Tether. Look at the **Settings** card at the bottom: it
   should say **"Version 0.2.1"**.
3. Tap **"Check for updates"**. It must say **"You're on the latest
   version (0.2.1)"** — because version.json in the repo says
   versionCode 3, and 0.2.1 is versionCode 3. No update card should
   appear.
4. The automatic check runs once every time the app opens. With
   nothing newer available, it shows nothing — that is correct, not
   a failure.

The real end-to-end test (a newer version appearing, the card
showing, Download & install working) happens on the **next** release:
when 0.2.2 ships, 0.2.1 should offer the update by itself on open.

What to report if the check fails:

- **"Couldn't check — No internet connection"** — the phone had no
  data at that moment. Turn mobile data on and tap again.
- **"Couldn't check — Check timed out"** — the server was too slow
  or data was off. Try again on a better signal.
- **"Couldn't check — Update file is broken"** — version.json in
  the repo is wrong (a bad push). Say so exactly; the fix is in the
  repo, not the app.
- If the button does nothing at all (no message, no card), say so —
  that is a different bug.

## Known limits (still true in v2)

- The PC still has to set the proxy once — exactly like NetShare.
  There is no zero-setup NAT without root/Shizuku.
- Apps on the PC that ignore the system proxy (some games, some chat
  apps, some launchers) still won't work. Browsing, YouTube and
  downloads work.
- USB mode needs adb installed on the PC.
