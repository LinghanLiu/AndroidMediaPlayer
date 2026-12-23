package io.github.linghanliu.player;

import amp.http.LanHttpServer;
import amp.http.PasswordAccount;
import amp.http.Routes;
import com.google.gson.JsonObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.*;
import javax.net.ssl.*;

public final class ManagedWebProof {
    private static int verified;
    private static final String NAME="amp-c22-fixture.example";
    private static final String ORIGIN="https://"+NAME+":8083";
    private static byte[] ip(String value) { return V1LanConfig.parsePrivate(value).getAddress(); }

    static void check(boolean result,String test) {
        if(!result) throw new AssertionError(test);
        verified++;
        System.out.println("PASS "+test);
    }
    static void rejected(Runnable action,String test) {
        boolean rejected=false;
        try { action.run(); } catch(IllegalArgumentException expected) { rejected=true; }
        check(rejected,test);
    }
    public static void main(String[] args) throws Exception {
        var exact=V1LanTlsSettings.Scope.parse("192.168.34.12",null);
        check(exact.allows("192.168.34.12") && !exact.allows("192.168.34.13"),"existing exact management PC stays exact");
        check(exact.onLink(ip("192.168.34.31"),24) && !exact.onLink(ip("192.168.35.31"),24),"DHCP address must share the authorized peer link");
        var subnet=V1LanTlsSettings.Scope.parse(null,"192.168.34.0/24");
        check(subnet.allows("192.168.34.12") && subnet.allows("192.168.34.13"),"explicit subnet admits authorized LAN hosts to login");
        check(!subnet.allows("192.168.35.12") && !subnet.allows("127.0.0.1") && !subnet.allows("8.8.8.8"),"explicit subnet rejects off-scope peer/IP");
        check(subnet.onLink(ip("192.168.34.129"),23) && !subnet.onLink(ip("192.168.34.129"),25),"explicit scope never reaches beyond current link prefix");
        rejected(()->V1LanTlsSettings.Scope.parse("192.168.34.12","192.168.34.0/24"),"reject ambiguous exact + subnet policy");
        rejected(()->V1LanTlsSettings.Scope.parse(null,null),"reject absent access grant");
        rejected(()->V1LanTlsSettings.Scope.parse(null,"172.16.0.0/11"),"reject CIDR covering nonprivate addresses");
        rejected(()->V1LanTlsSettings.Scope.parse(null,"192.168.34.12/24"),"reject noncanonical scope");
        rejected(()->V1LanTlsSettings.Scope.parse("127.0.0.1",null),"reject loopback production peer");
        rejected(()->new V1LanTlsSettings(null,"managed-key","192.168.34.12",null,null,null),"reject incomplete hostname policy");
        rejected(()->new V1LanTlsSettings(NAME,null,"192.168.34.12",null,null,null),"reject missing granted key alias");
        var direct=new V1LanTlsSettings("ip",null,"managed-ip","192.168.77.100",null,null,null);
        check(direct.endpointHost("192.168.77.11").equals("192.168.77.11"),"direct HTTPS host derives from active private interface");
        check(!direct.bindingKey("192.168.77.11").equals(direct.bindingKey("192.168.1.12")),"DHCP reassign invalidates prior endpoint binding");
        rejected(()->direct.endpointHost("8.8.8.8"),"direct mode rejects public address");
        rejected(()->direct.endpointHost("127.0.0.1"),"direct mode rejects loopback address");
        rejected(()->new V1LanTlsSettings("ip","manual.example","key","192.168.77.100",null,null,null),"direct mode rejects manual hostname");
        char[] pin="local-regression-fixture".toCharArray();
        KeyStore ks=KeyStore.getInstance("PKCS12");
        try(InputStream source=Files.newInputStream(Path.of(args[0]))) { ks.load(source,pin); }
        X509Certificate cert=(X509Certificate)ks.getCertificate("fixture");
        check(V1TlsCredential.hasExactSan(cert,"192.168.77.11"),"certificate accepts exactly assigned private IPv4 SAN");
        check(!V1TlsCredential.hasExactSan(cert,"192.168.1.12"),"different DHCP IPv4 cannot use old certificate");
        check(V1TlsCredential.hasExactSan(cert,NAME),"DNS SAN remains supported in DNS mode");
        PrivateKey key=(PrivateKey)ks.getKey("fixture",pin);
        var endpoint=V1TlsCredential.server(NAME,key,new X509Certificate[]{cert});
        KeyStore trust=KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null); trust.setCertificateEntry("fixture",cert);
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(trust);
        SSLContext client=SSLContext.getInstance("TLS"); client.init(null,tm.getTrustManagers(),null);
        char[] pw="isolated-test-account-unique".toCharArray();
        final var account=PasswordAccount.fromEncoded("testadmin",PasswordAccount.newRecord(pw));
        InetAddress bind=InetAddress.getByName("127.0.0.1");
        try(LanHttpServer server=start(bind,endpoint,account)) {
            int port=server.localPort();
            check(read(client,port,NAME,"GET","/api/v1/state",null,null).startsWith("HTTP/1.1 401"),"TLS normal browser without login cannot read state");
            check(read(client,port,NAME,"POST","/api/v1/playback","{}",null).startsWith("HTTP/1.1 401"),"unsigned browser cannot control playback");
            String login=read(client,port,NAME,"POST","/api/v1/session","{\"username\":\"testadmin\",\"password\":\""+new String(pw)+"\"}",null);
            check(login.startsWith("HTTP/1.1 200"),"one HTTPS password login succeeds without a client certificate");
            String cookie=Arrays.stream(login.split("\r\n")).filter(x->x.startsWith("Set-Cookie: ")).findFirst().orElseThrow().substring(12).split(";")[0];
            check(login.contains("SameSite=Strict") && login.contains("HttpOnly") && login.contains("Secure"),"browser session retains HTTPS/HttpOnly/SameSite");
            check(read(client,port,NAME,"GET","/api/v1/state",null,cookie).startsWith("HTTP/1.1 200"),"login works on secure state route");
            check(read(client,port,NAME,"POST","/api/v1/playback","{\"action\":\"pause\"}",cookie).startsWith("HTTP/1.1 202"),"same login controls playback without second proof");
            check(read(client,port,NAME,"DELETE","/api/v1/session",null,cookie).startsWith("HTTP/1.1 204") &&
                read(client,port,NAME,"GET","/api/v1/state",null,cookie).startsWith("HTTP/1.1 401"),"logout invalidates browser session");
            boolean wrong=false;
            try { read(client,port,"wrong.example","GET","/api/v1/state",null,null); }
            catch(SSLHandshakeException expected) { wrong=true; }
            check(wrong,"browser trust rejects incorrect DNS identity");
            SSLContext untrusted=SSLContext.getInstance("TLS"); untrusted.init(null,null,null);
            boolean refused=false;
            try { read(untrusted,port,NAME,"GET","/api/v1/state",null,null); }
            catch(SSLHandshakeException expected) { refused=true; }
            check(refused,"nontrusted test certificate still rejected");
        }
        try(LanHttpServer restored=start(bind,endpoint,account)) {
            check(read(client,restored.localPort(),NAME,"GET","/api/v1/state",null,null).startsWith("HTTP/1.1 401"),"controlled desktop listener restart stays HTTPS and protected");
        }
        Arrays.fill(pw,(char)0); Arrays.fill(pin,(char)0);
        System.out.println("MANAGED_WEB_OFFLINE_PROOF passed="+verified+"; desktop policy and fixture TLS only; no Android KeyChain, DNS, browser or boot acceptance");
    }
    private static LanHttpServer start(InetAddress bind,V1TlsCredential.Endpoint identity,PasswordAccount account) throws IOException {
        var config=new Routes.Config(Collections.singleton(ORIGIN),"127.0.0.1"::equals,account,1048576,1,3600_000);
        return new LanHttpServer(new Routes(new Ports(),config),bind,0,4,3000,7000,identity.factory);
    }
    private static String read(SSLContext ctx,int port,String host,String method,String path,String json,String cookie) throws IOException {
        try(Socket raw=new Socket()) {
            raw.connect(new InetSocketAddress("127.0.0.1",port),2000);
            try(SSLSocket tls=(SSLSocket)ctx.getSocketFactory().createSocket(raw,host,port,true)) {
                tls.setSoTimeout(4000);
                SSLParameters params=tls.getSSLParameters(); params.setEndpointIdentificationAlgorithm("HTTPS"); tls.setSSLParameters(params);
                tls.startHandshake();
                String request=method+" "+path+" HTTP/1.1\r\nHost: "+NAME+":8083\r\nOrigin: "+ORIGIN+"\r\nConnection: close\r\n";
                if(cookie!=null) request+="Cookie: "+cookie+"\r\n";
                if(json!=null) request+="Content-Type: application/json\r\nContent-Length: "+json.length()+"\r\n";
                tls.getOutputStream().write((request+"\r\n"+(json==null?"":json)).getBytes(StandardCharsets.US_ASCII));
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
