# V1 C07 login Web fix

This independently built package updates the existing C06 application ID with versionCode 8. Its signing certificate must match the installed C06 candidate before deployment. It is a Web-only change; the Android backend, media stack, credentials, PBKDF2 work factor, ordinary session rules, and port 8082 are unchanged. Do not uninstall C06 or clear app data in order to update.

The C06 browser canceled login after 10 seconds while verified device requests typically required about 15 seconds. No device changes are required to build or audit this candidate.

If separately authorized for device acceptance:
1. Verify package and signing continuity, the deployed SHA of C06, the separate C04 8080 service and Android foreground. Use ordinary in-place update of the C06 package; restart only it. Update may close its Activity-owned localhost service; user must explicitly start Windows localhost control again. Preserve the originally approved Windows localhost-only 8082 forward, and never touch C04 8080 or open a LAN binding.
2. Before somebody logs in, verify both binds, frozen `control.js` SHA via GET, and anonymous state 401. Close only the affected C06 preview window if needed and open a fresh Edge InPrivate window at `http://127.0.0.1:8082/`; do not clear the user's normal-profile cookies. Avoid using the same private profile for a second app sharing the cookie origin.
3. Let the user execute one Windows browser login while no diagnostics issue POST; confirm the delayed response appears as a successful signed-in page. Do not determine browser success only from HTTP command-line or desktop fixtures. Keep C07 installed and foreground if requested; verify C04, C02, official payload, and official grid unchanged.
