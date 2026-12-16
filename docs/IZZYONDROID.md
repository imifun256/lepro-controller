# IzzyOnDroid inclusion — status and submission text

Status: **not submitted — maintainer decided not to pursue IzzyOnDroid inclusion (2026-12-16)**. Kept for reference; fastlane metadata is retained as it is reusable elsewhere. Metadata prepared in `fastlane/metadata/android/`
(en-US + ja-JP: title, short/full description, icon, changelog for
versionCode 12). Screenshots are still missing (maintainer retake pending:
existing screenshots contain an email address / SSID).

## Honest blockers / anti-features to declare

1. **AI policy**: IzzyOnDroid's App Inclusion Policy states it is strongly
   opposed to apps fully or partly created by generative AI ("Vibe-coded
   apps will be rejected"). This app was developed with substantial AI
   assistance (human-directed, human-tested on a real B1 bulb). This must be
   disclosed in the request; rejection is likely.
2. **Non-free network service** (`NonFreeNet`): control requires the
   proprietary Lepro cloud (REST + MQTT). No local-only mode.
3. **Non-free dependency in the APK**: the release APK bundles a client key
   asset derived from the official app (`mqtt_client_key.pem`), which is not
   in this repo and cannot be redistributed. The app cannot be built into a
   working APK from source alone; reproducible builds are therefore not
   possible. The key is arguably essential for core functionality, which the
   policy says may be tolerable, but it must be declared.
4. Permissions: INTERNET (Lepro cloud), BLUETOOTH_SCAN/CONNECT +
   ACCESS_FINE_LOCATION (BLE pairing scan on older Android),
   ACCESS_WIFI_STATE (prefill current SSID), FOREGROUND_SERVICE(+DATA_SYNC)
   + POST_NOTIFICATIONS (animation service with stop notification).
   No trackers/analytics/ads. APK ~0.8 MB, signed with a release key,
   not debuggable. Package: `dev.imifun.leprocontroller`, MIT license.

## Submission step (maintainer only)

Inclusion requests moved from GitLab to Codeberg and require a Codeberg
account, so only the maintainer can file it:

1. Add clean screenshots to
   `fastlane/metadata/android/en-US/images/phoneScreenshots/` (and ja-JP).
2. Sign in at https://codeberg.org and open
   https://codeberg.org/IzzyOnDroid/repodata/issues/new/choose
3. Choose the "App Inclusion Request" form, title `[AppRequest] Lepro Controller`,
   and fill it with the text below, including the AI disclosure.

## Ready-to-paste request fields

- App name: Lepro Controller
- Package ID: dev.imifun.leprocontroller
- Source code: https://github.com/imifun256/lepro-controller
- License: MIT
- Categories: Internet / System (smart-home light control)
- Summary: Unofficial Lepro smart bulb client: control, animations,
  BLE Wi-Fi pairing (full description in fastlane metadata)
- Releases: signed APKs attached to GitHub tagged releases
  (`lepro-controller-vX.Y.apk`), ObtainX/Obtainium compatible
- Fastlane metadata: present (en-US + ja-JP)
- Anti-features: NonFreeNet (Lepro cloud required); bundled non-free client
  key asset derived from the official app, not in repo, essential for MQTT;
  no trackers
- AI tools usage: substantial AI assistance in writing the code,
  human-directed and verified on real hardware (B1 pairing 2026-12-16).
  Disclosed per policy; understood this may lead to rejection.
