package amp.http;

import com.google.gson.*;
import amp.videosync.GroupBarrier;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.ServerSocketFactory;

public final class SyncHttpFixture {
    private static final String PEER="127.0.0.1";
    private static String origin, cookie;
    private static int checks;
    private static final class Fake implements SyncControlPorts {
        volatile Snapshot current = new Snapshot(Phase.UNPAIRED,Role.LEADER,false,false,false,false,false);
        volatile Outcome result=Outcome.UNPAIRED;
        volatile Action last;
        volatile int calls;
        public Snapshot snapshot(){return current;}
        public Outcome submit(Action a){last=a;calls++;return result;}
    }
    private static final class Reply {
        int status; String body, setCookie, cache, allow;
        JsonObject json(){return JsonParser.parseString(body).getAsJsonObject();}
    }
    private static Reply request(String method,String url,boolean auth,String source,String content,String body) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL(origin+url).openConnection(Proxy.NO_PROXY);
        try {
            c.setRequestMethod(method);c.setConnectTimeout(3000);c.setReadTimeout(5000);
            if(auth)c.setRequestProperty("Cookie",cookie);
            if(source!=null)c.setRequestProperty("Origin",source);
            if(content!=null)c.setRequestProperty("Content-Type",content);
            if(body!=null){
                byte[] b=body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                try(OutputStream o=c.getOutputStream()){o.write(b);}
            }
            Reply r=new Reply();r.status=c.getResponseCode();
            r.setCookie=c.getHeaderField("Set-Cookie");r.cache=c.getHeaderField("Cache-Control");
            r.allow=c.getHeaderField("Allow");
            InputStream stream=r.status>=400?c.getErrorStream():c.getInputStream();
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(stream!=null)try(InputStream in=stream){byte[] b=new byte[1024];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
            r.body=new String(out.toByteArray(),StandardCharsets.UTF_8);
            return r;
        } finally {c.disconnect();}
    }
    static void check(boolean yes,String label){if(!yes)throw new AssertionError(label);checks++;}
    private static Reply get(boolean auth)throws Exception{return request("GET","/api/v1/sync",auth,null,null,null);}
    private static Reply post(String b)throws Exception{return request("POST","/api/v1/sync",true,origin,"application/json",b);}
    private static boolean error(Reply r,int status,String code){return r.status==status&&code.equals(r.json().getAsJsonObject("error").get("code").getAsString());}
    private static void use(Fake f,PasswordAccount account,String login)throws Exception{
        InetAddress ip=InetAddress.getByName(PEER);int port;
        try(ServerSocket reserved=new ServerSocket(0,1,ip)){port=reserved.getLocalPort();}
        origin="http://"+PEER+":"+port;
        Routes.Config cfg=new Routes.Config(Collections.singleton(origin),PEER::equals,account,1000000,1,60000,PEER);
        Routes.Ports unused=(Routes.Ports)java.lang.reflect.Proxy.newProxyInstance(Routes.Ports.class.getClassLoader(),new Class<?>[]{Routes.Ports.class},(obj,method,args)->{throw new AssertionError("Unexpected player call: "+method.getName());});
        Routes routes=f==null?new Routes(unused,cfg):new Routes(unused,cfg,f);
        try(LanHttpServer srv=new LanHttpServer(routes,ip,port,4,1500,8000,ServerSocketFactory.getDefault())){
            Reply r=get(false);check(error(r,401,"unauthorized"),"anonymous GET");
            r=request("POST","/api/v1/sync",false,origin,"application/json","{\"action\":\"start\"}");check(error(r,401,"unauthorized"),"anonymous POST");
            r=request("POST","/api/v1/session",false,origin,"application/json",login);
            check(r.status==200&&r.json().get("authenticated").getAsBoolean(),"fixture authenticated");
            cookie=r.setCookie.split(";",2)[0];
            r=get(true);check(r.status==200&&"no-store".equals(r.cache),"private no store");
            check(r.json().keySet().equals(new HashSet<>(Arrays.asList("enabled","phase","role","peerConfigured","peerConnected","clockReady","prepared","sessionActive"))),"exact public fields");
            if(f==null){
                check("disabled".equals(r.json().get("phase").getAsString())&&!r.json().get("enabled").getAsBoolean(),"default closed");
                check(error(post("{\"action\":\"start\"}"),503,"sync_disabled"),"disabled cannot start");
                return;
            }
            check("unpaired".equals(r.json().get("phase").getAsString())&&!r.json().get("peerConfigured").getAsBoolean(),"unpaired snapshot");
            for(String source:new String[]{null,"http://127.0.0.1:1"}){
                r=request("POST","/api/v1/sync",true,source,"application/json","{\"action\":\"start\"}");
                check(r.status==403,"must have exact origin");
            }
            r=request("PUT","/api/v1/sync",true,origin,"application/json","{}");
            check(r.status==405&&"GET, POST".equals(r.allow),"method allowlist");
            r=request("POST","/api/v1/sync",true,origin,"text/plain","{\"action\":\"start\"}");
            check(error(r,415,"content_type"),"JSON only");
            r=request("GET","/api/v1/sync?url=fixture",true,null,null,null);
            check(r.status==400,"no query");
            for(String b:new String[]{"{\"action\":\"start\",\"url\":\"fixture\"}","{\"action\":\"restart\"}","{\"action\":\"start\",\"action\":\"stop\"}"})
                check(error(post(b),400,"invalid_request"),"only one valid action");
            check(error(post("{\"action\":\""+String.join("",Collections.nCopies(140,"a"))+"\"}"),413,"body_too_large"),"bounded body");
            check(f.calls==0,"bad requests never reach controller");
            check(error(post("{\"action\":\"start\"}"),409,"sync_unpaired"),"unpaired rejected");
            Map<SyncControlPorts.Outcome,String> codes = new EnumMap<>(SyncControlPorts.Outcome.class);
            codes.put(SyncControlPorts.Outcome.ROLE_DENIED,"sync_role");
            codes.put(SyncControlPorts.Outcome.NOT_READY,"sync_not_ready");
            codes.put(SyncControlPorts.Outcome.BUSY,"sync_busy");
            codes.put(SyncControlPorts.Outcome.NO_SELECTED_MEDIA,"sync_no_selected_media");
            codes.put(SyncControlPorts.Outcome.UNSUPPORTED_MEDIA,"sync_unsupported_media");
            for(Map.Entry<SyncControlPorts.Outcome,String> e:codes.entrySet()){
                f.result=e.getKey();check(error(post("{\"action\":\"start\"}"),409,e.getValue()),e.getValue());
            }
            f.current=new SyncControlPorts.Snapshot(SyncControlPorts.Phase.READY,SyncControlPorts.Role.LEADER,true,true,true,true,false);
            f.result=SyncControlPorts.Outcome.ACCEPTED;
            r=get(true);check("ready".equals(r.json().get("phase").getAsString())&&r.json().get("clockReady").getAsBoolean(),"ready snapshot");
            r=post("{\"action\":\"start\"}");check(r.status==202&&r.json().get("accepted").getAsBoolean()&&f.last==SyncControlPorts.Action.START,"enqueued");
            check(!get(true).json().get("sessionActive").getAsBoolean(),"202 does not assert playback");
            r=post("{\"action\":\"stop\"}");check(r.status==202&&f.last==SyncControlPorts.Action.STOP,"stop action");
        }
    }

