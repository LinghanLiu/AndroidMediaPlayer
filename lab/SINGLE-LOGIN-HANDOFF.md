# Sync handoff: one customer login, no manual network setup

Customer flow: power up the matched boxes, open the device-control page, and sign in once. The sync controls live on that page, use the same browser session, and are hidden when signed out. There is no second login or Token prompt. Customers never import certificates or enter box/peer IPs, ports, hostnames, issuer addresses, or other network parameters. A replacement box is added as a named device from the same signed-in page, without filling in network fields.

## Just enough trust, all handled internally

1. **Before shipping:** enroll each box into its assigned product/site group using a trusted factory provisioning channel. The Android Keystore generates and retains each box's own private key. The trusted issuer signs the authenticated enrollment request. Store the signed group membership and peer trust in app-private storage. The repo's standard CSR creation, restricted lab issuer and strict leaf verification are development references, not a real factory channel or a production directory.
2. **At power-up:** advertise/discover endpoint candidates on the approved local network with Android's standard service discovery mechanism, or use a preconfigured authenticated local coordinator for sites that intentionally block discovery. Wired/Wi-Fi address changes are inputs to discovery, not to identity. Discovery is only an address hint, never an instruction, trust grant, or membership check. The discovered connection must still pass the existing device-link mutual TLS verification and exact configured peer identity check; only already authorized group members can reach sync ready. Keep certificates, service identifiers and endpoint addresses out of the customer flow.
3. **Replacement:** authorize adding a specific named device from the same authenticated management page. Establish the new box's identity from manufacturer-provisioned device identity and existing group authority, or through staging if no verified authority exists. Never enroll a device because it appeared on the LAN, has the same display name, or answers at the old IP. Install the new authorized peer config only after verification and revoke the removed device together with the change. A failed attempt preserves the old authorized set.
4. **Failures:** if discovery or linking fails, sync remains unavailable; ordinary local playback stays usable. Show a short state and retry on connectivity change. Do not fall back to anonymous access or ask the customer to type IPs or install certificates. A site that blocks local discovery and has no preconfigured coordinator remains a deployment dependency, not an excuse to widen scope.
5. Keep browser sessions on the management server. Do not copy private keys, ship shared credentials in the APK, add a system trust root, trust arbitrary LAN peers, or relax certificate validation.

## Exact missing product dependencies

- A **trusted device enrollment and group assignment source** (factory process or authenticated commissioning service), able to register a device's public key from the actual device and deliver signed membership/peer trust. This repo has no production authority or corresponding Android onboarding endpoint; the old harness provisions public data via private ADB staging.
- A production endpoint resolver with an approved LAN interface scope; this audited branch is hardcoded to loopback and uses app-private static settings. Implement the resolver behind a transport interface without changing mTLS, narrowing it to approved interfaces; a discovered IP must not replace the expected identity. A coordinator fallback, if needed, also needs to be provisioned before delivery.
- Working production mutual TLS on the target Android build, proven with two authorized boxes. Existing host interoperability and single-box signing proof do not clear the actual X98K handshake failure. Diagnose that failure separately; nonzero-position seek is a separate playback defect and same-frame output is a separate acceptance gate.

## What to test before release

Pair two factory-enrolled boxes without entering network fields, restart them, renew/reassign one network address, and confirm reconnection. Present a look-alike device or stale removed device in discovery: confirm unauthorized devices never reach READY or receive control. Replace one box from the normal session and verify the old one stays rejected. Test discovery blocked with/without a preconfigured local coordinator and confirm ordinary playback is unaffected. Verify actual cold start, nonzero seek and measured two-display frame alignment on authorized hardware. Do not claim any of those completed based on browser or development fixtures.

## Current verification only

The candidate browser UI now shares the ordinary session, hides on sign-out and sends no anonymous sync polling. The isolated real Edge browser flow passed against a fixture, and 37 real HTTP + host mTLS regression checks passed against simulated renderers. No candidate was installed on a real box in this iteration; sync is not in C21.1.

