# Tether — our own NetShare replacement

Share your phone's mobile data with your PC. No root. No app on the PC.
No ads, no paid unlock, no account.

**Working title:** Tether (rename later).

## What v2 does

- Your phone creates a Wi-Fi Direct network (like a hotspot). Your PC
  joins it like any Wi-Fi network.
- An embedded HTTP proxy runs on the phone (default port **8080**). You
  type the phone's address once into Windows 11 proxy settings, and the
  PC's internet flows through the phone's mobile data.
- **Honest status.** v1 claimed SHARING as soon as the proxy socket
  existed, even if the Wi-Fi Direct group had never formed. v2 only
  says SHARING when the group is really formed (real SSID, passphrase
  and group-owner IP), the proxy is alive, **and the self-test passes**:
  the phone fetches `https://example.com` through its own proxy. Until
  then it says "Starting…" or "Not ready — <specific reason>".
- **Pre-flight checklist.** Before Start, the app checks Wi-Fi ON,
  Location ON, mobile data ON and permissions granted. Each failing row
  opens the exact Settings page that fixes it. (ColorOS silently fails
  Wi-Fi Direct with Location off — v1 never checked.)
- **Real device list.** Joined devices from the Wi-Fi Direct group,
  merged with proxy traffic per IP (matched through the ARP table),
  each with data used. No more counting TCP connections — and no more
  negative counts.
- **PC setup card in the app.** Numbered steps on the main screen with
  the real SSID, password and proxy address, each with a tap-to-copy
  button, plus the one-line warning for the most common problem (PC
  joined the Wi-Fi but the proxy was never set).
- **USB mode (Tethernet-style fallback).** Same proxy, no Wi-Fi at
  all: enable USB debugging, connect the cable, run
  `adb reverse tcp:<port> tcp:<port>` on the PC, set the PC proxy to
  `127.0.0.1:<port>`. For when Wi-Fi Direct misbehaves.
- **A watchdog** that actually tests the connection: every 15 seconds
  it checks the group and the proxy, re-runs the self-test, and
  rebuilds whatever died (5-attempt cap, then it surfaces the failure
  instead of looping forever). Every event goes to the on-screen log
  (now in a bottom sheet).
- **Modern UI.** Material 3 dark theme, big status card with a live
  indicator, step cards, copy buttons, device list, settings card.
- First-launch **ColorOS setup checklist**: the three switches Oppo
  phones need so the system stops killing the app mid-session.
- Settings: proxy port (default 8080), Wi-Fi/USB mode, optional
  auto-start on boot.

## What v2 fixed from the v1 test (25 Nov)

The 25 Nov test showed: app said SHARING, 0 devices connected,
websites would not load on the PC. Three separate causes:

1. **The status lied** — SHARING was shown as soon as the proxy
   socket existed, group or no group. Now the state machine requires
   group + proxy + passing self-test.
2. **The proxy itself could never have served a page.** v1's
   `readLine()` kept the trailing `\r` on every line, so the blank
   line ending the headers came back as `"\r"` instead of `""` — the
   header loop never saw the end of the headers, and every request
   (plain HTTP and CONNECT/HTTPS alike) hung until the 60-second
   socket timeout, then died without a response. Fixed in v2, and
   proven by the self-test: if this bug ever comes back, the status
   says "Proxy FAILED" instead of pretending to share.
3. **No proof and no steps.** The proxy address was plain text with
   no copy button and no setup steps, so there was no way to tell
   whether the PC had even been configured. Now the app shows the
   steps, the copy buttons, and the self-test result.

## What v2 does NOT do (honest)

- **The PC still has to set the proxy once** — exactly like NetShare.
  There is no zero-setup NAT without root/Shizuku. (The Shizzi route
  is the v3 idea, not this build.)
- **Some apps on the PC won't work through it.** Anything that ignores
  the system proxy setting (some games, some chat apps, some launchers)
  cannot see the internet through a proxy. Normal browsing, YouTube,
  downloads and most apps work fine. This is the same limit NetShare
  and TetherFi have.
- **If mobile data drops when the group starts, v2 tells you — it
  does not fix it.** The self-test will say FAILED and the status
  will say so plainly. If the phone's own browser also loses internet
  while sharing, the group is stealing the data connection, and the
  fix needs the Shizuku route (v3).
- **Stability is unproven on a real phone.** See TESTING.md — that is
  the test that decides whether v2 is good enough.

## How to get the APK (no Android Studio needed)

The developer laptop is a weak 4GB machine that cannot run Android
Studio well, so the APK is built in the cloud by GitHub Actions:

1. Create a repo on GitHub (your account — the assistant does **not**
   create repos or push code; that step is yours).
2. Upload / push this whole folder to the repo (main branch).
3. Open the repo → **Actions** tab → the latest "Build debug APK" run.
4. When it finishes green, download the **tether-debug-apk** artifact
   (it contains `app-debug.apk`).
5. If the run goes red, open the failed step's log — it will name the
   exact compile error, and that is what gets fixed next.

## Install on the ColorOS phone

1. Send `app-debug.apk` to the phone (USB, WhatsApp to yourself, or
   Google Drive — whatever is easiest).
