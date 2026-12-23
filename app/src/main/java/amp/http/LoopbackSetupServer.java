package amp.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ServerSocketFactory;

/** Explicit first-run server only: Android 127.0.0.1, optionally accessed by an approved local Windows forward. */
public final class LoopbackSetupServer implements Closeable {
    public interface Assets { Routes.Response get(String path); }
    private static final String HOST="127.0.0.1";
    private final Setup setup;
    private final LanHttpServer server;

    /** browserPort is the exact, explicitly authorized localhost entry port; bindPort is the Android loopback port. */
    public LoopbackSetupServer(LocalAdminEnrollment enrollment,LocalAdminEnrollment.Commit commit,Assets assets,
                               int bindPort,int browserPort,Runnable onClosedAfterCommit) throws IOException {
        if(bindPort<=0 || bindPort>65535 || browserPort<=0 || browserPort>65535)
            throw new IllegalArgumentException("Explicit valid local setup ports required.");
        if(enrollment.status()!=LocalAdminEnrollment.Status.FACTORY_REQUIRED)
            throw new IllegalStateException("Device is not in explicitly enabled fresh setup.");
        setup=new Setup(enrollment,commit,assets,browserPort,onClosedAfterCommit);
        server=new LanHttpServer(setup,InetAddress.getByName(HOST),bindPort,4,5_000,30_000,
                                 ServerSocketFactory.getDefault());
        setup.attach(server);
    }
    public int localPort(){return server.localPort();}
    @Override public void close(){setup.cancel();server.close();}

    private static final class Setup implements LanHttpServer.Handler {
        private static final String COOKIE="AMP_SETUP_SESSION";
        private static final String COOKIE_SUFFIX="; Path=/setup; HttpOnly; SameSite=Strict";
        private final LocalAdminEnrollment enrollment;
        private final LocalAdminEnrollment.Commit commit;
        private final Assets assets;
        private final String host,origin;
        private final Runnable onClosedAfterCommit;
        private final SecureRandom random=new SecureRandom();
        private final AtomicBoolean completed=new AtomicBoolean();
        private LocalAdminEnrollment.Permit permit;
        private String session;
        private long retryAfter=Long.MIN_VALUE;
        private volatile LanHttpServer attached;
        private volatile Routes.Response closingResponse;
        private volatile boolean commitSucceeded;

