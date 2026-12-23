package io.github.linghanliu.player;

import amp.http.*;
import com.google.gson.JsonObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.*;
import javax.net.ssl.*;

public final class DirectIpWebProof {
    private static final String IP="192.168.34.31", WRONG_IP="192.168.34.32", DNS="amp-c22-fixture.example";
    private static final String AUTHORITY=IP+":8083", ORIGIN="https://"+AUTHORITY;
    private static final InetAddress LOOP=InetAddress.getLoopbackAddress();
    private static int checks;
    interface Attempt { void run() throws Exception; }
    private static void check(boolean b,String name) {
        if(!b)throw new AssertionError(name);
        ++checks;
        System.out.println("PASS "+name);
    }
    private static void rejects(Class<? extends Exception> error,Attempt run,String name)throws Exception{
        boolean result=false;
        try{run.run();}catch(Exception expected){if(!error.isInstance(expected))throw expected;result=true;}
        check(result,name);
    }

    public static void main(String[] args)throws Exception{
        V1LanTlsSettings direct=new V1LanTlsSettings(null,true,"fixture-grant",null,"192.168.34.0/24",null,null);
        var legacy=new V1LanTlsSettings(DNS,"fixture-grant",null,"192.168.34.0/24",null,null);
        check(direct.privateIpv4 && direct.identityFor(IP).equals(IP),"managed mode picks the qualified link IP, not a manually entered host");
        check(legacy.identityFor(IP).equals(DNS)&&!legacy.privateIpv4,"legacy DNS endpoint remains independent of local IP");
        check(!direct.sameAs(legacy)&&!direct.bindingKey(IP).equals(legacy.bindingKey(IP)),"identity modes invalidate one another on refresh");
        check(!direct.bindingKey(IP).equals(direct.bindingKey(WRONG_IP)),"address change invalidates prior listener key");
        check(direct.scope.onLink(V1LanConfig.parsePrivate(IP).getAddress(),24)&&!direct.scope.onLink(V1LanConfig.parsePrivate("192.168.35.31").getAddress(),24),"existing qualified link selection preserved");
        check(direct.scope.allows("192.168.34.12")&&!direct.scope.allows("192.168.35.12"),"scope remains bounded");
        rejects(IllegalArgumentException.class,()->new V1LanTlsSettings(DNS,true,"fixture-grant","192.168.34.12",null,null,null),"ambiguous IP plus DNS policy rejected");
        rejects(IllegalArgumentException.class,()->new V1LanTlsSettings(null,true,"fixture-grant",null,null,null,null),"no approved peer or subnet rejected");
        rejects(IllegalArgumentException.class,()->new V1LanTlsSettings(IP,"fixture-grant","192.168.34.12",null,null,null),"literal not silently accepted in existing DNS policies");
        for(String in:new String[]{"127.0.0.1","8.8.8.8","169.254.5.1","192.168.034.31"," "+IP,"::ffff:192.168.34.31"})
            rejects(IllegalArgumentException.class,()->V1TlsCredential.canonicalPrivateIpv4(in),"reject malformed or outside private IPv4: "+in);
        for(String in:new String[]{"10.0.0.2","172.18.0.2","192.168.34.31"})
            check(in.equals(V1TlsCredential.canonicalPrivateIpv4(in)),"canonical RFC1918 address "+in);

        char[] pin=args[3].toCharArray();
        KeyStore bundle=readStore(args[0],pin);
        KeyStore dnsBundle=readStore(args[1],pin);
        KeyStore authority=readStore(args[2],pin);
        PrivateKey key=(PrivateKey)bundle.getKey("leaf",pin), dnsKey=(PrivateKey)dnsBundle.getKey("leaf",pin);
        X509Certificate[] chain=chain(bundle), dnsChain=chain(dnsBundle);
        Arrays.fill(pin,'\0');
        var ipEndpoint=V1TlsCredential.serverPrivateIpv4(IP,key,chain);
        var dnsEndpoint=V1TlsCredential.server(DNS,key,chain);
        check(ORIGIN.equals(ipEndpoint.origin(8083)),"the only advertised IP origin is the exact validated HTTPS origin");
        check(("https://"+DNS+":8083").equals(dnsEndpoint.origin(8083)),"existing DNS SAN still produces DNS origin");
        rejects(GeneralSecurityException.class,()->V1TlsCredential.serverPrivateIpv4(WRONG_IP,key,chain),"DHCP address not covered by exact IP SAN cannot start listener");
        rejects(GeneralSecurityException.class,()->V1TlsCredential.serverPrivateIpv4(IP,dnsKey,dnsChain),"numeric CN and dNSName do not match an IP SAN");
        rejects(GeneralSecurityException.class,()->V1TlsCredential.server("wrong.example",key,chain),"uncovered DNS name cannot start");
        check(dnsChain[0].getSubjectAlternativeNames().stream().noneMatch(s->Integer.valueOf(7).equals(s.get(0))),"negative fixture has no iPAddress SAN");

        KeyStore trust=KeyStore.getInstance(KeyStore.getDefaultType());trust.load(null);
        trust.setCertificateEntry("isolated-ca",authority.getCertificate("fixture-ca"));
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(trust);
        SSLContext client=SSLContext.getInstance("TLS");client.init(null,tm.getTrustManagers(),null);
        SSLContext untrusted=SSLContext.getInstance("TLS");untrusted.init(null,null,null);
        String pw="Test-Only-"+UUID.randomUUID();
        var account=PasswordAccount.fromEncoded("testadmin",PasswordAccount.newRecord(pw.toCharArray()));
        try(LanHttpServer server=start(ipEndpoint,account)){
            int port=server.localPort();
            check(request(client,port,IP,AUTHORITY,null,"GET","/api/v1/state",null,null).startsWith("HTTP/1.1 401"),"actual TLS, no cookie cannot read state");
            check(request(client,port,IP,AUTHORITY,ORIGIN,"POST","/api/v1/playback","{\"action\":\"pause\"}",null).startsWith("HTTP/1.1 401"),"actual TLS, anonymous control denied");
            String json="{\"username\":\"testadmin\",\"password\":\""+pw+"\"}";
            check(request(client,port,IP,WRONG_IP+":8083","https://"+WRONG_IP+":8083","POST","/api/v1/session",json,null).startsWith("HTTP/1.1 403"),"valid TLS cannot override approved Host");
            check(request(client,port,IP,AUTHORITY,"https://different.example","POST","/api/v1/session",json,null).startsWith("HTTP/1.1 403"),"valid TLS cannot override approved browser origin");
            check(request(client,port,IP,AUTHORITY,null,"POST","/api/v1/session",json,null).startsWith("HTTP/1.1 403"),"same-origin login required");
            String login=request(client,port,IP,AUTHORITY,ORIGIN,"POST","/api/v1/session",json,null);
            check(login.startsWith("HTTP/1.1 200"),"browser-style login succeeds over IP SAN with trusted CA and no browser client certificate");
            String cookie=Arrays.stream(login.split("\r\n")).filter(x->x.startsWith("Set-Cookie: ")).findFirst().orElseThrow().substring(12).split(";")[0];
            check(login.contains("SameSite=Strict")&&login.contains("HttpOnly")&&login.contains("Secure"),"cookie flags remain HTTPS only");
            check(request(client,port,IP,AUTHORITY,ORIGIN,"GET","/api/v1/state",null,cookie).startsWith("HTTP/1.1 200"),"session reads player status");
            check(request(client,port,IP,AUTHORITY,ORIGIN,"POST","/api/v1/playback","{\"action\":\"pause\"}",cookie).startsWith("HTTP/1.1 202"),"same session issues playback control");
            check(request(client,port,IP,AUTHORITY,ORIGIN,"DELETE","/api/v1/session",null,cookie).startsWith("HTTP/1.1 204")&&
                request(client,port,IP,AUTHORITY,ORIGIN,"GET","/api/v1/state",null,cookie).startsWith("HTTP/1.1 401"),"logout still invalidates cookie");
            rejects(SSLHandshakeException.class,()->request(client,port,WRONG_IP,AUTHORITY,ORIGIN,"GET","/api/v1/state",null,null),"ordinary TLS client refuses wrong literal IP identity");
            rejects(SSLHandshakeException.class,()->request(untrusted,port,IP,AUTHORITY,ORIGIN,"GET","/api/v1/state",null,null),"ordinary TLS client refuses issuer it does not trust");
        }
        try(LanHttpServer server=start(dnsEndpoint,account)){
            String dnsAuthority=DNS+":8083";
            check(request(client,server.localPort(),DNS,dnsAuthority,"https://"+dnsAuthority,"GET","/api/v1/state",null,null).startsWith("HTTP/1.1 401"),"actual DNS-mode TLS path still opens securely");
            check(request(client,server.localPort(),DNS,AUTHORITY,ORIGIN,"GET","/api/v1/state",null,null).startsWith("HTTP/1.1 403"),"DNS mode never silently advertises the IP Host");
        }
        System.out.println("DIRECT_IP_PROOF passed="+checks+"; loopback transport with logical IP identity, no Android install, grants, network configuration, or browser roots.");
    }

