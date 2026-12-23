package io.github.linghanliu.player;
import android.os.Handler;
import androidmediaplayer.playlist.*;
import amp.http.Routes;
import java.io.*;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.util.*;
final class BridgeFixture {
 static final Constructor<Routes.Command> CT;
 static {try { CT=Routes.Command.class.getDeclaredConstructor(String.class,String.class,Long.class,Integer.class,String.class,Long.class);CT.setAccessible(true); }catch(Exception e){throw new ExceptionInInitializerError(e);} }
 static Routes.Command cmd(String action,String id,String mode,Long revision) throws Exception{return CT.newInstance(action,id,null,null,mode,revision);}
 static int assertions;
 static void check(boolean b,String label){if(!b)throw new AssertionError(label); assertions++;}
 static String status(V1PlaybackPorts api,long n){return api.commandResult(n).get("status").getAsString();}
 static MediaPlaylistStore.Item upload(MediaPlaylistStore s,String id,PlaylistPolicy.Media t) throws Exception{
   byte[] bytes={1,2,3,(byte)id.charAt(0)};
   String name=t==PlaylistPolicy.Media.STILL_IMAGE?id+".png":id+".mp4";
   return new MediaPlaylistStore.Item(id,s.importMedia(new ByteArrayInputStream(bytes),bytes.length,name,t).mediaId);
 }
 public static void main(String[] args) throws Exception {
   File dir=Files.createTempDirectory(new File(args[0]).toPath(),"fixture-media").toFile();
   MediaPlaylistStore s=new MediaPlaylistStore(dir,1024,4096);
   MediaPlaylistStore.Item a=upload(s,"a",PlaylistPolicy.Media.VIDEO), b=upload(s,"b",PlaylistPolicy.Media.VIDEO),
      c=upload(s,"c",PlaylistPolicy.Media.VIDEO), img=upload(s,"img",PlaylistPolicy.Media.STILL_IMAGE);
   List<MediaPlaylistStore.Item> items=Arrays.asList(a,b,c,img);
   long rev=s.savePlaylist(0,items,PlaylistPolicy.Mode.LIST,Collections.emptyMap()).playlistVersion;
   PlaybackController p=new PlaybackController();
   V1PlaybackPorts api=new V1PlaybackPorts(s,p);
   long r1=api.submit(cmd("play","a",null,rev)), r2=api.submit(cmd("play","b",null,rev));
   check("pending".equals(status(api,r2)),"202-style receipt before native callbacks");
   Handler.drain();
   check("failed".equals(status(api,r1)),"superseded play has terminal failure");
   check("completed".equals(status(api,r2))&&"b".equals(api.state().entryId),"new play survives stale accepted event");
   p.eof(); Handler.drain();
   check("c".equals(api.state().entryId),"list natural EOF chooses successor");
   long prev=api.submit(cmd("previous",null,null,null));Handler.drain();
   check("completed".equals(status(api,prev))&&"b".equals(api.state().entryId),"previous commits actual history");
   long stale=api.submit(cmd("play","a",null,rev-1)); Handler.drain();
   check("failed".equals(status(api,stale))&&"b".equals(api.state().entryId),"stale playlist revision does not play");
   long still=api.submit(cmd("play","img",null,rev)); Handler.drain();
   check("failed".equals(status(api,still))&&"b".equals(api.state().entryId),"still is explicitly not playable");
   long mode=api.submit(cmd("mode",null,"single",rev)); Handler.drain();
   check("completed".equals(status(api,mode))&&"single".equals(api.state().mode)&&p.s.effectiveLoop==PlaybackController.LoopMode.STANDARD,
      "single mode configured with truthful standard fallback");
   long revSingle=api.state().playlistRevision;
   s.savePlaylist(revSingle,Arrays.asList(a,c,img),PlaylistPolicy.Mode.SINGLE,Collections.emptyMap());
   api.playlistChanged(); Handler.drain();
   check(p.s.requestedLoop==PlaybackController.LoopMode.NONE&&"b".equals(api.state().entryId),"removed current item loses native repeat but is not interrupted");
   int before=p.plays;
   p.eof(); Handler.drain();
   check(p.plays==before&&"completed".equals(api.state().status),"removed current item EOF does not jump");
   long rev2=api.state().playlistRevision;
   s.savePlaylist(rev2,items,PlaylistPolicy.Mode.CUSTOM,Map.of("a","c","c","a"));
   api.playlistChanged(); Handler.drain();
   long start=api.submit(cmd("play","a",null,null));Handler.drain();
   check("completed".equals(status(api,start)),"custom start");
   p.eof(); Handler.drain();
   check("c".equals(api.state().entryId),"custom EOF uses explicit graph target");
   p.eof(); api.operatorStop(); Handler.drain();
   check("stopped".equals(api.state().status),"operator Stop wins racing natural EOF");
   api.close();
   System.out.println("Bridge assertions passed: "+assertions+" (fake native renderer + real store and compiled V1PlaybackPorts)");
 }
}

