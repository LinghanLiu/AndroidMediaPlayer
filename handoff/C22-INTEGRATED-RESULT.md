# C22 integrated offline result

- APK: app/build/outputs/apk/debug/app-debug.apk
- Android app ID: io.github.linghanliu.player.v1httpc08, versionCode 35.
- SHA-256: 77111cd44fef148581b3e439e9c47734a1aaa1df475b381343d4bebed143834c
- Signer SHA-256: 32cd501cff32a27959999e08a2260c6fff0d1bd8b27c54cfb6fd0279df374f08 (matches C21.1).
- Gradle offline assembleDebug passed. Session lifecycle HTTP/HTTPS loopback 102 checks passed.
- Real isolated Edge + shipped assets / synthetic network replies passed. Managed scope + fixture JSSE actual HTTP flow 22 checks passed.
- Web control status and URL live only in the dedicated dialog. The playback status cannot overwrite them.
- Separate management worker handles network/KeyChain and credential operations; current policy and private link are rechecked before seeding an unconfigured account; transient startup is retried at 1, 2.5, 5 and 10 seconds with cancellation after network/policy change or host close.
- No on-box install. C21.1 stays installed; C22 deliberately has no fallback to the development loopback HTTP route.
- Android first boot, Android KeyChain grant, actual DNS and customer-browser trust are not verified. No Google AVD/system image is installed on the checked workstation; a single existing MuMu user VM is present and was not started or modified.
- Product boot requires a supported factory startup arrangement (e.g. DPC-managed dedicated HOME). Android C22 management starts automatically once the player activity starts; no launcher or boot settings were altered.
