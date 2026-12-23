package amp.videosync;

import java.nio.file.*;
import java.security.*;
import java.security.cert.*;
import java.util.Arrays;
import javax.security.auth.x500.X500Principal;

public final class LabCaChainTest {
    private static int passes;
    private static void check(boolean ok)throws Exception{if(!ok)throw new Exception("Test failed");passes++;}
    private static X509Certificate cert(Path path)throws Exception{try(java.io.InputStream in=Files.newInputStream(path)){
        return (X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(in);
    }}
    private interface Throwing{void run()throws Exception;}
    private static void denied(Throwing operation)throws Exception{
        try{operation.run();}catch(GeneralSecurityException expected){passes++;return;}
        throw new Exception("Unsafe enrollment was accepted");
    }
    public static void main(String[] args)throws Exception{
        Path dir=Paths.get(args[0]);
        X509Certificate root=cert(dir.resolve("ca.cer")), client=cert(dir.resolve("follower.cer")), server=cert(dir.resolve("leader.cer"));
        byte[] pin=MessageDigest.getInstance("SHA-256").digest(root.getEncoded()), wrong=pin.clone();
        wrong[0]^=1;
        byte[] chain=Files.readAllBytes(dir.resolve("identity-chain.pem"));
        X500Principal expected=new X500Principal("CN=AMP synthetic Android follower");
        X509Certificate[] verified=LabClientChain.verify(chain,pin,client.getPublicKey(),expected);
        check(verified.length==2&&verified[0].equals(client)&&verified[1].equals(root));
        check(server.getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.1"));
        check(server.getSubjectAlternativeNames().stream().anyMatch(san->san.get(0).equals(7)&&san.get(1).equals("127.0.0.1")));
        denied(()->LabClientChain.verify(chain,wrong,client.getPublicKey(),expected));
        denied(()->LabClientChain.verify(chain,pin,server.getPublicKey(),expected));
        denied(()->LabClientChain.verify(chain,pin,client.getPublicKey(),new X500Principal("CN=wrong")));
        denied(()->LabClientChain.verify(client.getEncoded(),pin,client.getPublicKey(),expected));
        denied(()->LabClientChain.verify(new byte[65537],pin,client.getPublicKey(),expected));
        byte[] serverAsClient=new byte[server.getEncoded().length+root.getEncoded().length];
        System.arraycopy(server.getEncoded(),0,serverAsClient,0,server.getEncoded().length);
        System.arraycopy(root.getEncoded(),0,serverAsClient,server.getEncoded().length,root.getEncoded().length);
        denied(()->LabClientChain.verify(serverAsClient,pin,server.getPublicKey(),server.getSubjectX500Principal()));
        byte[] mutated=chain.clone(); Arrays.fill(mutated,40,64,(byte)'!');
        denied(()->LabClientChain.verify(mutated,pin,client.getPublicKey(),expected));
        System.out.println("LabCaChainTest checks passed: "+passes);
    }
}

