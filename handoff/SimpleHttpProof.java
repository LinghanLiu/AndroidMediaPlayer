package amp.http;
import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

public final class SimpleHttpProof {
    static Routes.Request req(String method,String path,String body,String cookie) {
        Map<String,String> h=new HashMap<>();
        h.put("Host","192.168.1.11:8083");h.put("Origin","http://192.168.1.11:8083");
        h.put("Content-Type","application/json");
        if(cookie!=null)h.put("Cookie",cookie);
        byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
        return new Routes.Request(method,path,null,"192.168.1.222","http",h,bytes.length,new ByteArrayInputStream(bytes));
    }
    static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
    public static void main(String[] args)throws Exception {
        Routes.Ports ports=(Routes.Ports)Proxy.newProxyInstance(Routes.Ports.class.getClassLoader(),new Class[]{Routes.Ports.class},(p,m,a)->null);
        PasswordAccount account=PasswordAccount.fixedAdministratorAccount();
        Routes.Config cfg=new Routes.Config(Collections.singleton("http://192.168.1.11:8083"),p->true,account,1024,1,3600000,"*");
        File file=Files.createTempFile("amp-http-sessions",".txt").toFile();
        try {
            Routes r=new Routes(ports,cfg,file);
            check(r.handle(req("GET","/api/v1/probe","",null)).status==401,"anonymous rejected");
            check(r.handle(req("POST","/api/v1/session","{\"username\":\"admin\",\"password\":\"wrong\"}",null)).status==401,"wrong password rejected");
            Routes.Response login=r.handle(req("POST","/api/v1/session","{\"username\":\"admin\",\"password\":\"admin\"}",null));
            check(login.status==200,"login succeeds via HTTP from arbitrary peer");
            String cookie=login.headers.get("Set-Cookie").split(";")[0];
            check(!login.headers.get("Set-Cookie").contains("; Secure"),"HTTP cookie usable");
            check(r.handle(req("GET","/api/v1/probe","",cookie)).status==404,"authenticated request");
            Routes restarted=new Routes(ports,cfg,file);
            check(restarted.handle(req("GET","/api/v1/probe","",cookie)).status==404,"login survives host restart");
            java.lang.reflect.Field clock=Routes.class.getDeclaredField("sessionClock");clock.setAccessible(true);
            clock.set(restarted,(java.util.function.LongSupplier)()->System.nanoTime()/1000000+400L*24*3600000);
            check(restarted.handle(req("GET","/api/v1/probe","",cookie)).status==404,"no hourly or absolute server expiry");
            check(restarted.handle(req("DELETE","/api/v1/session","",cookie)).status==204,"logout succeeds");
            check(new Routes(ports,cfg,file).handle(req("GET","/api/v1/probe","",cookie)).status==401,"logout persists");
            System.out.println("PASS: HTTP login, wrong/anonymous rejection, persistent session, no timed expiry, explicit logout");
        } finally {file.delete();new File(file+".tmp").delete();}
    }
}
