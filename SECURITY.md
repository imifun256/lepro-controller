# Security Policy

## Reporting a vulnerability

Please report security issues via
[GitHub private vulnerability reporting](https://github.com/imifun256/lepro-controller/security/advisories/new)
if available, or open an issue **without** including credentials, tokens,
Wi-Fi passwords, or other secrets.

## Notes

- Lepro account credentials are stored only on-device, encrypted with
  AndroidKeyStore. The app has no analytics or tracking.
- This is an unofficial client. It talks to Lepro's cloud API; account
  security ultimately depends on Lepro's service.
- Release APKs are signed with the maintainer's key. Verify the SHA256
  listed in each GitHub Release before installing.
