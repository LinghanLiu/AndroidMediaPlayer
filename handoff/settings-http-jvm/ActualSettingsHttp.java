import amp.http.*;
import androidmediaplayer.playlist.*;
import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import javax.net.ServerSocketFactory;
public class ActualSettingsHttp {
 static final HttpClient cli=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
 static String origin,cookie,etag;
 static void ok(boolean b,String label){if(!b)throw new AssertionError(label);System.out.println("PASS "+label);}
 static HttpResponse<String> req(String method,String endpoint,String body,String match) throws Exception {
  HttpRequest.Builder r=HttpRequest.newBuilder(URI.create(origin+endpoint)).header("Origin",origin).timeout(java.time.Duration.ofSeconds(8));
  if(cookie!=null)r.header("Cookie",cookie);if(match!=null)r.header("If-Match",match);
  if(body!=null)r.header("Content-Type","application/json");
  return cli.send(r.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
 }
 static String path="/api/v1/player-settings";
 static JsonObject decode(HttpResponse<String> r){return JsonParser.parseString(r.body()).getAsJsonObject();}
 static JsonObject get()throws Exception {
  HttpResponse<String> r=req("GET",path,null,null);
  if(r.statusCode()!=200)throw new IllegalStateException("GET failed: "+r.statusCode()+" "+r.body());
  etag=r.headers().firstValue("etag").orElseThrow();return decode(r);
 }
 static String data(String x) {return "{\"repeatMode\":\"returnFirst\",\"customNext\":{}"+x+"}";}
 static void set(int n) throws Exception {
   String before=etag;
   HttpResponse<String> r=req("PUT",path,data(",\"transitionDurationMs\":"+n),before);
   ok(r.statusCode()==200 && decode(r).get("transitionDurationMs").getAsInt()==n && !r.headers().firstValue("etag").orElseThrow().equals(before),"actual HTTP saves/revisions "+n);
   JsonObject j=get();
   ok(j.get("transitionDurationMs").getAsInt()==n && j.get("imageDurationMs").getAsInt()==4321 &&
      j.get("displayMode").getAsString().equals("window") && j.get("repeatMode").getAsString().equals("returnFirst"),"GET reads "+n+" preserving siblings");
 }
 static int port()throws Exception {try(ServerSocket s=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){return s.getLocalPort();}}
 static LanHttpServer start(MediaPlaylistStore s,int port)throws Exception {
   origin="http://127.0.0.1:"+port;cookie=null;
   char[] secret="isolated-c21-fixture".toCharArray();
   PasswordAccount a;
   try {a=PasswordAccount.fromEncoded("fixture",PasswordAccount.newRecord(secret));} finally {Arrays.fill(secret,'\0');}
   StorePlayerPorts.Player player=new StorePlayerPorts.Player(){
     public Routes.State state(){throw new UnsupportedOperationException();}
     public long submit(Routes.Command c){throw new UnsupportedOperationException();}
     public JsonObject commandResult(long id){throw new UnsupportedOperationException();}
   };
   return new LanHttpServer(new Routes(new StorePlayerPorts(s,player,p->null),new Routes.Config(Set.of(origin),"127.0.0.1"::equals,a,1024*1024,1,20000,"127.0.0.1")),
      InetAddress.getByName("127.0.0.1"),port,2,2000,6000,ServerSocketFactory.getDefault());
 }
 static void login()throws Exception{
   var r=req("POST","/api/v1/session","{\"username\":\"fixture\",\"password\":\"isolated-c21-fixture\"}",null);
   if(r.statusCode()!=200)throw new IllegalStateException("fixture login failed "+r.statusCode()+" "+r.body());
   cookie=r.headers().firstValue("set-cookie").orElseThrow().split(";",2)[0];
 }
 public static void main(String[] args)throws Exception {
   File legacy=new File(args[0]);MediaPlaylistStore s=new MediaPlaylistStore(legacy,1024*1024,8*1024*1024);
   long migrated=s.readPlayerSettings().settingsVersion;
   ok(migrated==2 && s.readPlaylist().playlistVersion==0,"actual previous APK schema upgraded settings only");
   try(LanHttpServer server=start(s,port())) {
    ok(req("GET",path,null,null).statusCode()==401,"settings still require real session");
    login();JsonObject j=get();
    ok(j.get("transitionDurationMs").getAsInt()==1000 && j.get("imageDurationMs").getAsInt()==4321 && j.get("displayMode").getAsString().equals("window"),"legacy GET default slow preserving old display and still duration");
    set(0);set(400);
    var older=etag;var r=req("PUT",path,data(",\"imageDurationMs\":4321"),etag);
    ok(r.statusCode()==200 && decode(r).get("transitionDurationMs").getAsInt()==400,"legacy PUT missing duration preserves 400 not default");
    ok(req("PUT",path,data(",\"transitionDurationMs\":0"),older).statusCode()==412,"stale settings CAS still rejected");
    get();var fixed=etag;
    for(String invalid:List.of("null","1","399","401","400.5","\"400\"","true","-1","1001")){
     ok(req("PUT",path,data(",\"transitionDurationMs\":"+invalid),fixed).statusCode()==400,"reject "+invalid);
    }
    ok(get().get("transitionDurationMs").getAsInt()==400&&etag.equals(fixed),"invalid values never mutate revision or setting");
    set(1000);set(400);
   }
   long revision=s.readPlayerSettings().settingsVersion;
   s=new MediaPlaylistStore(legacy,1024*1024,8*1024*1024);
   ok(s.readPlayerSettings().settingsVersion==revision && s.readPlaylist().playlistVersion==0,"reopen does not migrate again or touch queue revision");
   try(LanHttpServer server=start(s,port())) {login();ok(get().get("transitionDurationMs").getAsInt()==400,"fresh HTTP listener after store reopen reads persisted fast");}
   File clean=Files.createTempDirectory(new File(args[1]).toPath(),"clean-settings-").toFile();
   ok(new MediaPlaylistStore(clean,1024*1024,8*1024*1024).readPlayerSettings().transitionDurationMs==1000,"new repository defaults slow");
 }
}
