# AndroidMediaPlayer V1 c03: web account candidate

This independent candidate uses application ID `io.github.linghanliu.player.v1httpc03` (versionCode 3, ARM64, API 26+). It retains IJK + FFmpeg 9.1 through MediaCodec/SurfaceView and does not contain a mesh or project GL render. It does not replace c02 or the formal player. The web management account is unrelated to hardware activation; no hardware licensing check or bypass is implemented in this candidate.

## Build

Use JDK 17, Android SDK platform 36, build tools 35.0.0 and the project's Gradle 8.11.1 wrapper. Set JAVA_HOME and ANDROID_HOME. From this checkout:

    .\gradlew.bat --offline :app:assembleDebug

Remove --offline only if the pinned dependencies are not cached. Output: app/build/outputs/apk/debug/app-debug.apk. Desktop build is not device acceptance.

## Local account and test (not an operational LAN deployment)

1. On the Android device, open **Web account > Set or change the local account**. Choose a username (1–64 allowed ASCII characters) and type the same disposable 12–128 UTF-16-unit password twice. Do not reuse live or personal credentials. There is no default account/password.
2. The password fields are masked and excluded from autofill and view state saving. Account saving runs established PBKDF2-HMAC-SHA256 off the UI thread. The app commits only the username and the encoded record containing algorithm, cost, random salt and verifier to its own private, non-backed-up preferences. It never stores plaintext passwords. Save/rotation stops any previous listener and invalidates its sessions. Re-entering a password is required to replace the account; c02 pair tokens and preferences are not migrated.
3. Account creation never starts a listener. If testing is authorized, choose **Web account > Start disposable localhost test**, review the warning, then confirm. It binds explicitly to `127.0.0.1:8080`, accepts only the loopback peer, and does not auto-restart. If no valid account/verifier was provisioned, no server starts.
4. In a separately authorized ADB lab, forward host port 8080 to device port 8080 without replacing an existing forward. Open the exact origin `http://127.0.0.1:8080/` (not localhost or a different port), log in with the disposable username/password, and open `/playlist` if desired. Sign-in secrets do not belong in chat, source control, CLI arguments or captured logs.
5. **Web account > Stop the web test** closes the listener. Remove the one test ADB forward when done. No public or private-LAN plain HTTP bind is available in this first Android candidate.

The browser API login is `POST /api/v1/session` (same-origin JSON: username and password) and uses an HttpOnly, SameSite=Strict session cookie. It does not accept the old c02 pairing token or bearer credentials. HTTPS sessions also require Secure cookies. These are browser operator sessions, not device licenses.

## Deployed LAN HTTPS gate (not included in this first candidate)

Real account/password operations require HTTPS and client validation of the server identity. The intended provisioning flow explicitly imports an operator-supplied PKCS#12 through Android's system document picker, reads its password from a masked field into a temporary char array, and uses standard KeyStore, KeyManagerFactory, SSLContext and a TLS server socket factory. The operator selects the private IP assigned to the device, the exact authorized peer IP, and the HTTPS host named by the supplied certificate's SAN. An IP origin needs a matching IP SAN; a DNS origin needs an exact matching DNS SAN and operator-controlled resolution to the device. Validity, key entry, certificate chain presence and server usage are checked before listening. Clients must trust the issuing chain and use the exact HTTPS origin. No wildcard bind, auto-generated certificate, trust bypass, or HTTP fallback. This first candidate has no deployment import yet and must not be represented as ready for production LAN.

## Playback caveats

Local document picker remains available for real sample files. Web uploads alone do not add playlist entries or prove playability; explicitly add them. Current c02-class renderer does not play still images. Native continuous optimization is limited to the exact verified historical sample; other files use the truthful standard fallback. Screen capture or SurfaceFlinger data are not physical HDMI or audible continuity proof. Cold boot, cross-device sync, real LAN TLS and hardware activation remain separate acceptance gates.