        Setup(LocalAdminEnrollment enrollment,LocalAdminEnrollment.Commit commit,Assets assets,int port,Runnable callback) {
            this.enrollment=Objects.requireNonNull(enrollment);this.commit=Objects.requireNonNull(commit);
            this.assets=Objects.requireNonNull(assets);this.host=HOST+":"+port;
            this.origin="http://"+host;this.onClosedAfterCommit=Objects.requireNonNull(callback);
        }
        void attach(LanHttpServer server){attached=server;if(completed.get())server.close();}
        @Override public boolean supportsScheme(String scheme){return "http".equals(scheme);}
        @Override public synchronized Routes.Response handle(Routes.Request r){
            try{return route(r);}
            catch(Routes.Failure e){return Routes.error(e.status,e.code,e.getMessage());}
            catch(IOException e){return Routes.error(400,"invalid_body","Invalid setup request body.");}
            catch(RuntimeException e){return Routes.error(500,"setup_error","Unable to complete local setup.");}
        }
        private Routes.Response route(Routes.Request r)throws Routes.Failure,IOException{
            if(!HOST.equals(r.peer) || !host.equals(r.header("Host")) || !"http".equals(r.scheme))
                return Routes.error(403,"loopback_only","Setup is available only through the exact local entry.");
            String caller=r.header("Origin");
            if(caller!=null && !origin.equals(caller) || "cross-site".equals(r.header("Sec-Fetch-Site")))
                return Routes.error(403,"origin_denied","Setup is same-origin only.");
            if(closingResponse!=null || completed.get())return Routes.error(410,"setup_complete","This setup service is closing.");
            if(r.query!=null)return Routes.error(400,"invalid_request","Setup routes do not accept query data.");
            if("/".equals(r.path) || "/assets/setup.js".equals(r.path) || "/assets/setup.css".equals(r.path)){
                if(!"GET".equals(r.method))return Routes.method("GET");
                Routes.Response res=assets.get(r.path);
                if(res==null)return notFound();
                res.headers.put("Content-Security-Policy","default-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
                return res;
            }
            if(!"/setup/session".equals(r.path) && !"/setup/password".equals(r.path))return notFound();
            if(!origin.equals(caller))return Routes.error(403,"origin_required","Setup requires the exact local Origin.");
            if("/setup/session".equals(r.path)){
                if("DELETE".equals(r.method)){
                    if(sessionMatches(r))cancel();
                    Routes.Response reply=new Routes.Response(204,null,new byte[0]);expireCookie(reply);return reply;
                }
                if(!"POST".equals(r.method))return Routes.method("POST, DELETE");
                return signIn(r);
            }
            if(!"PUT".equals(r.method))return Routes.method("PUT");
            return rotate(r);
        }
        private Routes.Response signIn(Routes.Request r)throws Routes.Failure,IOException{
            long now=System.nanoTime()/1_000_000L;
            if(now<retryAfter){
                Routes.Response reply=Routes.error(429,"setup_throttled","Retry local setup shortly.");
                reply.headers.put("Retry-After","1");return reply;
            }
            JsonObject payload=Routes.readObject(r,4096);
            if(payload.size()!=2 || !payload.has("username") || !payload.has("password"))
                return Routes.error(400,"invalid_request","Expected factory username and password.");
            char[] input=text(payload,"password",128).toCharArray();
            try{
                LocalAdminEnrollment.Permit issued=enrollment.begin(text(payload,"username",64),input);
                if(issued==null){
                    retryAfter=now+1_000;
                    return Routes.error(401,"invalid_credentials","Username or password is incorrect.");
                }
                permit=issued;
                byte[] b=new byte[32];random.nextBytes(b);
                StringBuilder hex=new StringBuilder(64);
                for(byte value:b){hex.append(Character.forDigit((value >> 4)&15,16));hex.append(Character.forDigit(value&15,16));}
                session=hex.toString();
                Routes.Response reply=Routes.json(200,Collections.singletonMap("authenticated",true));
                reply.headers.put("Set-Cookie",COOKIE+"="+session+"; Max-Age=300"+COOKIE_SUFFIX);
                return reply;
            } finally {Arrays.fill(input,'\0');}
        }
        private Routes.Response rotate(Routes.Request r)throws Routes.Failure,IOException{
            if(!sessionMatches(r) || !enrollment.active(permit))return Routes.error(401,"setup_session_required","Start local setup again.");
            JsonObject payload=Routes.readObject(r,4096);
            if(payload.size()!=1 || !payload.has("password"))
                return Routes.error(400,"invalid_request","Expected the new password.");
            char[] pw=text(payload,"password",128).toCharArray();
            try {
                enrollment.finish(permit,pw,commit);
            } catch(IllegalArgumentException e){
                return Routes.error(400,"invalid_password","Use a new password of 12 to 128 characters without controls.");
            } catch(GeneralSecurityException e){
                return Routes.error(503,"auth_unavailable","Password setup is unavailable.");
            } catch(IOException | IllegalStateException e){
                if(enrollment.status()==LocalAdminEnrollment.Status.LOCKED) {
                    cancel();
                    Routes.Response reply=Routes.error(503,"setup_save_failed","Administrator settings were not confirmed saved.");
                    expireCookie(reply);closingResponse=reply;return reply;
                }
                return Routes.error(401,"setup_session_required","Start local setup again.");
            } finally {Arrays.fill(pw,'\0');}
            cancel();
            Routes.Response reply=Routes.json(200,Collections.singletonMap("setupComplete",true));
            expireCookie(reply);commitSucceeded=true;closingResponse=reply;return reply;
        }
        private static String text(JsonObject payload,String key,int max)throws Routes.Failure{
            JsonElement e=payload.get(key);
            if(e==null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString())
                throw new Routes.Failure(400,"invalid_request","Setup fields must be strings.");
            String v=e.getAsString();
            return v.length()>max?"":v;
        }
        private boolean sessionMatches(Routes.Request r){
            String cookies=r.header("Cookie");
            if(cookies==null || cookies.length()>4096 || session==null)return false;
            for(String p:cookies.split(";")){
                String pair=p.trim();
                if(pair.startsWith(COOKIE+"=")){
                    String value=pair.substring(COOKIE.length()+1);
                    return value.matches("[0-9a-f]{64}") &&
                        MessageDigest.isEqual(session.getBytes(StandardCharsets.US_ASCII),value.getBytes(StandardCharsets.US_ASCII));
                }
            }
            return false;
        }
        synchronized void cancel(){enrollment.cancel(permit);permit=null;session=null;}
        private static Routes.Response notFound(){return Routes.error(404,"not_found","Setup route not found.");}
        private static void expireCookie(Routes.Response reply){reply.headers.put("Set-Cookie",COOKIE+"=; Max-Age=0"+COOKIE_SUFFIX);}
        @Override public void afterResponse(Routes.Response result){
            if(result!=closingResponse || !completed.compareAndSet(false,true))return;
            LanHttpServer opened=attached;
            if(opened!=null)opened.close();
            if(commitSucceeded)onClosedAfterCommit.run();
        }
    }
}

