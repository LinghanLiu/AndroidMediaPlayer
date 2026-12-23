package io.github.linghanliu.player;

import amp.videosync.PrivatePeerFiles;
import amp.videosync.LabClientChain;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.pkcs.PKCS10CertificationRequestBuilder;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.*;
import java.net.Socket;
import java.nio.file.*;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;

/** Lab only. Device-generated signing identity; enrollment publishes the public certificate only. */
final class AndroidPeerIdentity {
    private static final String ALIAS="amp-sync-group-lab-follower-v1";
    private static final String MARKER="enroll-lab-identity";
    private static final String PROVIDER="AndroidKeyStore";
    private static final X500Principal SUBJECT=new X500Principal("CN=AMP synthetic Android follower");
    private AndroidPeerIdentity(){}
    static void enrollWhenRequested(File dir)throws Exception {
        if(!new File(dir,MARKER).exists())return;
        byte[] marker=PrivatePeerFiles.read(dir,MARKER,64);
        if(!Arrays.equals(marker,"AMP_SYNC_LAB_ENROLL".getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            throw new IOException("Invalid enrollment marker");
        KeyStore store=open();
        if(!store.containsAlias(ALIAS)){
            KeyPairGenerator generator=KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,PROVIDER);
            Date first=Date.from(Instant.parse("2026-04-20T16:00:00Z"));
            Date last=Date.from(Instant.parse("2026-12-23T16:00:00Z"));
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256,KeyProperties.DIGEST_SHA384,KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(SUBJECT)
                .setCertificateNotBefore(first).setCertificateNotAfter(last).build());
            generator.generateKeyPair();
            store=open();
        }
        Identity identity=identity(store);
        validateSigner(identity);
        publish(dir,"local-public.cer",identity.chain[0].getEncoded(),false);
        if(new File(dir,"local-request.der").exists()) {
            byte[] existing=PrivatePeerFiles.read(dir,"local-request.der",8192);
            org.bouncycastle.pkcs.PKCS10CertificationRequest request=new org.bouncycastle.pkcs.PKCS10CertificationRequest(existing);
            if(!MessageDigest.isEqual(identity.chain[0].getPublicKey().getEncoded(),request.getSubjectPublicKeyInfo().getEncoded())
                    ||!X500Name.getInstance(SUBJECT.getEncoded()).equals(request.getSubject())
                    ||!request.isSignatureValid(new org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder().build(identity.chain[0].getPublicKey())))
                throw new GeneralSecurityException("Invalid previous request");
        }else{
            PublicKey pub=identity.chain[0].getPublicKey();
            PKCS10CertificationRequestBuilder builder=new PKCS10CertificationRequestBuilder(
                X500Name.getInstance(SUBJECT.getEncoded()),SubjectPublicKeyInfo.getInstance(pub.getEncoded()));
            ContentSigner signer=new ContentSigner(){
                private final ByteArrayOutputStream message=new ByteArrayOutputStream();
                @Override public OutputStream getOutputStream(){return message;}
                @Override public AlgorithmIdentifier getAlgorithmIdentifier(){return new AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256);}
                @Override public byte[] getSignature(){
                    try{return sign(identity.key,message.toByteArray());}
                    catch(GeneralSecurityException failure){throw new IllegalStateException("Lab request signing failed",failure);}
                }
            };
            publish(dir,"local-request.der",builder.build(signer).getEncoded(),true);
        }
        android.util.Log.i("AmpGroup","Lab local signing verified");
    }
    private static void publish(File dir,String name,byte[] bytes,boolean newOnly)throws IOException{
        File target=new File(dir,name);
        if(Files.isSymbolicLink(target.toPath())||!target.getCanonicalFile().equals(target))
            throw new IOException("Invalid enrollment public output");
        if(target.isFile()){
            if(newOnly||!MessageDigest.isEqual(bytes,PrivatePeerFiles.read(dir,name,65536)))
                throw new IOException("Unexpected previous enrollment output; do not replace");
        }else{
            try(FileOutputStream out=new FileOutputStream(Files.createFile(target.toPath()).toFile())){
                out.write(bytes);out.getFD().sync();
            }
        }
    }
    private static byte[] sign(PrivateKey key,byte[] challenge)throws GeneralSecurityException{
        Signature sig=Signature.getInstance("SHA256withECDSA");sig.initSign(key);sig.update(challenge);return sig.sign();
    }
    private static void validateSigner(Identity identity)throws GeneralSecurityException{
        byte[] challenge=new byte[32];new SecureRandom().nextBytes(challenge);
        Signature sig=Signature.getInstance("SHA256withECDSA");
        sig.initVerify(identity.chain[0].getPublicKey());sig.update(challenge);
        if(!sig.verify(sign(identity.key,challenge)))throw new GeneralSecurityException("Device signing did not verify");
    }
    static KeyManager[] keyManagers(File dir,byte[] issuerPin)throws Exception{
        Identity local=identity(open());validateSigner(local);
        if(issuerPin!=null) local=new Identity(local.key,LabClientChain.verify(
                PrivatePeerFiles.read(dir,"identity-chain.pem",65536),issuerPin,local.chain[0].getPublicKey(),SUBJECT));
        return new KeyManager[]{new ExactKeyManager(local,result->android.util.Log.i("AmpGroup","Lab TLS key selection "+result))};
    }
    private static KeyStore open()throws Exception{
        KeyStore ks=KeyStore.getInstance(PROVIDER);ks.load(null);return ks;
    }
    private static final class Identity{
        final PrivateKey key;final X509Certificate[] chain;
        Identity(PrivateKey key,X509Certificate[] chain){this.key=key;this.chain=chain;}
    }
    private static Identity identity(KeyStore store)throws Exception{
        Key key=store.getKey(ALIAS,null);
        Certificate[] certs=store.getCertificateChain(ALIAS);
        if(!(key instanceof PrivateKey)||key.getEncoded()!=null||!"EC".equals(key.getAlgorithm())||certs==null||certs.length==0)
            throw new GeneralSecurityException("Non-exportable EC follower identity unavailable");
        X509Certificate[] chain=new X509Certificate[certs.length];
        for(int i=0;i<certs.length;i++)chain[i]=(X509Certificate)certs[i];
        chain[0].checkValidity();
        return new Identity((PrivateKey)key,chain);
    }
    private static final class ExactKeyManager extends X509ExtendedKeyManager{
        private final Identity identity;
        private final java.util.function.Consumer<String> diagnostics;
        ExactKeyManager(Identity identity){this(identity,ignored->{});}
        ExactKeyManager(Identity identity,java.util.function.Consumer<String> diagnostics){this.identity=identity;this.diagnostics=diagnostics;}
        private static boolean ec(String type){
            // JSSE can request EC or the provider-specific EC_* composite; the private key is strictly EC.
            return type!=null&&(type.equals("EC")||type.startsWith("EC_"));
        }
        private String[] available(String type, Principal[] issuers){
            if(!ec(type))return null;
            if(issuers!=null&&issuers.length>0){
                boolean matched=false;
                for(Principal i:issuers)for(X509Certificate c:identity.chain)
                    if(i.equals(c.getIssuerX500Principal()))matched=true;
                if(!matched)return null;
            }
            return new String[]{ALIAS};
        }
        @Override public String[] getClientAliases(String type,Principal[] issuers){return available(type,issuers);}
        @Override public String chooseClientAlias(String[] types,Principal[] issuers,Socket s){
            boolean ecRequested=false;
            if(types!=null)for(String t:types){
                ecRequested|=ec(t);
                if(available(t,issuers)!=null){
                    diagnostics.accept(issuers==null||issuers.length==0?"SELECTED_NO_ISSUER_LIST":"SELECTED_MATCHED_ISSUER");
                    return ALIAS;
                }
            }
            diagnostics.accept(ecRequested?"REJECTED_ISSUER":"REJECTED_KEY_TYPE");
            return null;
        }
        @Override public String chooseEngineClientAlias(String[] types,Principal[] issuers,SSLEngine e){
            return chooseClientAlias(types,issuers,null);
        }
        @Override public String[] getServerAliases(String type,Principal[] issuers){return null;}
        @Override public String chooseServerAlias(String type,Principal[] issuers,Socket socket){return null;}
        @Override public String chooseEngineServerAlias(String type,Principal[] issuers,SSLEngine e){return null;}
        @Override public X509Certificate[] getCertificateChain(String alias){return ALIAS.equals(alias)?identity.chain.clone():null;}
        @Override public PrivateKey getPrivateKey(String alias){return ALIAS.equals(alias)?identity.key:null;}
    }
}