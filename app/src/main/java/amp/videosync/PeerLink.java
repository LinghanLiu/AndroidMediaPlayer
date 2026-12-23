package amp.videosync;

import java.io.*;
import java.net.*;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.Objects;
import javax.net.ssl.*;

/** An opt-in peer channel. Caller supplies device-owned trust/key managers in an initialized SSLContext. */
public final class PeerLink {
    private PeerLink(){}
    public enum Role { LEADER, FOLLOWER }
    public static final class Peer {
        public final Role localRole;
        public final InetAddress localAddress, remoteAddress;
        public final int port;
        public final String serverIdentity;
        private final byte[] remoteCertSha256;
        public Peer(Role role,byte[] localIp,byte[] remoteIp,int port,String serverIdentity,byte[] peerPin,
                    boolean allowLoopbackFixture)throws IOException{
            localRole=Objects.requireNonNull(role);
            localAddress=checkedAddress(localIp,allowLoopbackFixture);
            remoteAddress=checkedAddress(remoteIp,allowLoopbackFixture);
            if(port<1024||port>65535)throw new IOException("Invalid peer port");
            this.port=port;
            if(serverIdentity==null||!serverIdentity.matches("[A-Za-z0-9][A-Za-z0-9.:-]{0,126}"))
                throw new IOException("Invalid configured certificate name");
            this.serverIdentity=serverIdentity;
            if(peerPin==null||peerPin.length!=32)throw new IOException("A peer certificate pin is required");
            remoteCertSha256=peerPin.clone();
        }
    }
    public static SSLSocket dial(SSLContext context,Peer peer)throws IOException{
        if(peer.localRole!=Role.FOLLOWER)throw new IOException("Only the configured follower dials");
        Socket raw=new Socket();
        try{
            raw.setTcpNoDelay(true);
            raw.bind(new InetSocketAddress(peer.localAddress,0));
            raw.connect(new InetSocketAddress(peer.remoteAddress,peer.port),1500);
            SSLSocket socket=(SSLSocket)context.getSocketFactory().createSocket(raw,peer.serverIdentity,peer.port,true);
            configure(socket,true);
            socket.startHandshake();
            verifyPeer(socket,peer);
            return socket;
        }catch(IOException|RuntimeException failure){try{raw.close();}catch(IOException ignored){}throw failure;}
    }
    public static SSLServerSocket listen(SSLContext context,Peer peer,boolean enabled)throws IOException{
        if(!enabled||peer.localRole!=Role.LEADER)throw new IOException("Only an explicitly enabled leader may bind");
        SSLServerSocket server=(SSLServerSocket)context.getServerSocketFactory().createServerSocket();
        try{
            server.setNeedClientAuth(true);
            server.setEnabledProtocols(modern(server.getSupportedProtocols()));
            server.bind(new InetSocketAddress(peer.localAddress,peer.port),2); server.setSoTimeout(1000);
            return server;
        }catch(IOException|RuntimeException failure){try{server.close();}catch(IOException ignored){}throw failure;}
    }
    public static SSLSocket accept(SSLServerSocket server,Peer peer)throws IOException{
        if(peer.localRole!=Role.LEADER)throw new IOException("Only configured leader accepts");
        SSLSocket socket=(SSLSocket)server.accept();
        try{
            if(!peer.remoteAddress.equals(socket.getInetAddress()))throw new IOException("Unconfigured peer address");
            configure(socket,false);
            socket.startHandshake();
            verifyPeer(socket,peer);
            return socket;
        }catch(IOException|RuntimeException failure){try{socket.close();}catch(IOException ignored){}throw failure;}
    }
    private static void configure(SSLSocket socket,boolean client)throws IOException{
        socket.setTcpNoDelay(true);socket.setSoTimeout(1800);
        SSLParameters params=socket.getSSLParameters();
        params.setProtocols(modern(socket.getSupportedProtocols()));
        if(client)params.setEndpointIdentificationAlgorithm("HTTPS");else params.setNeedClientAuth(true);
        socket.setSSLParameters(params);
    }
    private static String[] modern(String[] supported)throws IOException{
        java.util.List<String> usable=new java.util.ArrayList<>();
        for(String name:supported)if("TLSv1.3".equals(name)||"TLSv1.2".equals(name))usable.add(name);
        if(usable.isEmpty())throw new IOException("Modern TLS is required");
        return usable.toArray(new String[0]);
    }
    private static void verifyPeer(SSLSocket socket,Peer peer)throws IOException {
        try{
            Certificate[] chain=socket.getSession().getPeerCertificates();
            if(chain.length==0||!MessageDigest.isEqual(peer.remoteCertSha256,
                     MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())))
                throw new IOException("Configured peer identity did not match");
        }catch(GeneralSecurityException unavailable){throw new IOException("Verified peer identity unavailable",unavailable);}
    }
    private static InetAddress checkedAddress(byte[] ip,boolean lab)throws IOException{
        InetAddress addr=InetAddress.getByAddress(Objects.requireNonNull(ip));
        if(addr.isAnyLocalAddress()||addr.isMulticastAddress()||addr.isLinkLocalAddress())
            throw new IOException("A fixed local peer address is required");
        if(addr.isLoopbackAddress()&&lab)return addr;
        if(!addr.isSiteLocalAddress())throw new IOException("Only explicit private LAN IPv4 addresses are enabled");
        if(ip.length!=4)throw new IOException("IPv6 requires explicit venue policy");
        return addr;
    }
}