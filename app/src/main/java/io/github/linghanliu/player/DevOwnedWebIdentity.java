package io.github.linghanliu.player;

import android.content.Context;
import android.net.ConnectivityManager;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;

/**
 * Prototype only. Intended for a physically authorized, explicit developer flow using the Android
 * document picker and independently provisioned CA. The opt-in debug lab is the only current caller.
 */
final class DevOwnedWebIdentity {
    private static final String PROVIDER="AndroidKeyStore";
    private static final String ALIAS=BuildConfig.AMP_EXISTING_DEVELOPER_DEVICE
        ? "amp-developer-device-https-p256-tls-v2" : (BuildConfig.AMP_DIRECT_HTTPS_LAB
          ? "amp-developer-https-p256-tls-v2" : "amp-developer-https-p256-v1");
    private static final String PUBLIC_CHAIN_FILE=BuildConfig.AMP_EXISTING_DEVELOPER_DEVICE
        ? "developer-device-web-identity-v2.der" : (BuildConfig.AMP_DIRECT_HTTPS_LAB
          ? "developer-web-identity-v2.der" : "developer-web-identity-v1.der");
    // One controlled debug fixture may span the mismatched lab device and client clocks.
    private static final long DEBUG_FIXTURE_MAX_VALIDITY = 366L*24*60*60*1000;

    private DevOwnedWebIdentity() {}

    static synchronized byte[] begin(V1LanTlsSettings approved,ConnectivityManager network)
            throws GeneralSecurityException,IOException {
        String ip=currentApprovedIp(approved,network);
        KeyStore store=openStore();
        if(!store.containsAlias(ALIAS)) {
            KeyPairGenerator generator=KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,PROVIDER);
            // Android Conscrypt hashes the TLS transcript itself, then calls the app's
            // AndroidKeyStore signer via NONEwithECDSA. The lab-only key must accept
            // that already-generated digest; the negotiated TLS algorithms are unchanged.
            String[] digests=BuildConfig.AMP_DIRECT_HTTPS_LAB
                ? new String[]{KeyProperties.DIGEST_NONE,KeyProperties.DIGEST_SHA256,KeyProperties.DIGEST_SHA384,KeyProperties.DIGEST_SHA512}
                : new String[]{KeyProperties.DIGEST_SHA256,KeyProperties.DIGEST_SHA384,KeyProperties.DIGEST_SHA512};
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(digests)
                .setCertificateSubject(DevWebIdentityProof.SUBJECT)
                .build());
            generator.generateKeyPair();
            store=openStore();
        }
        Identity i=identity(store);
        if(BuildConfig.AMP_DIRECT_HTTPS_LAB) DevWebIdentityProof.requireUsableTlsDigest(i.key,i.publicKey);
        byte[] csr=DevWebIdentityProof.publicRequest(i.key,i.publicKey,ip);
        ensureUnchangedNetwork(approved,network,ip);
        return csr;
    }

    static synchronized void install(Context context,V1LanTlsSettings approved,ConnectivityManager network,
                                     X509Certificate separatelyTrustedCa,InputStream selectedPublicChain)
            throws GeneralSecurityException,IOException {
        String ip=currentApprovedIp(approved,network);
        Identity i=identity(openStore());
        X509Certificate[] chain=DevWebIdentityProof.verify(DevWebIdentityProof.readBounded(selectedPublicChain),
            separatelyTrustedCa,i.key,i.publicKey,ip,new Date(),validityLimit(context));
        byte[] bytes=DevWebIdentityProof.chainDer(chain);
        ensureUnchangedNetwork(approved,network,ip);
        AtomicFile file=chainFile(context);
        FileOutputStream staged=file.startWrite();
        try {
            staged.write(bytes);
            staged.getFD().sync();
            file.finishWrite(staged);
        } catch(IOException | RuntimeException error) {
            file.failWrite(staged);
            throw error;
        }
        try(InputStream verify=file.openRead()) {
            if(!MessageDigest.isEqual(bytes,DevWebIdentityProof.readBounded(verify)))
                throw new IOException("The public chain was not durably saved.");
        }
    }

    static synchronized V1TlsCredential.Endpoint reopen(Context context,V1LanTlsSettings approved,
                                                         ConnectivityManager network,X509Certificate separatelyTrustedCa)
            throws GeneralSecurityException,IOException {
        String ip=currentApprovedIp(approved,network);
        Identity i=identity(openStore());
        X509Certificate[] chain;
        try(InputStream input=chainFile(context).openRead()) {
            chain=DevWebIdentityProof.verify(DevWebIdentityProof.readBounded(input),
                separatelyTrustedCa,i.key,i.publicKey,ip,new Date(),validityLimit(context));
        }
        if(BuildConfig.AMP_DIRECT_HTTPS_LAB) DevWebIdentityProof.requireUsableTlsDigest(i.key,chain[0].getPublicKey());
        ensureUnchangedNetwork(approved,network,ip);
        return V1TlsCredential.server(ip,i.key,chain);
    }

    static synchronized boolean installed(Context context) {
        File path=chainFile(context).getBaseFile();
        return path.exists() || new File(path.getPath()+".bak").exists();
    }
    private static long validityLimit(Context context) {
        return DevOwnedWebTlsLab.enabled(context) ? DEBUG_FIXTURE_MAX_VALIDITY : 90L*24*60*60*1000;
    }

    private static String currentApprovedIp(V1LanTlsSettings approved,ConnectivityManager network) throws IOException {
        if(approved==null || !approved.useLanIp) throw new IOException("Approved IP-mode link policy is missing.");
        String ip=approved.discoverBind(network);
        if(ip==null)throw new IOException("Approved IP-mode network is not ready.");
        return DevWebIdentityProof.exactPrivateIp(ip);
    }
    private static void ensureUnchangedNetwork(V1LanTlsSettings approved,ConnectivityManager network,String ip) throws IOException {
        if(!ip.equals(currentApprovedIp(approved,network)))throw new IOException("Approved network changed.");
    }
    private static AtomicFile chainFile(Context ctx) {
        return new AtomicFile(new File(ctx.getNoBackupFilesDir(),PUBLIC_CHAIN_FILE));
    }
    private static KeyStore openStore() throws GeneralSecurityException,IOException {
        KeyStore store=KeyStore.getInstance(PROVIDER);
        store.load(null);
        return store;
    }
    private static Identity identity(KeyStore store) throws GeneralSecurityException {
        Key key=store.getKey(ALIAS,null);
        java.security.cert.Certificate publicCert=store.getCertificate(ALIAS);
        if(!(key instanceof PrivateKey) || key.getEncoded()!=null || !"EC".equals(key.getAlgorithm()) || publicCert==null)
            throw new GeneralSecurityException("A nonexportable enrolled key is required.");
        // AndroidKeyStore provisionally generates a certificate for this alias; use only its public key.
        // It is never eligible as the TLS server's leaf and is never written to the bundle.
        return new Identity((PrivateKey)key,publicCert.getPublicKey());
    }
    private static final class Identity {
        final PrivateKey key;
        final PublicKey publicKey;
        Identity(PrivateKey key,PublicKey publicKey) {this.key=key;this.publicKey=publicKey;}
    }
}
