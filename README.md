# AndroidMediaPlayer V1 c03 TLS-capable candidate

Independent ARM64, API 26+ package `io.github.linghanliu.player.v1httpc03tls`, versionCode 4. This debug package does not replace the formal player, live c02 preview, or the immutable c03 localhost-only package. The operator web account remains separate from hardware activation, which is not implemented or bypassed by this APK.

## Local management account

Open **Web account > Set or change the local account** on Android. Choose a username and type the same unused password twice in masked fields. No default account exists. The only persisted credentials are the private username and encoded PBKDF2 record (algorithm, work factor, salt, verifier). The password is neither written to disk nor included in an Intent or log. Successful password change stops the listener and drops existing sessions. The app opens with web networking disabled.

## Provisioned HTTPS mode

1. The administrator supplies a privately delivered, pre-issued PKCS#12 file with the server private key, certificate and any issuing intermediates. The intended management computer must already trust the issuer through its own approved procedure. This app does not mint/import a trusted CA, edit client trust, or provide any certificate/password.
2. In **Web account**, stop any existing disposable localhost test. Select **Import server PKCS#12 for HTTPS** and choose the file with Android's system document picker.
3. Enter the assigned device private IPv4, the one exact permitted peer IPv4, the exact HTTPS DNS name or IP from the certificate SAN, and the masked PKCS#12 passphrase. DNS must resolve on the authorized client to the chosen device address; it is not overridden by the app. For an IP origin, the SAN must be an IP SAN matching the bind IP. Wildcards and CN-only certificates are not accepted.
4. Select **Start HTTPS**. The app checks the file size and provider parsing, matching SAN, certificate date/usage and supplied chain, uses standard KeyStore/KeyManagerFactory/SSLContext, and opens one TLS 1.2/1.3 listener on port 8080. Open the exact `https://<chosen-host>:8080/` origin from the approved peer. Stop if the browser reports certificate trouble; do not bypass its trust check. The app does not downgrade an HTTPS setup attempt to HTTP and does not forward ports or open firewalls.
5. Sign in with the separately chosen operator username/password, not the PKCS#12 passphrase. The session cookie is HttpOnly, SameSite=Strict, and Secure in HTTPS. **Web account > Stop the web listener** ends it. The passphrase and PKCS#12 bytes are not persisted by the app, and its local document grant is not made persistent; re-import on the next application launch.

The optional **Start disposable localhost test** menu remains independent of TLS configuration and only binds/accepts 127.0.0.1. It must not be used for real credentials or field LAN exposure. There is no private/public LAN cleartext option.

## Build and evidence limits

Use JDK 17, SDK platform 36, build-tools 35.0.0 and the Gradle wrapper. `.\gradlew.bat --offline :app:assembleDebug` and v2 signature verification were completed on Windows. The APK carries no PKCS#12, PEM, certificate, or Java keystore. Hostname/wildcard/bind mismatch, over-limit input and malformed PKCS#12 were rejected in local Java checks, which also checked password array clearing. No actual certificate was generated or supplied; HTTPS handshake, SAF import on Android, browser trust and physical-device testing are outstanding. Do not present this build as deployed or production-validated.
