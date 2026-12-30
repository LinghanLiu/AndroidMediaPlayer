# v41 simple HTTP management

## Current update: v42 fixed account

The current APK is versionCode 42. At the owner's request, its only web login is `admin` / `admin`. Previous editable accounts are not read, the on-device account editor and host provisioning method are removed, and pre-v42 browser sessions are revoked once on upgrade. Subsequent sessions retain v41's persistent login behavior. The v40 account migration and editable-account description below document v41 only and no longer apply. The same fixed-account implementation is covered by `SimpleHttpProof.java`.

Based on local v40 commit e191a68581d51c2786a22c42c0bf5cb0c4a0f638.

Build with JDK 17 and the existing Android SDK:

```powershell
.\gradlew.bat --offline -PampDirectHttpsLab=true -PampBootWebLab=true -PampExistingDeveloperDevice=true :app:assembleDebug
```

The historical build flag names remain for source compatibility. The active service now uses plain HTTP on port 8083, automatically selecting the current network IPv4 address. It does not read TLS policy, certificates, issuer pins, scope markers, or client IP restrictions. The original application ID and debug signer are preserved; versionCode is 41. Upgrade with `adb install -r`; do not uninstall or clear application data.

The v40 sealed developer account is imported into the regular local account store if that store is not already provisioned. Account changes are available on the device. Password verification, HTTP request validation, same-origin browser protection and upload limits remain. There is no customer-facing token step. The browser receives an automatic HttpOnly session cookie valid for one year; server sessions have no idle or hourly deadline and survive service/device restarts. Explicit logout and account changes revoke sessions. Clearing browser data or using another browser requires login again. HTTP traffic is unencrypted.

The URL has its own top screen overlay, independent of playback status and the menu visibility. The boot receiver starts the foreground web service and requests the player screen. Android 13 blocked this screen launch in the first physical reboot test; this installation declares SYSTEM_ALERT_WINDOW and the deployment grants that standard special access (`adb shell appops set io.github.linghanliu.player.v1httpc08 SYSTEM_ALERT_WINDOW allow`) so Android can permit startup from the background. New boxes need that one-time Android deployment permission as well.

Validation: debug APK builds successfully with JDK 17. `SimpleHttpProof.java` checks anonymous and wrong-password rejection, ordinary HTTP login from an arbitrary client IP, session persistence across host reconstruction, simulated long-running sessions and durable explicit logout. On the physical box, v41 upgrade succeeded, the URL was visible in the top overlay, the direct LAN page returned HTTP 200 and anonymous API access returned unauthorized. After persisting special access with `adb shell appops write-settings`, the final physical reboot automatically opened PlayerActivity, displayed the HTTP URL and served HTTP 200 without manual app launch. Existing customer password was not read or reset during validation; actual customer credential login remains for the customer to exercise. APK SHA-256: `79bfeeda8b80e3ad1b5aa0afc572ce5246f753e0a0a390402e479f043a02fd70`.
