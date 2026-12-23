package io.github.linghanliu.player;

import android.content.Context;
import android.net.ConnectivityManager;
import android.util.AtomicFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.*;

/** Opt-in debug application only. No production switch, broadcast, web API, or credential export. */
final class DevOwnedWebTlsLab {
    private static final String LAB_PACKAGE="io.github.linghanliu.player.v1httpc08.directhttpslab";
    private static final String FIXTURE_DIR="amp-dev-web-lab";
    private static final String APPROVAL="scope.properties", ROOT="anchor.der", ACCOUNT="account.properties";
    private static final String CSR="request-v2.der", SIGNED_CHAIN="issued-chain-v2.der";
    private DevOwnedWebTlsLab() {}

    static boolean enabled(Context ctx) {
        return BuildConfig.AMP_DIRECT_HTTPS_LAB && LAB_PACKAGE.equals(ctx.getPackageName());
    }

    static final class Pending extends IOException {
        Pending() { super("Waiting for the independently issued public TLS chain."); }
    }
    static final class Settings {
        final V1LanTlsSettings policy;
        final X509Certificate ca;
        final String caPin;
        final File dir;
        private Settings(V1LanTlsSettings policy,X509Certificate ca,String pin,File dir) {
            this.policy=policy;this.ca=ca;this.caPin=pin;this.dir=dir;
        }
        String discriminator() {return "|app-owned-lab|"+caPin;}
        V1TlsCredential.Endpoint open(Context context,ConnectivityManager network)
                throws IOException,GeneralSecurityException {
            if(!enabled(context))throw new GeneralSecurityException("The local HTTPS lab is disabled.");
            if(!DevOwnedWebIdentity.installed(context)) {
                File issued=plainPath(dir,SIGNED_CHAIN);
                if(!issued.exists()) {
                    File request=plainPath(dir,CSR);
                    if(!request.exists()) {
                        byte[] publicCsr=DevOwnedWebIdentity.begin(policy,network);
                        AtomicFile pending=new AtomicFile(request);
                        FileOutputStream staged=pending.startWrite();
                        try {
                            staged.write(publicCsr);
                            staged.getFD().sync();
                            pending.finishWrite(staged);
                        } catch(IOException | RuntimeException error) {
                            pending.failWrite(staged);
                            throw error;
                        }
                    }
                    throw new Pending();
                }
                try(InputStream input=new FileInputStream(issued)) {
                    DevOwnedWebIdentity.install(context,policy,network,ca,input);
                }
            }
            return DevOwnedWebIdentity.reopen(context,policy,network,ca);
        }
    }

    static Settings read(Context context) throws IOException,GeneralSecurityException {
        if(!enabled(context))return null;
        File root=context.getNoBackupFilesDir().getCanonicalFile();
        File dir=new File(root,FIXTURE_DIR);
        if(Files.isSymbolicLink(dir.toPath()))throw new IOException("Invalid fixture directory.");
        File approved=plainPath(dir,APPROVAL);
        if(!approved.exists())return null;
        Map<String,String> scope=fields(approved,new HashSet<>(Arrays.asList("peer","issuerSha256")));
        String peer=scope.get("peer"),pin=scope.get("issuerSha256");
        if(!DevWebIdentityProof.exactPrivateIp(peer).equals(peer) || !pin.matches("[0-9a-f]{64}"))
            throw new IOException("The fixture peer or approved issuer pin is invalid.");
        byte[] publicRoot;
        try(InputStream in=new FileInputStream(plainPath(dir,ROOT))) {publicRoot=DevWebIdentityProof.readBounded(in);}
        byte[] fingerprint=MessageDigest.getInstance("SHA-256").digest(publicRoot);
        StringBuilder actual=new StringBuilder(64);
        for(byte x:fingerprint){actual.append(Character.forDigit(x>>>4&15,16));actual.append(Character.forDigit(x&15,16));}
        if(!pin.contentEquals(actual))throw new GeneralSecurityException("The independently approved fixture issuer did not match.");
        X509Certificate ca=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(publicRoot));
        if(!MessageDigest.isEqual(ca.getEncoded(),publicRoot))throw new GeneralSecurityException("Expected one public DER fixture issuer.");
        Map<String,String> account=fields(plainPath(dir,ACCOUNT),new HashSet<>(Arrays.asList("username","verifier")));
        V1LanTlsSettings policy=new V1LanTlsSettings("ip",null,"app-owned-dev-fixture",peer,null,account.get("username"),account.get("verifier"));
        return new Settings(policy,ca,pin,dir);
    }
    private static File plainPath(File dir,String name)throws IOException {
        if(Files.isSymbolicLink(dir.toPath()))throw new IOException("Invalid fixture directory.");
        File f=new File(dir,name);
        if(Files.isSymbolicLink(f.toPath()))throw new IOException("Invalid fixture file.");
        if(f.exists() && !f.isFile())throw new IOException("Invalid fixture file.");
        return f;
    }
    private static Map<String,String> fields(File file,Set<String> expected)throws IOException {
        final byte[] bytes;
        try(InputStream in=new FileInputStream(file)) {
            byte[] bounded=new byte[1025];int used=0;
            for(int n;(n=in.read(bounded,used,bounded.length-used))>0;){
                used+=n;if(used>=bounded.length)throw new IOException("Invalid bounded local fixture.");
            }
            bytes=Arrays.copyOf(bounded,used);
        }
        for(byte b:bytes) if((b<32 || b>126) && b!='\n' && b!='\r')throw new IOException("Invalid ASCII fixture.");
        Map<String,String> map=new HashMap<>();
        for(String line:new String(bytes,StandardCharsets.US_ASCII).trim().split("\\r?\\n",-1)) {
            int at=line.indexOf('=');
            if(at<=0 || at==line.length()-1 || map.put(line.substring(0,at),line.substring(at+1))!=null)
                throw new IOException("Invalid fixture fields.");
        }
        if(!map.keySet().equals(expected))throw new IOException("Unexpected fixture fields.");
        return map;
    }
}
