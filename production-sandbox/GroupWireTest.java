package amp.videosync;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.Certificate;
import java.util.concurrent.*;
import javax.net.ssl.*;

public final class GroupWireTest {
    private static final String MEDIA="abababababababababababababababababababababababababababababababab";
    private static final byte[] LOOP={127,0,0,1};
    private static int checks;
    private static final class Engine implements GroupWire.Engine {
        final boolean valid;
        volatile long played,stopped;
        Engine(boolean valid){this.valid=valid;}
        @Override public boolean prepare(String sha) throws Exception {Thread.sleep(50);return valid&&MEDIA.equals(sha);}
        @Override public void begin(){played=System.nanoTime();}
        @Override public void stop(){stopped=System.nanoTime();}
    }
    public static void main(String[] args)throws Exception{
        Path root=Paths.get(args[0]);
        char[] pass=Files.readAllLines(root.resolve("password")).get(0).toCharArray();
        KeyStore leader=load(root.resolve("leader.p12"),pass), follower=load(root.resolve("follower.p12"),pass);
        Certificate l=leader.getCertificate("leader"),f=follower.getCertificate("follower");
        SSLContext ls=tls(leader,pass,f),fs=tls(follower,pass,l);
        java.util.Arrays.fill(pass,'\0');
        for(boolean shouldPlay:new boolean[]{true,false}){
            int port;
            try(ServerSocket probe=new ServerSocket(0,1,InetAddress.getLoopbackAddress())){port=probe.getLocalPort();}
            PeerLink.Peer lConfig=new PeerLink.Peer(PeerLink.Role.LEADER,LOOP,LOOP,port,"127.0.0.1",pin(f),true);
            PeerLink.Peer fConfig=new PeerLink.Peer(PeerLink.Role.FOLLOWER,LOOP,LOOP,port,"127.0.0.1",pin(l),true);
            Engine le=new Engine(true),fe=new Engine(shouldPlay);
            GroupWire.Leader node=new GroupWire.Leader(le);
            GroupWire.Follower subordinate=new GroupWire.Follower(fe);
            ExecutorService pool=Executors.newFixedThreadPool(2);
            try(SSLServerSocket listener=PeerLink.listen(ls,lConfig,true)){
                pool.submit(()->{
                    try(SSLSocket socket=PeerLink.accept(listener,lConfig)){node.drive(socket);}
                    catch(IOException done){/* expected close */}
                });
                pool.submit(()->{
                    try(SSLSocket socket=PeerLink.dial(fs,fConfig)){subordinate.drive(socket);}
                    catch(IOException done){/* expected close */}
                });
                check(!node.requestStart(MEDIA),"requests cannot start before paired clock readiness");
                await(()->node.phase()==GroupWire.Phase.READY,8_000);
                check(node.requestStart(MEDIA),"queued with connected clocks");
                if(shouldPlay){
                    await(()->le.played>0&&fe.played>0,7_000);
                    check(node.phase()==GroupWire.Phase.PLAYING&&subordinate.phase()==GroupWire.Phase.PLAYING,"actual paired protocol started both fake engines");
                    System.out.printf(java.util.Locale.ROOT,"GroupWire test native-entry fake skew on same Windows host: %.3f ms.%n",
                                      Math.abs(le.played-fe.played)/1e6);
                    node.requestStop();
                    await(()->le.stopped>0&&fe.stopped>0,3_000);
                    check(true,"authenticated stop propagated");
                }else{
                    await(()->node.phase()==GroupWire.Phase.ERROR,5_000);
                    check(le.played==0&&fe.played==0,"failed local media proof prevents starting either engine");
                }
            }finally{node.close();subordinate.close();pool.shutdownNow();}
        }
        System.out.println("GroupWire: "+checks+" checks passed; real same-host mTLS, fake renderers.");
    }
    private static void await(java.util.function.BooleanSupplier ok,long timeout)throws Exception{
        long end=System.nanoTime()+timeout*1_000_000L;
        while(!ok.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(20);
        if(!ok.getAsBoolean())throw new AssertionError("Timeout waiting for group state");
    }
    private static KeyStore load(Path path,char[] pass)throws Exception{
        KeyStore k=KeyStore.getInstance("PKCS12");
        try(InputStream in=Files.newInputStream(path)){k.load(in,pass);}return k;
    }
    private static byte[] pin(Certificate c)throws Exception{return MessageDigest.getInstance("SHA-256").digest(c.getEncoded());}
    private static SSLContext tls(KeyStore own,char[] pass,Certificate other)throws Exception{
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(own,pass);
        KeyStore trusted=KeyStore.getInstance(KeyStore.getDefaultType());trusted.load(null);trusted.setCertificateEntry("peer",other);
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(trusted);
        SSLContext ctx=SSLContext.getInstance("TLS");ctx.init(km.getKeyManagers(),tm.getTrustManagers(),null);
        return ctx;
    }
    private static void check(boolean yes,String label){if(!yes)throw new AssertionError(label);checks++;}
}