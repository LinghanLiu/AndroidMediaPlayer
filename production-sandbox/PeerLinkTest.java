package amp.videosync;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.Certificate;
import java.util.concurrent.*;
import javax.net.ssl.*;

public final class PeerLinkTest {
    private static final byte[] LOOP={127,0,0,1};
    private static int checks;
    public static void main(String[]args)throws Exception{
        Path root=Paths.get(args[0]);
        char[] pass=Files.readAllLines(root.resolve("password")).get(0).toCharArray();
        KeyStore leader=load(root.resolve("leader.p12"),pass), follower=load(root.resolve("follower.p12"),pass);
        Certificate l=leader.getCertificate("leader"), f=follower.getCertificate("follower");
        byte[] lp=pin(l),fp=pin(f);
        SSLContext ls=tls(leader,pass,f), fs=tls(follower,pass,l);
        java.util.Arrays.fill(pass,'\0');
        int port;
        try(ServerSocket pick=new ServerSocket(0,1,InetAddress.getLoopbackAddress())){port=pick.getLocalPort();}
        PeerLink.Peer lConfig=peer(PeerLink.Role.LEADER,port,"127.0.0.1",fp);
        PeerLink.Peer fConfig=peer(PeerLink.Role.FOLLOWER,port,"127.0.0.1",lp);
        refused(()->PeerLink.listen(ls,lConfig,false));
        refused(()->PeerLink.dial(fs,lConfig));
        refused(()->PeerLink.listen(ls,fConfig,true));
        refused(()->new PeerLink.Peer(PeerLink.Role.LEADER,new byte[]{0,0,0,0},LOOP,port,"localhost",fp,false));
        refused(()->new PeerLink.Peer(PeerLink.Role.FOLLOWER,LOOP,new byte[]{8,8,8,8},port,"localhost",lp,true));
        ExecutorService worker=Executors.newSingleThreadExecutor();
        try(SSLServerSocket sock=PeerLink.listen(ls,lConfig,true)){
            Future<Integer> accepted=worker.submit(()->{
                try(SSLSocket client=PeerLink.accept(sock,lConfig);
                    DataInputStream in=new DataInputStream(client.getInputStream());
                    DataOutputStream out=new DataOutputStream(client.getOutputStream())){
                    int actual=in.readInt();
                    out.writeInt(actual+1);out.flush();return actual;
                }
            });
            try(SSLSocket followerSocket=PeerLink.dial(fs,fConfig);
                DataInputStream in=new DataInputStream(followerSocket.getInputStream());
                DataOutputStream out=new DataOutputStream(followerSocket.getOutputStream())){
                out.writeInt(81);out.flush();
                check(in.readInt()==82&&accepted.get(3,TimeUnit.SECONDS)==81,"mutual TLS and configured identity permit actual data");
            }
            byte[] wrong=fp.clone();wrong[0]^=1;
            PeerLink.Peer leaderWrong=peer(PeerLink.Role.LEADER,port,"127.0.0.1",wrong);
            Future<Boolean> rejected=worker.submit(()->{try(SSLSocket untrusted=PeerLink.accept(sock,leaderWrong)){return untrusted.isClosed();}
                catch(IOException expected){return true;}});
            // TLS chain succeeds, but application peer pin still blocks server-side trust.
            try(SSLSocket probe=PeerLink.dial(fs,fConfig)){
                check(rejected.get(5,TimeUnit.SECONDS)&&probe.getInputStream().read()==-1,"unmatched configured client identity refused");
            }
            Future<?> naming=worker.submit(()->{try(SSLSocket ignored=PeerLink.accept(sock,lConfig)){return ignored.isClosed();}
                catch(IOException expected){return true;}});
            refused(()->PeerLink.dial(fs,peer(PeerLink.Role.FOLLOWER,port,"different.invalid",lp)));
            naming.get(5,TimeUnit.SECONDS);
        }finally{worker.shutdownNow();}
        System.out.println("PeerLink: "+checks+" checks passed; two mutually authenticated local TLS peers; no LAN listener.");
    }
    private static PeerLink.Peer peer(PeerLink.Role role,int port,String name,byte[] pin)throws IOException{
        return new PeerLink.Peer(role,LOOP,LOOP,port,name,pin,true);
    }
    private static KeyStore load(Path path,char[] pass)throws Exception{
        KeyStore k=KeyStore.getInstance("PKCS12");
        try(InputStream in=Files.newInputStream(path)){k.load(in,pass);}return k;
    }
    private static byte[] pin(Certificate cert)throws Exception{return MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());}
    private static SSLContext tls(KeyStore own,char[] pass,Certificate other)throws Exception{
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(own,pass);
        KeyStore trusted=KeyStore.getInstance(KeyStore.getDefaultType());trusted.load(null);trusted.setCertificateEntry("peer",other);
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(trusted);
        SSLContext ctx=SSLContext.getInstance("TLS");ctx.init(km.getKeyManagers(),tm.getTrustManagers(),null);
        return ctx;
    }
    private interface Attempt{void run()throws Exception;}
    private static void refused(Attempt action)throws Exception{try{action.run();}catch(IOException no){checks++;return;}throw new AssertionError("Expected refusal");}
    private static void check(boolean yes,String message){if(!yes)throw new AssertionError(message);checks++;}
}