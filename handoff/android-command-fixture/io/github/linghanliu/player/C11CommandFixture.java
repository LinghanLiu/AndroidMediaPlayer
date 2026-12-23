package io.github.linghanliu.player;
import android.os.Handler;
import amp.http.Routes;
import androidmediaplayer.playlist.*;
import java.io.*;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.util.*;

public final class C11CommandFixture {
    static int checks;
    static void check(boolean ok,String name){
        if(!ok)throw new AssertionError(name);
        checks++;System.out.println("PASS "+name);
    }
    static long doCommand(V1PlaybackPorts adapter,String action,String entry)throws Exception{
        Constructor<Routes.Command> ctor=Routes.Command.class.getDeclaredConstructor(String.class,String.class,Long.class,Integer.class,String.class,Long.class);
        ctor.setAccessible(true);
        long id=adapter.submit(ctor.newInstance(action,entry,null,null,null,null));
        Handler.drain();
        check("completed".equals(adapter.commandResult(id).get("status").getAsString()),"explicit "+action+" receipt");
        return id;
    }
    static MediaPlaylistStore.Item loadVideo(MediaPlaylistStore store,String id)throws Exception {
        byte[] test={2,3,4,5};
        return new MediaPlaylistStore.Item(id,store.importMedia(new ByteArrayInputStream(test),test.length,id+".mp4",PlaylistPolicy.Media.VIDEO).mediaId);
    }
    public static void main(String[] args)throws Exception {
        File root=Files.createTempDirectory(new File(args[0]).toPath(),"test-only-store-").toFile();
        MediaPlaylistStore store=new MediaPlaylistStore(root,1024*1024,32*1024*1024);
        AndroidStillImageValidator fixtureImage=new AndroidStillImageValidator();
        File png=new File(args[1]);
        MediaPlaylistStore.Item A;
        try(InputStream in=new FileInputStream(png)){
            A=new MediaPlaylistStore.Item("A",store.importImage(in,png.length(),"synthetic-A.png",fixtureImage).mediaId);
        }
        MediaPlaylistStore.Item B=loadVideo(store,"B"), C=loadVideo(store,"C");
        store.savePlaylist(store.readPlaylist().playlistVersion,Arrays.asList(A,B,C));
        DevicePlayerSettingsStore settings=new DevicePlayerSettingsStore(store);
        settings.save(settings.read().settingsVersion,PlaylistPolicy.Mode.ON_DEMAND,Collections.emptyMap(),4200);
        PlaybackController engine=new PlaybackController();
        V1PlaybackPorts adapter=new V1PlaybackPorts(store,engine,new V1SurfacePreview(),fixtureImage);
        doCommand(adapter,"play","A");
        check(engine.getState().durationMs==4200 && "image".equals(adapter.state().mediaKind),"onDemand still receives real global dwell setting before simulated engine callback");
        engine.realCompletion();Handler.drain();
        check(engine.stopCalls==1 && engine.starts==1 && adapter.state().status.equals("stopped") &&
                adapter.state().durationMs==0 && adapter.state().positionMs==0 && adapter.previewFrame()==null,
                "onDemand image callback stops/resets instead of advancing");
        doCommand(adapter,"next",null);
        check("B".equals(adapter.state().entryId) && engine.getState().requestedLoop==PlaybackController.LoopMode.NONE,
                "explicit next selects video but does not set native loop in onDemand");
        long retiredVideo=engine.getState().playId;
        engine.realCompletion();Handler.drain();
        check(engine.stopCalls==2 && "B".equals(adapter.state().entryId) && engine.starts==2 &&
                "stopped".equals(adapter.state().status),"onDemand video callback stops without replay or next");
        doCommand(adapter,"previous",null);
        check("A".equals(adapter.state().entryId),"explicit previous still honors history");
        engine.lateCompletion(retiredVideo);Handler.drain();
        check(engine.stopCalls==2 && "playing".equals(adapter.state().status),"late previous completion cannot stop live current");
        store.savePlaylist(store.readPlaylist().playlistVersion,Arrays.asList(B,C));
        boolean leaseActive=false;
        try {store.deleteMedia(A.mediaId);}
        catch(MediaPlaylistStore.MediaInUseException e){leaseActive=e.active;}
        check(leaseActive,"removed but still playing image holds actual store lease");
        engine.realCompletion();Handler.drain();
        check(engine.stopCalls==3 && "stopped".equals(adapter.state().status),"removed current onDemand still completes to stop");
        store.deleteMedia(A.mediaId);
        check(store.media().stream().noneMatch(x->x.mediaId.equals(A.mediaId)),"shared stop released held image so synthetic payload can be removed");
        settings.save(settings.read().settingsVersion,PlaylistPolicy.Mode.LIST,Collections.emptyMap());
        doCommand(adapter,"play","B");
        engine.realCompletion();Handler.drain();
        check(engine.stopCalls==3 && "C".equals(adapter.state().entryId),"ordinary list still selects successor from native completion");
        settings.save(settings.read().settingsVersion,PlaylistPolicy.Mode.SINGLE,Collections.emptyMap());
        adapter.configurationChanged();Handler.drain();
        check(engine.getState().requestedLoop==PlaybackController.LoopMode.CONTINUOUS,"ordinary single still passes continuous native request");
        settings.save(settings.read().settingsVersion,PlaylistPolicy.Mode.RETURN_FIRST,Collections.emptyMap());
        adapter.configurationChanged();Handler.drain();
        engine.realCompletion();Handler.drain();
        check("B".equals(adapter.state().entryId) && engine.getState().requestedLoop==PlaybackController.LoopMode.CONTINUOUS,
                "returnFirst behavior/continuous first unchanged");
        doCommand(adapter,"stop",null);
        check(engine.stopCalls==4 && "stopped".equals(adapter.state().status),"explicit stop still uses same release");
        adapter.close();
        check(Files.isDirectory(root.toPath()),"test-only store isolated");
        System.out.println("C11 Android adapter JVM " +checks+"/"+checks+" (real store/adapter; engine and Android draw/EOF are test doubles)");
    }
}