    private static final class TwinBarrierEngine implements PairedSyncControl.PeerEngine {
        final GroupBarrier leader=new GroupBarrier(), follower=new GroupBarrier();
        final String sha=String.join("",Collections.nCopies(64,"a"));
        volatile PairedSyncControl.Selection selected;
        volatile PairedSyncControl.Completion oldCompletion;
        volatile int starts, stops, nativeStarts;
        private long epoch=7;
        private static final long NOW=1_000_000_000L, DEADLINE=NOW+700_000_000L;
        TwinBarrierEngine(){leader.link(epoch);follower.link(epoch);}
        @Override public SyncControlPorts.Snapshot read(){
            SyncControlPorts.Phase phase;
            switch(leader.phase()){
                case LINKED: phase=SyncControlPorts.Phase.READY;break;
                case PREPARING: phase=SyncControlPorts.Phase.PREPARING;break;
                case COMMITTED: phase=SyncControlPorts.Phase.SCHEDULED;break;
                case PLAYING: phase=SyncControlPorts.Phase.PLAYING;break;
                default: phase=SyncControlPorts.Phase.LINKING;
            }
            return new SyncControlPorts.Snapshot(phase,SyncControlPorts.Role.LEADER,true,true,true,
                    phase==SyncControlPorts.Phase.SCHEDULED||phase==SyncControlPorts.Phase.PLAYING,
                    phase==SyncControlPorts.Phase.PLAYING);
        }
        @Override public PairedSyncControl.Selection selectedVideo(){return selected;}
        @Override public void start(PairedSyncControl.Selection item,long gen,PairedSyncControl.Completion op){
            if(!op.isCurrent())return;
            // Fake paired transport delivers policy messages synchronously; both state machines are production code.
            for(GroupBarrier box:Arrays.asList(leader,follower)){
                if(!box.prepare(epoch,1,item.sha256,0)||!box.readiness(epoch,1,item.sha256,0,true,true,true)||
                   !box.arm(epoch,2,1,NOW,DEADLINE)||!box.peerArmed(epoch,2)||!box.commit(epoch,2,1,NOW)){
                    op.finish(false);return;
                }
            }
            oldCompletion=op;starts++;
        }
        void tick() {
            PairedSyncControl.Completion c=oldCompletion;
            if(c==null||!c.isCurrent())return;
            long t=DEADLINE-130_000_000L;
            if(!leader.pulse(epoch,3,1,NOW+200_000_000L)||!follower.pulse(epoch,3,1,NOW+200_000_000L)||!leader.pulse(epoch,4,1,t)||!follower.pulse(epoch,4,1,t)){
                c.finish(false);return;
            }
            if(leader.tick(DEADLINE)==GroupBarrier.Action.START_NATIVE)nativeStarts++;
            if(follower.tick(DEADLINE)==GroupBarrier.Action.START_NATIVE)nativeStarts++;
            c.finish(nativeStarts==2);
        }
        @Override public void stop(long generation,PairedSyncControl.Completion op){
            leader.disconnect(epoch);follower.disconnect(epoch);
            epoch++;leader.link(epoch);follower.link(epoch);
            op.finish(true);stops++;
        }
    }
    private interface Condition { boolean ready() throws Exception; }
    private static void await(Condition f,String label)throws Exception{
        for(int i=0;i<150;i++){if(f.ready())return;Thread.sleep(15);}
        throw new AssertionError("Waiting for "+label);
    }
    private static void productionProjection(PasswordAccount account,String login)throws Exception{
        InetAddress ip=InetAddress.getByName(PEER);int port;
        try(ServerSocket reserved=new ServerSocket(0,1,ip)){port=reserved.getLocalPort();}
        origin="http://"+PEER+":"+port;
        Routes.Config cfg=new Routes.Config(Collections.singleton(origin),PEER::equals,account,1000000,1,60000,PEER);
        Routes.Ports unused=(Routes.Ports)java.lang.reflect.Proxy.newProxyInstance(Routes.Ports.class.getClassLoader(),new Class<?>[]{Routes.Ports.class},(obj,method,args)->{throw new AssertionError("Unexpected standalone player call.");});
        TwinBarrierEngine engine=new TwinBarrierEngine();
        try(PairedSyncControl control=new PairedSyncControl(engine);
            LanHttpServer srv=new LanHttpServer(new Routes(unused,cfg,control),ip,port,4,1500,8000,ServerSocketFactory.getDefault())){
            Reply r=request("POST","/api/v1/session",false,origin,"application/json",login);
            check(r.status==200&&r.json().get("authenticated").getAsBoolean(),"projection actual login");
            cookie=r.setCookie.split(";",2)[0];
            String start="{\"action\":\"start\"}",stop="{\"action\":\"stop\"}";
            check(error(post(start),409,"sync_no_selected_media"),"no fallback to first item");
            engine.selected=new PairedSyncControl.Selection("explicit-id",null,false);
            check(error(post(start),409,"sync_unsupported_media"),"image not sent to group");
            engine.selected=new PairedSyncControl.Selection("explicit-id",engine.sha,true);
            check(post(start).status==202,"verified item asynchronously submitted");
            await(()->engine.starts==1,"paired barriers armed and committed");
            r=get(true);check("scheduled".equals(r.json().get("phase").getAsString())&&!r.json().get("sessionActive").getAsBoolean(),"ready isn't playback");
            check(!r.body.contains(engine.sha)&&!r.body.contains("explicit-id"),"internal identity not exposed");
            check(error(post(start),409,"sync_busy"),"no duplicate start while pending");
            PairedSyncControl.Completion canceled=engine.oldCompletion;
            check(post(stop).status==202,"authorized stop");
            check(!canceled.isCurrent()&&!canceled.runIfCurrent(()->{throw new AssertionError("stale actuation");}),"STOP invalidates pending generation");
            await(()->engine.stops==1,"stop serialized");
            engine.tick();canceled.finish(true);
            check(engine.nativeStarts==0,"even late callback cannot start invalid generation");
            check(post(start).status==202,"explicit restart");
            await(()->engine.starts==2,"second paired barrier");
            engine.tick();
            r=get(true);check(engine.nativeStarts==2&&"playing".equals(r.json().get("phase").getAsString())&&r.json().get("sessionActive").getAsBoolean(),"both production barriers act at the deadline in the fixture");
            check(post(stop).status==202,"explicit stop of active group");
            await(()->engine.stops==2,"paired stop");
            check(!get(true).json().get("sessionActive").getAsBoolean(),"stopped snapshot");
        }
    }

    public static void main(String[] args)throws Exception{
        String pass="Offline-fixture-"+UUID.randomUUID();
        PasswordAccount account=PasswordAccount.fromEncoded("fixture",PasswordAccount.newRecord(pass.toCharArray()));
        String login="{\"username\":\"fixture\",\"password\":\""+pass+"\"}";
        use(null,account,login);use(new Fake(),account,login);productionProjection(account,login);
        System.out.println("PASS "+checks+" authenticated sync management HTTP checks (real loopback; paired production barriers, simulated transport and player callbacks)");
    }
}

