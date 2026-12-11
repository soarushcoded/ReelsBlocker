# Reels Blocker

An Android app that blocks **only** YouTube Shorts and Instagram Reels, and nothing else. Normal
YouTube videos, Instagram DMs, Stories, the feed and every other website keep working. Unlocking
needs a friend: either a Friend PIN that only they know, or their phone approving it over
encrypted Bluetooth.

Built as a commitment device for my own phone (Samsung Galaxy S24), with Claude.

> **Status:** compiles cleanly (Gradle, zero warnings), and the Bluetooth friend connection has
> been tested working on real phones. It's a personal project under active testing. The view IDs it recognises in YouTube, Instagram and One UI change with app updates,
> so expect to adjust [`BlockerSignatures.kt`](app/src/main/java/com/reelsblocker/service/BlockerSignatures.kt).

## What it does

| | |
|---|---|
| **Surgical blocking** | Detects only the full-screen Shorts player / Shorts tab and the Reels viewer / Reels tab, in split-screen and pop-up windows too, and sends you back. |
| **Browsers** | Reads **only the address bar** (never page content) of Chrome, Custom Tabs, Samsung Internet, Firefox, Brave, Edge and others; blocks `youtube.com/shorts` and `instagram.com/reel(s)` URLs. |
| **One DM-shared Reel** | A Reel a friend sends you in DMs can be watched once; swiping to a second Reel bounces you back to the chat. |
| **Lock / unlock** | Locking needs no PIN: lock until unlocked, or for a set time (hours + minutes). Unlocking needs one of up to 5 Friend PINs, a paired friend's phone, or the timer ending. |
| **Friend control over BLE** | A paired friend nearby can send *Unlock*, *Lock* or *Lock for X h Y m*. Nothing happens until the phone's owner taps **Approve** (optional "Allow Instant Lock" per friend for lock commands). |
| **Anti-tamper** | While locked: blocks the Accessibility, Device-admin, Date & time and Private-space settings, this app's App Info / Force stop / Clear data, its uninstall dialogs, and Secure Folder. Device admin blocks uninstalling. |

## Security design

- **Encrypted vault:** all state is one JSON blob sealed with AES-256-GCM under a single
  Android Keystore key (StrongBox when available, TEE otherwise), written atomically through
  DataStore. If the vault fails authentication, the app **fails closed** (stays locked) and never
  overwrites the original ciphertext.
- **PINs:** never stored. Each is a PBKDF2-HMAC-SHA256 hash (150,000 iterations, 16-byte salt).
  Checking compares against **every** slot in constant time. Wrong PINs trigger escalating
  cooldowns (1 min, 5 min, 30 min, 2 h). The keypad is in-app, so a PIN never passes through
  a keyboard app or becomes a `String`.
- **Tamper-proof timers:** timed locks and cooldowns use `SystemClock.elapsedRealtime()` (not
  the wall clock), are checkpointed every 60 s, and are re-anchored after a reboot using the boot
  count. Changing the time or rebooting can only make a lock longer.
- **QR pairing:** X25519 key exchange (native JCA, API 33+). HKDF-SHA256 derives the shared key
  and a **6-digit Safety Number**; both owners compare it to defeat man-in-the-middle attacks.
- **BLE protocol:** a rotating 8-byte privacy beacon (random salt + truncated HMAC, so it carries
  no IDs), an HMAC-authenticated challenge with a single-use 10 s nonce, and a 32-byte
  AES-256-GCM command. A failed check gets no response at all (zero-oracle).
- **Owner Approval Gate:** a verified command waits up to 30 s for the owner. It is approved
  through a `FLAG_SECURE` dialog or a notification whose buttons carry a single-use 128-bit token
  to a non-exported receiver, and need the device unlocked.
- **Hardening:** `FLAG_SECURE` and hidden overlays on every window, touches dropped when obscured
  (anti-tapjacking), all components non-exported except what the system must bind, backups and
  device-to-device transfer disabled, no secrets ever logged (and all logging stripped from
  release builds by R8).

## Building

Requirements: Android Studio with JDK 17–21 for Gradle, Android SDK Platform 36.

```
git clone https://github.com/soarushcoded/ReelsBlocker.git
```

Open the folder in Android Studio, let Gradle sync, then **Run** on a device with Android 13+
(`minSdk 33`, `targetSdk 36`).

The library versions are pinned on purpose: newer AndroidX/Compose releases need
`compileSdk 37`. Don't accept the "upgrade AGP" prompts unless you move to `compileSdk 37`.

## First-time setup on the phone

1. Grant the four checklist items in the app: Accessibility service, Device admin,
   Notifications, Battery unrestricted.
2. Samsung tips: turn off **Auto Blocker** if it blocks the install. If the Accessibility toggle
   is greyed out, open App info → ⋮ → **Allow restricted settings**. On Android 17, keep
   **Advanced Protection** off.
3. Add at least one Friend PIN (hand the phone to your friend), or pair a friend's phone via QR.
4. Tap **Arm blocker**, then **Lock Reels** whenever you want.

**Escape hatch:** if you're ever stuck locked, boot into Safe Mode (hold *Power off*), turn off
the app's device admin, then uninstall. The app deliberately does not block Safe Mode.

## Project layout

```
app/src/main/java/com/reelsblocker/
├── data/        vault model + AES-GCM Keystore vault
├── security/    PIN hashing, HKDF, buffer wiping
├── state/       lock state machine + LockController (single source of truth)
├── service/     accessibility blocker + BlockerSignatures.kt (all app view IDs)
├── ble/         QR pairing crypto, BLE protocol, GATT server/client, approval gate
├── admin/       device-admin receiver
├── receiver/    boot / shutdown timer checkpoints
└── ui/          Jetpack Compose (Material 3) dashboard, PIN keypad, QR pairing
```

## Privacy

The app's own code makes no network requests and collects nothing. The Accessibility service looks
only for the specific Shorts/Reels/settings screens listed in `BlockerSignatures.kt`, and in browsers
only at the address bar. Note: the Google ML Kit barcode library (used only for the QR-pairing
camera) adds the `INTERNET` permission to the merged manifest, and Google Play services may send
its own diagnostics.

## Built with Claude

Designed and written with Claude (in the Claude app), working in phases from a detailed security
spec. Claude wrote the code, wrote it straight into the Android Studio project on my laptop, and
ran the Gradle builds there, fixing errors and warnings until the project compiled cleanly.

## License

[MIT](LICENSE)
