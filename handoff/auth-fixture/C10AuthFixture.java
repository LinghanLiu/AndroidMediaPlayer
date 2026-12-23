package amp.http;

import com.google.gson.Gson;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.net.ServerSocketFactory;

/** Local Windows-only test: standards interoperability plus real loopback server/routes, no device data. */
final class C10AuthFixture {
    private static final String NAME="c10-fixture";
    private static final String GOOD="public-c10-\u4e2d\u6587-\ud83d\udd13-cafe\u0301 ";
    private static final String WRONG="fixture-wrong-\u4e2d\u6587-2026";
    private static final Gson GSON=new Gson();
    private static int count;

    private static void check(boolean good,String label) {
        if(!good)throw new AssertionError(label);
        count++;System.out.println("PASS "+label);
    }
    private static byte[] reference(char[] p,byte[] salt,int iter)throws Exception {
        PBEKeySpec spec=new PBEKeySpec(p,salt,iter,256);
        try {return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();}
        finally {spec.clearPassword();}
    }
    private static String legacy(char[] password,int cost)throws Exception {
        byte[] salt=new byte[16];
        for(int i=0;i<16;i++) salt[i]=(byte)(1+3*i);
        byte[] verify=reference(password,salt,cost);
        try {
            return "pbkdf2-sha256$"+cost+"$"+Base64.getEncoder().encodeToString(salt)+"$"+Base64.getEncoder().encodeToString(verify);
        } finally {Arrays.fill(verify,(byte)0);}
    }
    private static HttpResponse<String> send(HttpClient client,String base,String path,String method,
                                              String cookie,String username,String password,boolean properOrigin)throws Exception {
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(15));
        if(!method.equals("GET"))b.header("Origin",properOrigin?base:"http://127.0.0.1:9");
        if(cookie!=null)b.header("Cookie",cookie);
        if(username!=null){
            Map<String,String> credentials=new HashMap<>();
            credentials.put("username",username);credentials.put("password",password);
            b.header("Content-Type","application/json");
            b.method(method,HttpRequest.BodyPublishers.ofString(GSON.toJson(credentials),StandardCharsets.UTF_8));
        } else b.method(method,HttpRequest.BodyPublishers.noBody());
        return client.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
    private static void testHttp(PasswordAccount account)throws Exception {
        InetAddress loopback=InetAddress.getByName("127.0.0.1");
        int port;
        try(ServerSocket free=new ServerSocket(0,1,loopback)){port=free.getLocalPort();}
        String base="http://127.0.0.1:"+port;
        Routes.Ports ports=(Routes.Ports)Proxy.newProxyInstance(C10AuthFixture.class.getClassLoader(),new Class<?>[]{Routes.Ports.class},(o,m,a)->{
            if(m.getName().equals("state"))return new Routes.State("idle",null,0L,0L,100,"list",1L,0L,false);
            throw new UnsupportedOperationException("Not part of auth fixture");
        });
        Routes.Config conf=new Routes.Config(Collections.singleton(base),"127.0.0.1"::equals,account,1048576,1,60000,"127.0.0.1");
        try(LanHttpServer server=new LanHttpServer(new Routes(ports,conf),loopback,port,2,2000,10000,ServerSocketFactory.getDefault())){
            HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();
            HttpResponse<String> anon=send(client,base,"/api/v1/state","GET",null,null,null,true);
            check(anon.statusCode()==401,"real HTTP rejects unauthenticated state");
            HttpResponse<String> foreign=send(client,base,"/api/v1/session","POST",null,NAME,GOOD,false);
            check(foreign.statusCode()==403 && foreign.headers().firstValue("Set-Cookie").isEmpty(),"real HTTP rejects foreign Origin with no cookie");
            HttpResponse<String> wrong=send(client,base,"/api/v1/session","POST",null,NAME,WRONG,true);
            check(wrong.statusCode()==401 && wrong.headers().firstValue("Set-Cookie").isEmpty(),"real HTTP wrong password 401 and no cookie");
            HttpResponse<String> correct=send(client,base,"/api/v1/session","POST",null,NAME,GOOD,true);
            String header=correct.headers().firstValue("Set-Cookie").orElse("");
            check(correct.statusCode()==200 && CorrectJson.authenticated(correct.body()),"real HTTP historical Unicode record authenticates");
            check(header.matches("AMP_WEB_SESSION=[a-f0-9]{64};.*") && header.contains("; HttpOnly") &&
                  header.contains("; SameSite=Strict") && header.contains("; Path=/api/v1"),"session cookie retains normal shape and flags");
            String cookie=header.split(";",2)[0];
            check(send(client,base,"/api/v1/state","GET",cookie,null,null,true).statusCode()==200,"normal cookie authorizes protected state");
            check(send(client,base,"/api/v1/session","DELETE",cookie,null,null,true).statusCode()==204,"normal logout returns 204");
            check(send(client,base,"/api/v1/state","GET",cookie,null,null,true).statusCode()==401,"replaying signed-out cookie cannot regain state");
        }
    }
    private static final class CorrectJson {
        static boolean authenticated(String value){return GSON.fromJson(value,com.google.gson.JsonObject.class).get("authenticated").getAsBoolean();}
    }
    public static void main(String[] args)throws Exception {
        boolean expectedNative=args.length>0 && args[0].equals("native");
        char[] good=GOOD.toCharArray(), wrong=WRONG.toCharArray();
        byte[] salt=new byte[16], direct=NativePasswordKdf.deriveIfAvailable(good,salt,600000);
        try {
            check((direct!=null)==expectedNative,expectedNative?"native library path active":"missing native library safely falls back");
            if(direct!=null){
                byte[] j=reference(good,salt,600000);
                try{check(MessageDigest.isEqual(direct,j),"native bytes equal historical JCA on CJK, supplementary, combining and trailing space");}
                finally{Arrays.fill(j,(byte)0);}
            }
            PasswordAccount old=PasswordAccount.fromEncoded(NAME,legacy(good,600000));
            check(old.verify(NAME,good),"existing 600k record accepted without reset");
            check(!old.verify(NAME,wrong),"valid-shape wrong password rejected");
            check(!old.verify("c10-wrong-user",good),"wrong username rejected even with matching valid-shape password");
            check(!old.verify(NAME,new char[]{'x','\uD83D'}),"malformed UTF-16 still fails closed");
            PasswordAccount upper=PasswordAccount.fromEncoded(NAME,legacy(good,2000000));
            check(upper.verify(NAME,good),"existing 2M record accepted at its original work factor");
            String encoded=PasswordAccount.newRecord(good);
            String[] fields=encoded.split("\\$",-1);
            byte[] j=reference(good,Base64.getDecoder().decode(fields[2]),600000);
            try {
                check(fields[0].equals("pbkdf2-sha256") && fields[1].equals("600000") &&
                      MessageDigest.isEqual(Base64.getDecoder().decode(fields[3]),j),"new record still readable by historical JCA");
            } finally {Arrays.fill(j,(byte)0);}
            char[] defaultFixture=new char[]{'a','d','m','i','n'};
            try {
                PasswordAccount local=PasswordAccount.localFactoryAccount();
                check(local.verify("admin",defaultFixture),"existing local-only default follows regular verifier");
                boolean refused=false;
                try { new Routes.Config(Collections.singleton("https://192.168.66.1:8083"),x->true,local,1048576,1,60000); }
                catch(IllegalArgumentException safe){refused=true;}
                check(refused,"local factory cannot bind ordinary nonloopback HTTPS");
            } finally {Arrays.fill(defaultFixture,'\0');}
            testHttp(old);
        } finally {
            Arrays.fill(good,'\0');Arrays.fill(wrong,'\0');
            if(direct!=null)Arrays.fill(direct,(byte)0);
        }
        System.out.println("C10 auth fixture "+count+"/"+count+" "+(expectedNative?"Windows native":"Windows JCA fallback")+"; no Android device or user's credentials used.");
    }
}