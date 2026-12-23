package amp.http;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.atomic.*;
import javax.net.ServerSocketFactory;
import javax.net.ssl.*;

public final class SessionIdleLab {
    private static final long MIN = 60000L;
    private static final long HARD = 480 * MIN;
    private static final String START = "{\"action\":\"pause\"}";
    private static final String USER = "fixtureadmin";
    private final String password = "Fixture-" + UUID.randomUUID();
    private final AtomicLong clock = new AtomicLong(1000L);
    private final AtomicInteger controls = new AtomicInteger();
    private int checks;
    private String origin;
    private SSLContext ssl;

    private void at(long millis) {clock.set(millis);}
    private void ok(boolean b, String name) {
        if (!b) throw new AssertionError(name);
        checks++;
    }
    private static final class Reply {
        final int code; final String cookie, body;
        Reply(int code,String cookie,String body){this.code=code;this.cookie=cookie;this.body=body;}
        String token(){return cookie.split(";",2)[0];}
    }
    private Reply call(String method,String path,String cookie,String body,String originHeader) throws Exception {
        final HttpURLConnection c = (HttpURLConnection)new URL(origin+"/api/v1/"+path).openConnection(Proxy.NO_PROXY);
        if (c instanceof HttpsURLConnection)((HttpsURLConnection)c).setSSLSocketFactory(ssl.getSocketFactory());
        try {
            c.setRequestMethod(method);c.setConnectTimeout(3000);c.setReadTimeout(5000);
            if (cookie!=null)c.setRequestProperty("Cookie",cookie);
            if (originHeader!=null)c.setRequestProperty("Origin",originHeader);
            if (body!=null){
                c.setRequestProperty("Content-Type","application/json");
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                try(OutputStream out=c.getOutputStream()){out.write(bytes);}
            }
            int code=c.getResponseCode();
            InputStream stream=code>=400?c.getErrorStream():c.getInputStream();
            ByteArrayOutputStream result=new ByteArrayOutputStream();
            if(stream!=null)try(InputStream in=stream){byte[] bytes=new byte[1024];for(int n;(n=in.read(bytes))!=-1;)result.write(bytes,0,n);}
            return new Reply(code,c.getHeaderField("Set-Cookie"),new String(result.toByteArray(),StandardCharsets.UTF_8));
        } finally {c.disconnect();}
    }
    private Reply login(String old) throws Exception {
        return call("POST","session",old,"{\"username\":\""+USER+"\",\"password\":\""+password+"\"}",origin);
    }
    private Reply renew(String cookie)throws Exception{return call("POST","session/activity",cookie,null,origin);}
    private Reply get(String path,String cookie)throws Exception{return call("GET",path,cookie,null,null);}
    private Reply write(String cookie,String json)throws Exception{return call("POST","playback",cookie,json,origin);}

