# Contributing

Issues and pull requests are welcome.

- **Bug reports**: include app version, bulb model, Android version, and
  the in-app log (pairing screen log screenshot is very helpful).
  Never include your Lepro password or Wi-Fi password.
- **Device support reports**: if pairing/control works (or not) on a bulb
  model other than B1, please open an issue with the model and the
  scan result line (pid / v number).
- **Code**: keep changes small. Protocol/crypto changes should come with
  unit-test vectors (`app/src/test/`). CI runs `./gradlew testDebugUnitTest`.
- Building a fully working APK needs the MQTT client key asset, which is
  not in this repo (see README). Unit tests do not need it.
