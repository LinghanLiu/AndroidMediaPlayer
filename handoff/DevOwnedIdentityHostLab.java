package io.github.linghanliu.player;

import amp.http.*;
import com.google.gson.JsonObject;
import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.*;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.x509.*;
import org.bouncycastle.cert.jcajce.*;
import org.bouncycastle.operator.jcajce.*;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;

public final class DevOwnedIdentityHostLab {
    private static final String IP="192.168.46.31", OTHER_IP="192.168.46.32", ORIGIN="https://"+IP+":8083";
    private static final long DAY=86400000;
    private static final Date NOW=new Date();
    private static int tests,serials;
    interface Probe { void run() throws Exception; }
    private static void check(boolean val,String label) {
        if(!val)throw new AssertionError(label);
        System.out.println("PASS "+label);++tests;
    }
    private static void rejects(Probe probe,String title)throws Exception{
        boolean denied=false;
        try{probe.run();}
        catch(GeneralSecurityException | IOException | IllegalArgumentException expected){denied=true;}
        check(denied,title);
    }

    public static void main(String[] args)throws Exception{
        InetAddress loop=InetAddress.getByAddress(new byte[]{127,0,0,1});
        KeyPair enrolled=newKey(), unmatched=newKey(), authorityKey=newKey(), otherCaKey=newKey();
        DevWebIdentityProof.requireUsableTlsDigest(enrolled.getPrivate(),enrolled.getPublic());
        check(true,"provider-style digest signs exactly once and verifies against the original message");
        rejects(()->DevWebIdentityProof.requireUsableTlsDigest(unmatched.getPrivate(),enrolled.getPublic()),"provider-style digest test denies mismatched key");
        byte[] csr=DevWebIdentityProof.publicRequest(enrolled.getPrivate(),enrolled.getPublic(),IP);
        PKCS10CertificationRequest request=new PKCS10CertificationRequest(csr);
        check(request.isSignatureValid(new JcaContentVerifierProviderBuilder().build(enrolled.getPublic())),"standard PKCS#10 signature and public key prove possession");
        check(Arrays.equals(request.getSubjectPublicKeyInfo().getEncoded(),enrolled.getPublic().getEncoded()),"CSR contains the intended public key");
        GeneralName[] names=GeneralNames.fromExtensions(request.getRequestedExtensions(),Extension.subjectAlternativeName).getNames();
        check(names.length==1 && names[0].getTagNo()==GeneralName.iPAddress,"CSR requests exactly one typed IP SAN");
        check(Arrays.equals(org.bouncycastle.asn1.ASN1OctetString.getInstance(names[0].getName()).getOctets(),
             InetAddress.getByAddress(new byte[]{(byte)192,(byte)168,46,31}).getAddress()),"CSR SAN equals the approved IP");
        rejects(()->DevWebIdentityProof.publicRequest(unmatched.getPrivate(),enrolled.getPublic(),IP),"wrong local private key cannot generate CSR");
        rejects(()->DevWebIdentityProof.publicRequest(enrolled.getPrivate(),enrolled.getPublic(),"127.0.0.1"),"loopback cannot be enrolled in private-LAN prototype");
        rejects(()->DevWebIdentityProof.publicRequest(enrolled.getPrivate(),enrolled.getPublic(),"192.168.046.31"),"noncanonical text cannot be enrolled");

        X500Principal issuer=new X500Principal("CN=temporary approved prototype CA"),other=new X500Principal("CN=temporary unrelated prototype CA");
        X509Certificate ca=make(authorityKey.getPublic(),authorityKey.getPrivate(),issuer,issuer,true,true,new GeneralName[0],-1,10);
        X509Certificate otherCa=make(otherCaKey.getPublic(),otherCaKey.getPrivate(),other,other,true,true,new GeneralName[0],-1,10);
        X509Certificate leaf=make(enrolled.getPublic(),authorityKey.getPrivate(),issuer,DevWebIdentityProof.SUBJECT,false,true,
            new GeneralName[]{new GeneralName(GeneralName.iPAddress,IP)},-1,7);
        byte[] chainBytes=encode(leaf,ca);
        X509Certificate[] validated=verify(chainBytes,ca,enrolled,IP);
        check(validated.length==1 && validated[0].equals(leaf),"independently trusted CA validates, optional root stripped before TLS");
        check(verify(DevWebIdentityProof.chainDer(validated),ca,enrolled,IP)[0].equals(leaf),"public durable format reopens with all checks repeated");
        rejects(()->verify(chainBytes,otherCa,enrolled,IP),"certificate file cannot nominate its own authority");
        rejects(()->verify(chainBytes,null,enrolled,IP),"no approved issuer means no identity");
        rejects(()->verify(chainBytes,ca,enrolled,OTHER_IP),"changed private IP is not covered");
        rejects(()->verify(chainBytes,ca,unmatched,IP),"device-local key mismatch");
        rejects(()->DevWebIdentityProof.verify(chainBytes,ca,unmatched.getPrivate(),enrolled.getPublic(),IP,NOW),"passing the right public key with wrong signer is denied");
        rejects(()->verify(Arrays.copyOf(chainBytes,123),ca,enrolled,IP),"truncated durable file denied");
        rejects(()->verify(Arrays.copyOf(chainBytes,chainBytes.length+4),ca,enrolled,IP),"extra noncertificate bytes denied");
        rejects(()->verify(new byte[DevWebIdentityProof.MAX_BUNDLE+1],ca,enrolled,IP),"bounded chain import");
        rejects(()->verify(encode(leaf,leaf,ca),ca,enrolled,IP),"duplicate chain material denied");
        X509Certificate numericDns=make(enrolled.getPublic(),authorityKey.getPrivate(),issuer,new X500Principal("CN="+IP),
            false,true,new GeneralName[]{new GeneralName(GeneralName.dNSName,IP)},-1,7);
        rejects(()->verify(encode(numericDns),ca,enrolled,IP),"numeric dNSName and CN are not IP SAN");
        X509Certificate extra=make(enrolled.getPublic(),authorityKey.getPrivate(),issuer,DevWebIdentityProof.SUBJECT,false,true,
            new GeneralName[]{new GeneralName(GeneralName.iPAddress,IP),new GeneralName(GeneralName.iPAddress,OTHER_IP)},-1,7);
        rejects(()->verify(encode(extra),ca,enrolled,IP),"unexpected additional SAN denied");
        X509Certificate expired=make(enrolled.getPublic(),authorityKey.getPrivate(),issuer,DevWebIdentityProof.SUBJECT,false,true,
            new GeneralName[]{new GeneralName(GeneralName.iPAddress,IP)},-7,-1);
        rejects(()->verify(encode(expired),ca,enrolled,IP),"expired leaf denied");
        X509Certificate prohibited=make(enrolled.getPublic(),authorityKey.getPrivate(),issuer,DevWebIdentityProof.SUBJECT,false,false,
            new GeneralName[]{new GeneralName(GeneralName.iPAddress,IP)},-1,7);
        rejects(()->verify(encode(prohibited),ca,enrolled,IP),"non-server purpose denied");
        X509Certificate longLeaf=make(enrolled.getPublic(),authorityKey.getPrivate(),issuer,DevWebIdentityProof.SUBJECT,false,true,
            new GeneralName[]{new GeneralName(GeneralName.iPAddress,IP)},-1,120);
        rejects(()->verify(encode(longLeaf),ca,enrolled,IP),"overlong developer leaf denied");

        SSLContext trust=client(ca), badTrust=client(otherCa);
        var endpoint=V1TlsCredential.server(IP,enrolled.getPrivate(),validated);
        String password="Isolated-test-"+UUID.randomUUID();
        var account=PasswordAccount.fromEncoded("lab",PasswordAccount.newRecord(password.toCharArray()));
        Routes.Config cfg=new Routes.Config(Collections.singleton(ORIGIN),loop.getHostAddress()::equals,account,1_000_000,1,3_600_000);
        try(LanHttpServer host=new LanHttpServer(new Routes(new Ports(),cfg),loop,0,4,2500,8000,endpoint.factory)){
            int port=host.localPort();
            check(http(trust,loop,port,IP,ORIGIN,"GET","state",null,null).startsWith("HTTP/1.1 401"),"real TLS server still refuses anonymous state");
            String loginBody="{\"username\":\"lab\",\"password\":\""+password+"\"}";
            String login=http(trust,loop,port,IP,ORIGIN,"POST","session",loginBody,null);
            check(login.startsWith("HTTP/1.1 200"),"real TLS login after validated key and CA");
            String cookie=Arrays.stream(login.split("\r\n")).filter(x->x.startsWith("Set-Cookie: ")).findFirst().orElseThrow().substring(12).split(";")[0];
            check(http(trust,loop,port,IP,ORIGIN,"POST","playback","{\"action\":\"pause\"}",cookie).startsWith("HTTP/1.1 202"),"existing single browser session controls player");
            check(http(trust,loop,port,IP,"https://wrong.example","POST","session",loginBody,null).startsWith("HTTP/1.1 403"),"same-origin gate unchanged");
            rejects(()->http(badTrust,loop,port,IP,ORIGIN,"GET","state",null,null),"client rejects unknown CA automatically");
            rejects(()->http(trust,loop,port,OTHER_IP,ORIGIN,"GET","state",null,null),"client rejects wrong literal IP automatically");
        }
        System.out.println("DEV_OWNED_TLS_HOST_LAB passed="+tests+"; standard JVM key simulation; no Android KeyStore/AtomicFile, on-LAN, browser or boot acceptance.");
    }

