# Lepro Controller

[日本語](README.md) | **English**

[![CI](https://github.com/imifun256/lepro-controller/actions/workflows/ci.yml/badge.svg)](https://github.com/imifun256/lepro-controller/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/imifun256/lepro-controller)](https://github.com/imifun256/lepro-controller/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

Unofficial Android client for Lepro smart bulbs: login, control,
animations, and BLE Wi-Fi pairing — no official app needed.

> ⚠️ Unofficial app, not affiliated with Lepro. Use at your own risk.
> The UI is currently in Japanese.

## Features

- Login (automatic/manual region selection, credentials encrypted with
  AndroidKeyStore, auto-login)
- On/off, brightness, color (swatches + hue/saturation sliders),
  white 2700–6500K
- Real-time state over MQTT; full-screen loading screen while disconnected
- Animation editor (steps: color, brightness, duration, fade/step,
  loop, speed, update rate, save/load)
- Presets: Breathing (light blue) / Rainbow cycle / Sunset / Candle
  - Animations run in a foreground service (continue with screen off,
    stoppable from the notification, max 5 updates/sec)
  - Smooth transitions via HSV interpolation on a fixed-rate timeline
- **Wi-Fi setup (pairing)**: BLE scan finds bulbs in pairing mode,
  sends SSID/password, and registers the bulb to your account
  (newer bulbs only, see below)

## Install (Obtainium / ObtainX)

<a href="https://apps.obtainium.imranr.dev/redirect.html?r=obtainium://add/https://github.com/imifun256/lepro-controller"><img src="docs/badge_obtainium.png" alt="Get it on Obtainium" width="161"></a>

Tap the badge on your phone to open Obtainium's Add App screen pre-filled with this repository (in ObtainX, add the same URL manually).

1. Install [ObtainX](https://github.com/bikram-agarwal/ObtainX) (or Obtainium)
2. Add this repository URL: `https://github.com/imifun256/lepro-controller`
3. Install the latest APK from Releases; ObtainX will notify you of updates

Manual install: download `lepro-controller-vX.Y.apk` from
[Releases](https://github.com/imifun256/lepro-controller/releases) and open it.

## Notes

- **Lepro allows one session per account.** Logging in here logs out the
  official app / web client on the same account, and vice versa. Creating a
  second account, sharing the device to it, and using that account here is
  recommended.
- Control goes through the Lepro cloud (REST + MQTT), so an internet
  connection is required. Phone and bulb do not need to be on the same Wi-Fi
  (except during pairing).

## Wi-Fi setup (pairing)

1. Put the bulb in pairing mode: toggle the wall switch OFF→ON 4 times at
   roughly 2-second intervals. Blue blinking means pairing mode.
   - ⚠️ Resetting erases the bulb's current Wi-Fi settings. Only do this
     when you are ready to set it up again.
2. In the app: "📶 Wi-Fi設定" → "ペアリング中の電球をスキャン"
   (Bluetooth permission required)
3. Select the bulb and enter a 2.4GHz Wi-Fi SSID and password
   (bulbs are 2.4GHz only; the current SSID is pre-filled)
4. Tap "この電球にWi-Fiを設定する" and wait for completion

Supported: newer Wi-Fi+Bluetooth bulbs (advertisement versionCode > 1).
Older bulbs (versionCode = 1) are not supported; the app says so on screen.

⚠️ **Pairing mode times out and the bulb returns to its previous state.**
Once it blinks blue, scan and set it up right away without waiting.

## Supported devices

| Model | Control | Pairing | Notes |
|---|---|---|---|
| B1 (pid=49, v2) | ✅ verified | ✅ verified (2026-12-16) | Developer's bulb |
| Other newer bulbs (v>1) | untested | untested | [Reports](https://github.com/imifun256/lepro-controller/issues/new?template=device_report.md) welcome |
| Older bulbs (v=1) | cloud control may work | ❌ unsupported | LampUX line not supported |

## Privacy

- Credentials are stored only on-device, encrypted with AndroidKeyStore.
  Nothing is sent to any developer server.
- No analytics or tracking. The app only talks to the Lepro cloud.

## Build

Honest prerequisite: **this repository alone cannot produce an APK that
connects to a bulb.** MQTT requires a client key derived from the official
app (`app/src/main/assets/mqtt_client_key.pem`), which cannot be
redistributed and is therefore not included. It only works if you provide
the key yourself. Unit tests (protocol / pairing byte-exact vectors) run
without the key and are exercised in CI.

- Unit tests: `./gradlew testDebugUnitTest` (Android SDK required)
- APK (normal environment): `./gradlew assembleRelease`
  (`sdk.dir` in `local.properties`, key asset in place, your own signing key
  via `keystore/keystore.properties`: `storePassword` / `keyPassword` / `keyAlias`)
- Official release APKs are built with `./build-manual.sh`
  (kotlinc + aapt2 + d8 + apksigner) due to the developer's environment

### Release process (maintainers)

1. Bump versionCode / versionName in `app/build.gradle` and `build-manual.sh`
2. Build and sign with `./build-manual.sh` (same key; losing it means
   updates can no longer be installed over existing installs)
3. `gh release create vX.Y ...` with the asset renamed to
   `lepro-controller-vX.Y.apk`

## Protocol

The cloud/MQTT protocol is based on the MIT-licensed analysis in
[Wheemer/lepro-cloud](https://github.com/Wheemer/lepro-cloud)
(see `LICENSE.lepro-cloud`). BLE provisioning is an original implementation
based on analysis of the official app.

## License

MIT License (`LICENSE`). Third-party components: see `NOTICE.md`.

See `CHANGELOG.md` for history and `SECURITY.md` for vulnerability reports.