    private void cases(boolean https,long idle)throws Exception {
        long t=1000;
        at(t);
        ok(get("state",null).code==401,"anonymous state");
        ok(renew(null).code==401,"anonymous activity");
        Reply wrongLogin=call("POST","session",null,"{\"username\":\""+USER+"\",\"password\":\"wrong-password\"}",origin); ok(wrongLogin.code==401&&wrongLogin.body.contains("invalid_credentials"),"bad password still rejected, got "+wrongLogin.code+" "+wrongLogin.body);
        Reply first=login(null);
        ok(first.code==200,"login");
        ok(first.cookie.contains("Max-Age=28800")&&first.cookie.contains("Path=/api/v1")&&first.cookie.contains("HttpOnly")&&first.cookie.contains("SameSite=Strict")&&first.cookie.contains("Secure")==https,"expected cookie flags/hard cap");
        String one=first.token();
        ok(one.matches("AMP_WEB_SESSION=[a-f0-9]{64}"),"token format unchanged");
        at(t+idle-3000); ok(get("state",one).code==200,"near-limit status works");
        at(t+idle-2000); ok(get("preview.jpg",one).code==204,"preview poll works");
        at(t+idle-1000); ok(get("state",one).code==200,"repeated status poll works");
        ok(call("GET","session/activity",one,null,null).code==405,"GET cannot extend");
        ok(call("POST","session/activity",one,null,null).code==403,"same-origin header required");
        ok(call("POST","session/activity",one,null,"https://example.invalid").code==403,"cross-origin activity denied");
        ok(call("POST","session/activity",one,"{}",origin).code==400,"body rejected");
        ok(call("POST","session/activity?x=1",one,null,origin).code==400,"query rejected");
        at(t+idle); ok(get("state",one).code==401,"idle deadline unaffected by status/preview/business failures");
        ok(renew(one).code==401,"expired session cannot renew");
        ok(write(one,START).code==401,"expired session cannot control");

        t+=idle+1000; at(t);
        String two=login(null).token();
        at(t+idle-2000);
        Reply active=renew(two);
        ok(active.code==204&&active.cookie==null,"deliberate activity renews without changing cookie");
        at(t+idle+1000); ok(get("state",two).code==200,"active session survives old fixed deadline");
        at(t+2*idle-3000); ok(write(two,START).code==202,"successful playback mutation renews");
        at(t+2*idle+1000); ok(get("state",two).code==200,"successful mutation extends previously renewed deadline");
        String wrong=two.substring(0,two.length()-1)+(two.endsWith("a")?"b":"a");
        ok(renew(wrong).code==401,"tampered cookie rejected");
        ok(controls.get()>0,"actual player route dispatched fixture");
        at(t+3*idle-4000);
        ok(write(two,"{\"action\":\"nonsense\"}").code==400,"invalid command does not renew");
        at(t+3*idle-3000);
        ok(get("state",two).code==401,"failed control cannot keep idle session");

        t+=3*idle+1000; at(t);
        String hard=login(null).token();
        // Keep active through the 8h hard limit with no wall-clock sleep.
        for(long d=idle-1; d<HARD; d+=idle-1){
            at(t+d); ok(renew(hard).code==204,"bounded active extension");
        }
        at(t+HARD-1); ok(get("state",hard).code==200,"works immediately before hard cutoff");
        at(t+HARD); ok(renew(hard).code==401 && get("state",hard).code==401,"hard cutoff holds even with active use");

        t+=HARD+1000; at(t);
        String browserA=login(null).token(), browserB=login(null).token(), changed=login(browserA).token();
        ok(!changed.equals(browserA)&&renew(browserA).code==401,"new login rotates previous browser token");
        ok(get("state",browserB).code==200,"other authorized browser is unaffected");
        Reply logout=call("DELETE","session",changed,null,origin);
        ok(logout.code==204&&logout.cookie.contains("Max-Age=0"),"explicit logout expires cookie");
        ok(renew(changed).code==401 && get("state",changed).code==401,"old logged-out cookie cannot renew");
        ok(get("state",browserB).code==200,"logout does not affect different browsers");

        t+=1000; at(t);
        String race=login(null).token();
        // The accepted command runs through the ordinary route; expiry advances while it is in the player path.
        at(t+idle-1);
        ok(write(race,"{\"action\":\"resume\"}").code==202,"in-flight command remained accepted");
        ok(renew(race).code==401,"completion after expiry must not resurrect it");
    }

    private void run(boolean https,SSLContext tls,long idle)throws Exception {
        if (https) ssl=tls;
        final InetAddress loop=InetAddress.getByAddress(new byte[]{127,0,0,1});
        int port;
        try(ServerSocket reserved=new ServerSocket(0,1,loop)){port=reserved.getLocalPort();}
        origin=(https?"https://":"http://")+"127.0.0.1:"+port;
        PasswordAccount account=PasswordAccount.fromEncoded(USER,PasswordAccount.newRecord(password.toCharArray()));
        Routes.Config cfg=new Routes.Config(Collections.singleton(origin),"127.0.0.1"::equals,account,900_000,1,idle,https?null:"127.0.0.1");
        Routes.Ports player=(Routes.Ports)java.lang.reflect.Proxy.newProxyInstance(Routes.Ports.class.getClassLoader(),
            new Class<?>[]{Routes.Ports.class},(obj,m,p)->{
                switch(m.getName()){
                    case "state": return new Routes.State("paused","fixture",0,20000,75,"list",1,1,false,"video");
                    case "previewFrame":case "requestPreview":return null;
                    case "submit":
                        controls.incrementAndGet();
                        if("resume".equals(((Routes.Command)p[0]).action))clock.addAndGet(2);
                        return 17L;
                    default: throw new AssertionError("unexpected player port "+m.getName());
                }
            });
        try(LanHttpServer live=new LanHttpServer(new Routes(player,cfg,clock::get),loop,port,4,1500,7000,
                https ? tls.getServerSocketFactory() : ServerSocketFactory.getDefault())) {
            ok(live.localPort()==port,"actual isolated listener");
            cases(https,idle);
        }
    }

    public static void main(String[] args)throws Exception{
        System.setProperty("sun.net.http.allowRestrictedHeaders","true");
        char[] pw=args[1].toCharArray();
        KeyStore file=KeyStore.getInstance("PKCS12");
        try(InputStream in=Files.newInputStream(Paths.get(args[0]))){file.load(in,pw);}
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); km.init(file,pw);
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(file);
        Arrays.fill(pw,'\0');
        SSLContext tls=SSLContext.getInstance("TLS"); tls.init(km.getKeyManagers(),tm.getTrustManagers(),null);
        SessionIdleLab lab=new SessionIdleLab();
        lab.run(true,tls,60*MIN);lab.run(false,null,20*MIN);
        System.out.println("SessionIdleLab: "+lab.checks+" passed across isolated real HTTPS and HTTP listeners.");
    }
}