2. Tap it to install. Allow **Install unknown apps** when the phone asks.
3. Open Tether. The **ColorOS setup checklist** appears first. Do all
   three, in order:
   1. **Battery → Unrestricted** — Settings → app page → Battery usage →
      Unrestricted (NOT Optimised).
   2. **Auto-launch ON** — same app page → Auto-launch → ON.
   3. **Lock Tether in Recents** — Recents screen → find Tether → pull
      the card down → tap the lock icon.
4. Tap **Done — start sharing**.

Skip these and ColorOS will kill the app mid-session. That is not a bug
in the app — it is the phone doing its job unless you tell it not to.

## Updating (from inside the app, since 0.2.1)

No more APK links after this install. On every open, Tether quietly
checks a small file in the repo (`version.json`) for a newer version:

- Nothing newer → nothing shows. Tap **"Check for updates"** in the
  Settings card any time to check by hand — it always reports the
  result ("You're on the latest version (0.2.1)" / "Update available:
  0.2.2 — …" / "Couldn't check — …, try again").
- Newer version → an **Update available** card appears with the
  version and what's new. Tap **"Download & install"**: the APK
  downloads (progress bar shows), then Android's installer opens.
- The first time, Android requires you to allow installs from Tether
  once (Settings → Install unknown apps → Tether). The app opens that
  exact page and explains why. After that, updates install from
  inside the app.
- Android still shows its own install confirmation every time — that
  is the system, not a bug.

Releases work like this: the newest APK is always at
`releases/tether-latest.apk` in the repo (overwritten on each
release), and `version.json` in the repo root says which version it
is. If the check ever says "Update file is broken", version.json is
wrong — the fix is in the repo, not the app.

## Set up the PC (Windows 11, once only)

The app shows these steps on its main screen, with the real values
filled in and copy buttons:

1. On the phone, tap **START SHARING**. The screen shows the network
   name, its Wi-Fi password, and the proxy address.
2. On the PC, join that Wi-Fi network with the password shown.
3. Windows 11: **Settings → Network & internet → Proxy → Manual proxy
   setup → Use a proxy server → ON**.
4. Type the address (the IP before the colon) and the port (the number
   after the colon, usually 8080). Save.
5. Open a browser on the PC — it should load. If a page fails, check
   the phone's watchdog log first — and check the status card: if it
   doesn't say SHARING with a passing self-test, the phone is telling
   you the problem.

To stop: tap **STOP SHARING** on the phone, and turn the PC's manual
proxy back OFF (otherwise the PC keeps looking for a proxy that is gone).

## USB mode (no Wi-Fi at all)

1. On the phone, switch the mode at the top of the main screen to
   **USB cable** and tap **START SHARING**.
2. Enable USB debugging on the phone (Settings → About phone → tap
   Build number 7 times, then Developer options → USB debugging ON).
3. Connect the phone to the PC with a USB cable and allow USB
   debugging when the phone asks.
4. On the PC (adb installed), run: `adb reverse tcp:8080 tcp:8080`
   (the app shows the exact command for your port, with a copy button).
5. Set the PC proxy to `127.0.0.1:8080` and browse.

## How to test

See **TESTING.md** — the exact test on the Oppo, and the five things
to report back (group SSID seen on the PC? self-test OK? devices
listed? pages load? watchdog log?).

## Project layout

```
app/src/main/java/com/tonda/tether/
  MainActivity.kt        Material 3 UI: status card, pre-flight, PC/USB
                         setup cards, device list, settings, log sheet,
                         in-app update card + "Check for updates"
  AppUpdater.kt          In-app updates: version.json check, APK download
                         with progress, FileProvider install handoff
  Preflight.kt           Wi-Fi / Location / mobile data / permission checks
  TetherService.kt       Foreground service + state machine + self-test +
                         watchdog + device list (ARP merge)
  ProxyServer.kt         Embedded HTTP proxy (plain sockets, no libraries)
                         + per-IP byte accounting
  WifiDirectManager.kt   Wi-Fi Direct group create/remove/monitor +
                         discoverPeers (keeps the group advertising)
  ColorOsSetupActivity.kt  First-launch ColorOS checklist (Material 3)
  BootReceiver.kt        Optional auto-start on boot (uses saved mode)
  TetherPrefs.kt         Settings storage (port, mode, auto-start)
  version.json           Newest version info for the in-app updater
                         (versionCode, versionName, apkUrl, notes)
  app/src/main/res/xml/file_paths.xml
                         FileProvider paths for the downloaded update APK
.github/workflows/build-apk.yml   Builds the debug APK in the cloud
TESTING.md                 The exact test on the Oppo
```

## TODO (needs the real phone)

- Wi-Fi Direct group behaviour on ColorOS: does the group start while
  mobile data is on, or does data drop (the NetShare bug)? The
  self-test answers this in one run — if it says FAILED while the
  phone's own browser also has no internet, the group steals the data
  connection.
- Is the group-owner IP reliably `192.168.49.1`? (v2 never assumes it
  — it always uses the real address from WifiP2pInfo — but note what
  the real one is.)
- Does the group survive the screen locking?
- Proxy throughput under load (dozens of parallel browser connections).
- Does the device list merge names correctly (ARP table readable on
  ColorOS)?