    private static X509Certificate[] verify(byte[] bundle,X509Certificate anchor,KeyPair key,String expected)throws Exception{
        return DevWebIdentityProof.verify(bundle,anchor,key.getPrivate(),key.getPublic(),expected,NOW);
    }
    private static byte[] encode(X509Certificate... certs)throws Exception{
        return DevWebIdentityProof.chainDer(certs);
    }
    private static KeyPair newKey()throws Exception{
        KeyPairGenerator gen=KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));return gen.generateKeyPair();
    }
    private static X509Certificate make(PublicKey pub,PrivateKey sign,X500Principal issuer,X500Principal subject,boolean ca,
                                        boolean server,GeneralName[] sans,long from,long to)throws Exception{
        var builder=new JcaX509v3CertificateBuilder(issuer,BigInteger.valueOf(++serials),new Date(NOW.getTime()+DAY*from),
            new Date(NOW.getTime()+DAY*to),subject,pub);
        builder.addExtension(Extension.basicConstraints,true,new BasicConstraints(ca));
        builder.addExtension(Extension.keyUsage,true,new KeyUsage(ca?KeyUsage.keyCertSign|KeyUsage.cRLSign:KeyUsage.digitalSignature));
        if(!ca){
            builder.addExtension(Extension.extendedKeyUsage,false,new ExtendedKeyUsage(server?KeyPurposeId.id_kp_serverAuth:KeyPurposeId.id_kp_clientAuth));
            builder.addExtension(Extension.subjectAlternativeName,false,new GeneralNames(sans));
        }
        return new JcaX509CertificateConverter().getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(sign)));
    }
    private static SSLContext client(X509Certificate ca)throws Exception{
        KeyStore roots=KeyStore.getInstance(KeyStore.getDefaultType());roots.load(null);roots.setCertificateEntry("fixture-ca",ca);
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(roots);
        SSLContext context=SSLContext.getInstance("TLS");context.init(null,tm.getTrustManagers(),null);return context;
    }
    private static String http(SSLContext client,InetAddress loop,int port,String ip,String origin,String method,String path,
                               String json,String cookie)throws Exception{
        try(Socket raw=new Socket()){
            raw.connect(new InetSocketAddress(loop,port),2000);
            try(SSLSocket tls=(SSLSocket)client.getSocketFactory().createSocket(raw,ip,port,true)){
                SSLParameters params=tls.getSSLParameters();params.setEndpointIdentificationAlgorithm("HTTPS");tls.setSSLParameters(params);
                tls.setSoTimeout(4500);tls.startHandshake();
                String req=method+" /api/v1/"+path+" HTTP/1.1\r\nHost: "+IP+":8083\r\nOrigin: "+origin+"\r\nConnection: close\r\n";
                if(cookie!=null)req+="Cookie: "+cookie+"\r\n";
                if(json!=null)req+="Content-Type: application/json\r\nContent-Length: "+json.length()+"\r\n";
                tls.getOutputStream().write((req+"\r\n"+(json==null?"":json)).getBytes(StandardCharsets.US_ASCII));
                tls.getOutputStream().flush();
                return new String(tls.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
            }
        }
    }
    private static final class Ports implements Routes.Ports {
        public Routes.State state(){return new Routes.State("idle",null,0,0,50,"single",1,0,false);}
        public List<Routes.Media> media(){return Collections.emptyList();}
        public Routes.Media upload(String n,long l,InputStream in){throw new UnsupportedOperationException();}
        public Routes.Playlist playlist(){return new Routes.Playlist(0,Collections.emptyList());}
        public Routes.Playlist replacePlaylist(long rev,List<Routes.Entry> media){throw new UnsupportedOperationException();}
        public Routes.PlayerSettings playerSettings(){return new Routes.PlayerSettings(0,"single",Collections.emptyMap());}
        public Routes.PlayerSettings replacePlayerSettings(long rev,String repeatMode,Map<String,String> next,Integer time,String display,Integer transition){throw new UnsupportedOperationException();}
        public Routes.Storage storage(){return new Routes.Storage(10,20,0,30);}
        public void deleteMedia(String id){throw new UnsupportedOperationException();}
        public long submit(Routes.Command cmd){if(!"pause".equals(cmd.action))throw new AssertionError("expected synthetic pause");return 11;}
        public JsonObject commandResult(long id){return null;}
    }
}
