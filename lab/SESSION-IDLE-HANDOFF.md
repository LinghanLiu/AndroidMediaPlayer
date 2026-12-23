# Web session candidate from C21.1

Only app/src/main/java/amp/http/Routes.java and app/src/main/assets/control.js are production changes. This scratch copy was never installed. Apply its scoped patch to C22 independently of the startup-listener change; do not overwrite an unrelated workspace.

- Open console: one login. Active verified use extends the existing idle window, 60 minutes on normal HTTPS and 20 minutes in the isolated plaintext lab. Successful management writes renew; real foreground keyboard/pointer/wheel use also renews at most once per minute per tab. Idle tabs and all background state/preview requests do not renew.
- An 8 hour absolute cap begins at login. The browser cookie lasts at most that long, while the server independently rejects idle, logged-out and tampered sessions. Renewals never reissue the cookie; a new login replaces only the presented browser's previous session; other clients retain their own sessions. Explicit logout still revokes the current session and clears the cookie. No change to password verification, token entropy, same-origin requirements, HttpOnly/SameSite/normal HTTPS Secure flags, listener binding or LAN scope.
- On a failed login the username stays visible, the password clears, and access/transport errors are no longer mislabelled as invalid credentials. Auth failure messages don't distinguish unknown users from wrong passwords.

Tests: RunSessionIdleLab.ps1 uses fresh synthetic fixtures on isolated real HTTPS and HTTP loopback listeners, with an injected server clock (no wall clock changes). SessionIdleBrowserLab.py uses actual Edge and shipped assets with synthetic API replies; tests trusted browser-generated pointer events, not just JS dispatch. Logs are in lab. Android source build and coverage test should be performed after integrating into the target build; no ADB in this scratch work.

