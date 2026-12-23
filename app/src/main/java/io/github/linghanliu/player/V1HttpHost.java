package io.github.linghanliu.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidmediaplayer.playlist.MediaPlaylistStore;
import amp.http.LanHttpServer;
import amp.http.Routes;
import amp.http.StorePlayerPorts;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ServerSocketFactory;

/** Activity-scoped LAN host. Always disabled until provisioned by a local operator. */
final class V1HttpHost implements AutoCloseable {
    interface Feedback { void report(String message); }

    private final Context context;
    private final PlaybackController playback;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService background=Executors.newSingleThreadExecutor();
    private volatile boolean closed;
    private LanHttpServer server;
    private volatile V1PlaybackPorts playerPorts;

    V1HttpHost(Context context,PlaybackController playback) {
        this.context=context.getApplicationContext(); this.playback=playback;
    }

    void operatorStop() {
        V1PlaybackPorts p=playerPorts;
        if(p==null) playback.stop(); else p.operatorStop();
    }

    void operatorOpen(String uri,PlaybackController.LoopMode loop) {
        V1PlaybackPorts p=playerPorts;
        if(p==null) playback.play(uri,loop); else p.operatorOpen(uri,loop);
    }

    void restore(Feedback feedback) {
        if(closed) return;
        background.execute(() -> {
            if(closed) return;
            try {
                V1LanConfig v=V1LanConfig.saved(context);
                if(v!=null) boot(v,false,feedback);
            } catch(IOException | IllegalArgumentException | SecurityException e) {
                report(feedback,"LAN control is not running. Check the assigned private IP in setup.");
            }
        });
    }

    void start(String binding,String peer,String token,Feedback feedback) {
        if(closed) return;
        background.execute(() -> {
            if(closed) return;
            try { boot(V1LanConfig.create(binding,peer,token),true,feedback); }
            catch(IllegalArgumentException e) { report(feedback,e.getMessage()); }
            catch(IOException | SecurityException e) {
                report(feedback,"LAN control did not start. Check the device IP, port 8080 and local storage.");
            }
        });
    }

    void disable(Feedback feedback) {
        if(closed) return;
        background.execute(() -> {
            V1LanConfig.disable(context);
            closeServer();
            report(feedback,"LAN control is off.");
        });
    }

    private void boot(V1LanConfig v,boolean save,Feedback feedback) throws IOException {
        if(closed) return;
        if(playerPorts==null) {
            MediaPlaylistStore store=new MediaPlaylistStore(new File(context.getFilesDir(),"amp-v1-store"),
                    V1LanConfig.MAX_UPLOAD_BYTES,V1LanConfig.STORAGE_QUOTA_BYTES);
            playerPorts=new V1PlaybackPorts(store,playback);
            ports=new StorePlayerPorts(store,playerPorts,this::asset);
        }
        String permitted=v.peer.getHostAddress();
        Routes.Config configuration=new Routes.Config(Collections.singleton(v.origin),
                peer -> permitted.equals(peer),v.token,V1LanConfig.MAX_UPLOAD_BYTES,1,8L*60*60*1000);
        closeServer();
        server=new LanHttpServer(new Routes(new NotifyingPorts(ports,playerPorts),configuration),
                v.binding,V1LanConfig.PORT,4,10_000,300_000,ServerSocketFactory.getDefault());
        if(closed) { closeServer(); return; }
        if(save) v.saveEnabled(context);
        report(feedback,"LAN control: " + v.origin + " · permitted " + permitted);
    }

    private StorePlayerPorts ports;

    private Routes.Response asset(String path) {
        final String file,mime;
        switch(path) {
            case "/": file="index.html"; mime="text/html; charset=UTF-8"; break;
            case "/playlist": file="playlist.html"; mime="text/html; charset=UTF-8"; break;
            case "/assets/control.js": file="control.js"; mime="text/javascript; charset=UTF-8"; break;
            case "/assets/control.css": file="control.css"; mime="text/css; charset=UTF-8"; break;
            default: return null;
        }
        try(InputStream in=context.getAssets().open(file); ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[8192];
            for(int n; (n=in.read(buffer))!=-1;) {
                if(out.size()+n>262_144) return null;
                out.write(buffer,0,n);
            }
            return new Routes.Response(200,mime,out.toByteArray());
        } catch(IOException e) { return null; }
    }

    private void report(Feedback feedback,String message) {
        main.post(() -> { if(!closed) feedback.report(message); });
    }

    private void closeServer() {
        if(server!=null) { server.close(); server=null; }
    }

    @Override public void close() {
        closed=true;
        background.execute(() -> {
            closeServer();
            if(playerPorts!=null) { playerPorts.close(); playerPorts=null; }
            ports=null;
        });
        background.shutdown();
    }

    private static final class NotifyingPorts implements Routes.Ports {
        private final StorePlayerPorts d;
        private final V1PlaybackPorts player;
        NotifyingPorts(StorePlayerPorts d,V1PlaybackPorts player) { this.d=d; this.player=player; }
        @Override public Routes.State state() throws Routes.Failure { return d.state(); }
        @Override public List<Routes.Media> media() throws Routes.Failure { return d.media(); }
        @Override public Routes.Media upload(String name,long size,InputStream body)
                throws IOException,Routes.Failure { return d.upload(name,size,body); }
        @Override public Routes.Playlist playlist() throws Routes.Failure { return d.playlist(); }
        @Override public Routes.Playlist replacePlaylist(long revision,List<Routes.Entry> entries,String mode,
                                                         Map<String,String> customNext) throws Routes.Failure {
            Routes.Playlist saved=d.replacePlaylist(revision,entries,mode,customNext);
            player.playlistChanged();
            return saved;
        }
        @Override public long submit(Routes.Command command) throws Routes.Failure { return d.submit(command); }
        @Override public JsonObject commandResult(long id) throws Routes.Failure { return d.commandResult(id); }
        @Override public Routes.Response asset(String path) { return d.asset(path); }
    }
}

