# PicoCU security policy

The v0.6.5 debug preview is for controlled testing. Security fixes target the
current development line. Report issues privately to Lethewind using the
repository's private vulnerability reporting channel when enabled. If the
channel is unavailable, request a private contact from the maintainer before
sharing details. Keep exploit details, device identifiers, screenshots,
credentials and private logs out of public issues. Include the affected version,
a minimal synthetic example, impact and a way to follow up. The response
targets are three business days for acknowledgement and seven days for a
critical fix or mitigation.

Accessibility access permits reading and controlling other apps. Prefer a
local ADB forward. The LAN service starts disabled, uses plaintext HTTP and a
shared bearer token, and is suitable only on an isolated, trusted network.
Only a single authenticated discovery result is cached. Use `--lan-host` to select among multiple devices. The token preview contains eight hex digits of its SHA-256 digest. A listener blocks authenticated routes for 60 seconds after ten failed attempts from one address in a minute. Disable LAN and rotate the
device token if it leaks. Remove host copies and revoke ADB authorizations.
Stop control from the device UI and turn off the accessibility service to
withdraw access. Native XR captures use system screenshot storage. Check for
remaining images on the headset after use.

The Copilot webhook uses a separate signing secret. Preview screen data before
sending it to a configured backend. Use synthetic data for reports and tests.
See the [current controls and release gates](docs/SECURITY.md).
