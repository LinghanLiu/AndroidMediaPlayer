package io.github.linghanliu.player;

import java.io.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.*;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.pkcs.PKCS10CertificationRequestBuilder;

/** Offline enrollment policy for the optional app-owned identity; does not trust imported roots. */
final class DevWebIdentityProof {
    static final int MAX_BUNDLE=65536;
    static final X500Principal SUBJECT=new X500Principal("CN=AMP developer HTTPS identity");
    private static final String SIGNING="SHA256withECDSA";
    private static final int MAX_CHAIN=6;
    private static final long MAX_VALIDITY=90L * 24 * 60 * 60 * 1000;

    static String exactPrivateIp(String value) {
        String canonical=V1TlsCredential.canonicalEndpointHost(value);
        if(!canonical.equals(value) || !canonical.matches("[0-9.]+"))
            throw new IllegalArgumentException("A current approved private IPv4 address is required.");
        return canonical;
    }

    static byte[] publicRequest(PrivateKey key,PublicKey pub,String approvedIp) throws IOException,GeneralSecurityException {
        String ip=exactPrivateIp(approvedIp);
        requireMatchingKey(key,pub);
        PKCS10CertificationRequestBuilder builder=new PKCS10CertificationRequestBuilder(
            X500Name.getInstance(SUBJECT.getEncoded()),SubjectPublicKeyInfo.getInstance(pub.getEncoded()));
        ExtensionsGenerator extensions=new ExtensionsGenerator();
        extensions.addExtension(Extension.subjectAlternativeName,false,
            new GeneralNames(new GeneralName(GeneralName.iPAddress,ip)));
        builder.addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest,extensions.generate());
        try {
            return builder.build(new ContentSigner() {
                private final ByteArrayOutputStream data=new ByteArrayOutputStream(512);
                @Override public AlgorithmIdentifier getAlgorithmIdentifier() {
                    return new AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256);
                }
                @Override public OutputStream getOutputStream() { return data; }
                @Override public byte[] getSignature() {
                    try { return sign(key,data.toByteArray()); }
                    catch(GeneralSecurityException error) {throw new IllegalStateException("Cannot sign enrollment request.",error);}
                }
            }).getEncoded();
        } catch(IllegalStateException error) {
            if(error.getCause() instanceof GeneralSecurityException) throw (GeneralSecurityException)error.getCause();
            throw error;
        }
    }

    static X509Certificate[] verify(byte[] publicBundle,X509Certificate independentlyTrustedCa,PrivateKey key,
                                    PublicKey enrolledPublicKey,String approvedIp,Date now)
            throws GeneralSecurityException,IOException {
        return verify(publicBundle,independentlyTrustedCa,key,enrolledPublicKey,approvedIp,now,MAX_VALIDITY);
    }

    static X509Certificate[] verify(byte[] publicBundle,X509Certificate independentlyTrustedCa,PrivateKey key,
                                    PublicKey enrolledPublicKey,String approvedIp,Date now,long maxValidity)
            throws GeneralSecurityException,IOException {
        String ip=exactPrivateIp(approvedIp);
        if(independentlyTrustedCa==null || now==null || publicBundle==null ||
                publicBundle.length<1 || publicBundle.length>MAX_BUNDLE)
            throw new GeneralSecurityException("Missing approved issuer or bounded public certificate bundle.");
        independentlyTrustedCa.checkValidity(now);
        boolean[] issuerUsage=independentlyTrustedCa.getKeyUsage();
        if(independentlyTrustedCa.getBasicConstraints()<0 || issuerUsage==null ||
                issuerUsage.length<6 || !issuerUsage[5])
            throw new GeneralSecurityException("The independently trusted certificate is not a certificate issuer.");
        CertificateFactory factory=CertificateFactory.getInstance("X.509");
        ByteArrayInputStream input=new ByteArrayInputStream(publicBundle);
        Collection<? extends java.security.cert.Certificate> imported=factory.generateCertificates(input);
        if(input.available()!=0 || imported.isEmpty() || imported.size()>MAX_CHAIN)
            throw new GeneralSecurityException("Invalid public certificate bundle.");
        List<X509Certificate> chain=new ArrayList<>();
        for(java.security.cert.Certificate raw:imported) {
            if(!(raw instanceof X509Certificate))throw new GeneralSecurityException("Invalid certificate type.");
            chain.add((X509Certificate)raw);
        }
        // Commissioning accepts only an ordered concatenation of public DER certificates.
        // Providers may skip other PEM/PKCS7 material; require an exact roundtrip rather than relabel it.
        if(!MessageDigest.isEqual(publicBundle,chainDer(chain.toArray(new X509Certificate[0]))))
            throw new GeneralSecurityException("Only ordered DER public certificates are accepted.");
        if(chain.get(chain.size()-1).equals(independentlyTrustedCa))chain.remove(chain.size()-1);
        if(chain.isEmpty() || new HashSet<>(chain).size()!=chain.size())
            throw new GeneralSecurityException("A distinct issued server chain is required.");
        X509Certificate leaf=chain.get(0);
        Collection<List<?>> alt=leaf.getSubjectAlternativeNames();
        List<String> ekus=leaf.getExtendedKeyUsage();
        boolean[] leafUsage=leaf.getKeyUsage();
        leaf.checkValidity(now);
        if(leaf.getBasicConstraints()>=0 || alt==null || alt.size()!=1 ||
                !V1TlsCredential.hasExactSan(leaf,ip) || ekus==null || !ekus.contains(KeyPurposeId.id_kp_serverAuth.getId()) ||
                leafUsage==null || leafUsage.length<1 || !leafUsage[0] ||
                leaf.getNotAfter().getTime()-leaf.getNotBefore().getTime()>maxValidity)
            throw new GeneralSecurityException("The certificate is not a short-lived signing identity for the exact approved IP.");
        if(enrolledPublicKey==null || enrolledPublicKey.getEncoded()==null ||
                !MessageDigest.isEqual(enrolledPublicKey.getEncoded(),leaf.getPublicKey().getEncoded()))
            throw new GeneralSecurityException("The certificate does not belong to the enrolled device key.");
        PKIXParameters parameters=new PKIXParameters(Collections.singleton(new TrustAnchor(independentlyTrustedCa,null)));
        parameters.setDate(now);
        // This prototype makes no online configuration or revocation fetch. Trust is a separate local input;
        // use a short-lived leaf and provide a supplier revocation/withdrawal process before release.
        parameters.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(factory.generateCertPath(chain),parameters);
        requireMatchingKey(key,leaf.getPublicKey());
        return chain.toArray(new X509Certificate[0]);
    }

    static byte[] chainDer(X509Certificate[] sortedChain) throws IOException,CertificateEncodingException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        for(X509Certificate cert:sortedChain) {
            byte[] der=cert.getEncoded();
            if(der.length>MAX_BUNDLE-out.size())throw new IOException("Public chain is too large.");
            out.write(der);
        }
        return out.toByteArray();
    }

    static byte[] readBounded(InputStream input) throws IOException {
        try(ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] block=new byte[4096];
            for(int n;(n=input.read(block))>=0;) {
                if(n==0 || n>MAX_BUNDLE-out.size()) throw new IOException("Invalid or oversized public chain.");
                out.write(block,0,n);
            }
            return out.toByteArray();
        }
    }

    /** Internal startup self-check, never a signing API: verify the Conscrypt provider contract. */
    static void requireUsableTlsDigest(PrivateKey key,PublicKey pub) throws GeneralSecurityException {
        byte[] challenge=new byte[32];
        new SecureRandom().nextBytes(challenge);
        Signature ecDigestSigner=Signature.getInstance("NONEwithECDSA");
        ecDigestSigner.initSign(key);
        ecDigestSigner.update(MessageDigest.getInstance("SHA-256").digest(challenge));
        Signature verifier=Signature.getInstance(SIGNING);
        verifier.initVerify(pub);
        verifier.update(challenge);
        if(!verifier.verify(ecDigestSigner.sign()))
            throw new GeneralSecurityException("The enrolled key cannot perform the standard TLS digest signing operation.");
    }

    private static void requireMatchingKey(PrivateKey key,PublicKey pub) throws GeneralSecurityException {
        if(key==null || pub==null || !"EC".equals(key.getAlgorithm()) || !"EC".equals(pub.getAlgorithm()))
            throw new GeneralSecurityException("The enrolled device EC key is unavailable.");
        byte[] challenge=new byte[32];
        new SecureRandom().nextBytes(challenge);
        Signature verifier=Signature.getInstance(SIGNING);
        verifier.initVerify(pub);verifier.update(challenge);
        if(!verifier.verify(sign(key,challenge)))
            throw new GeneralSecurityException("The enrolled signing key could not be verified.");
    }
    private static byte[] sign(PrivateKey key,byte[] input)throws GeneralSecurityException {
        Signature signer=Signature.getInstance(SIGNING);
        signer.initSign(key);signer.update(input);return signer.sign();
    }
}