    private static X509Certificate[] chain(KeyStore store)throws Exception{
        Certificate[] c=store.getCertificateChain("leaf");
        return Arrays.copyOf(c,c.length,X509Certificate[].class);
    }
    private static KeyStore readStore(String p,char[] pass)throws Exception{
        KeyStore k=KeyStore.getInstance("PKCS12");
        try(InputStream in=Files.newInputStream(Path.of(p))){k.load(in,pass);}
        return k;
    }
    private static LanHttpServer start(V1TlsCredential.Endpoint endpoint,PasswordAccount account)throws IOException{
        Routes.Config routes=new Routes.Config(Collections.singleton(endpoint.origin(8083)),LOOP.getHostAddress()::equals,account,1_000_000,1,60*60_000L);
        return new LanHttpServer(new Routes(new Ports(),routes),LOOP,0,4,2500,7000,endpoint.factory);
    }
    private static String request(SSLContext client,int port,String expected,String authority,String origin,String method,String path,String json,String cookie)throws IOException{
        try(Socket raw=new Socket()){
            raw.connect(new InetSocketAddress(LOOP,port),2000);
            try(SSLSocket tls=(SSLSocket)client.getSocketFactory().createSocket(raw,expected,port,true)){
                tls.setSoTimeout(4000);
                SSLParameters params=tls.getSSLParameters();params.setEndpointIdentificationAlgorithm("HTTPS");tls.setSSLParameters(params);
                tls.startHandshake();
                String req=method+" "+path+" HTTP/1.1\r\nHost: "+authority+"\r\nConnection: close\r\n";
                if(origin!=null)req+="Origin: "+origin+"\r\n";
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

