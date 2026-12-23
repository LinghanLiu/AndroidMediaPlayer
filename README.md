# AndroidMediaPlayer C22.1 direct LAN managed web-control candidate

This separate build uses the C21.1 application ID with version code 37. Do not deploy it as a
replacement for the box's current Windows development bridge: the customer build has no manual
PKCS#12 picker, IP/peer/host input, or Windows loopback HTTP listener. The player and management authorization remain unchanged. Deliberate browser activity renews the
60-minute idle timeout, with an eight-hour cap; passive status refresh does not keep it signed in. The local **Web control** dialog is independent of the playback
status overlay and displays the management URL whenever the endpoint is running. The optional
local administrator-account change closes old sessions and automatically reopens the authorized
HTTPS listener.

## One-time provisioning (equipment supplier only, not customer interaction)

Before handoff a managed device policy controller must:

1. Issue a unique device hostname whose DNS resolves to the box's assigned private LAN address
   (e.g. through the deployment's DNS/DHCP system), and provide a corresponding server identity
   whose certificate chain is already trusted by the customer browser. Nothing asks the user to
   install a trust anchor or click through errors.
2. Create or install the HTTPS server identity via Android KeyChain and grant the player package
   permission to use the private key. Android 12+ DevicePolicyManager.grantKeyPairToApp is one
   supported interface when a device owner is deployed. Grant source and RK3528 provider support
   must be verified before release. The player does not choose, install or export a key.
3. Set the application's managed restrictions web_https_hostname and web_https_key_alias, plus
   exactly one of web_https_control_peer (keep the previous exact management-PC IPv4) or
   web_https_control_subnet (a separately approved canonical CIDR for the trusted physical LAN,
   e.g. 192.168.20.0/24). Neither scope is inferred as an access grant from DHCP, and configuring
   both is rejected. Subnet mode never reaches farther than the selected link's actual prefix.
   Do not silently broaden a prior scope. No certificate, key bytes or import password goes in the restrictions.
4. For a never-provisioned box set web_initial_admin_username and web_initial_admin_verifier
   to the unique device credentials; hand those credentials to the customer in the normal
   product handoff. Use the same PasswordAccount.newRecord generator for the verifier; do not
   place plaintext credentials or a shared account into policy. The installer may remove the
   seed policy once enrollment is complete. Existing/rotated accounts are not overwritten, and
   a corrupted account is never silently reset.

The box uses current Android Ethernet/Wi-Fi link information to pick a private address on the
allowed management peer's subnet. It never listens on all interfaces, guesses between
ambiguous addresses, accepts a missing/invalid identity, or falls back to HTTP. If connection
properties change, it closes the stale listener and re-evaluates. On a configured box start the
app and use the URL shown in its local Web control menu; the browser receives only the normal
login page. There is no paired token, browser-side certificate prompt, or separate login per action.

A root CA/production hostname, deployment DNS, factory KeyChain grant and genuine device credential
seed have not been verified for the current X98K. Until those are available, an unmanaged box
correctly remains off; an APK build or isolated TLS test is not product acceptance. No device/OS
boot-launch change is included; listener autostarts when Android starts the player app.

## Direct IP mode

Set the managed policy web_https_address_mode to ip (no hostname field). The app automatically
uses the device's active approved private LAN IPv4 as the HTTPS host and advertises
https://DEVICE_LAN_IP:8083. The already granted certificate must have an exact IPv4 subject
alternative name for that local address. If DHCP moves the box to another address the old
certificate must not be used: the listener remains closed until factory provisioning rotates
the certificate or restores the approved DHCP reservation. DNS mode remains supported but
does not affect direct IP mode.

A private IP cannot rely on ordinary public CA issuance. A managed customer client must
already trust the issuer. Do not use browser warning overrides, import a root on customers'
behalf without approval, disable certificate verification, or switch to cleartext HTTP.
