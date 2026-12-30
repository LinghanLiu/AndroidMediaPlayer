# App-owned web certificate prototype

A separate, not-networked backend for explicit developer enrollment. The product's managed KeyChain path remains unchanged.

- Uses [AndroidKeyStore signing keys](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec) with a nonexportable P-256 key handle. Standard PKCS#10 exports only a public key and one IP SAN request. The provisional KeyStore certificate is never served.
- Requires a CA trusted separately from the supplied bundle, ordered bounded public DER certificates, correct IP SAN, expected device public key, local proof of possession, valid PKIX path, and server-authentication key usage. The default prototype limits the leaf to a 90-day lifetime. It does no online CRL/OCSP fetch; a supplier withdrawal/renewal plan is required for nonlab use.
- The only persistent file is the validated public chain, guarded by Android [AtomicFile](https://developer.android.com/reference/android/util/AtomicFile) outside app backups. Every reopen repeats all checks on the current approved LinkProperties IP and proves the stored private handle still signs; no private key/file or credential in logs/routes.
- This checkpoint has no listener/UI caller and cannot alter accounts, network policy, browser trust or device startup. Gradle offline APK compile and 29 real JVM checks passed (real TLS + normal login against a locally trusted fixture issuer; software key simulation only). AndroidKeyStore, AtomicFile, reboot and the actual X98K remain untested at this checkpoint.
