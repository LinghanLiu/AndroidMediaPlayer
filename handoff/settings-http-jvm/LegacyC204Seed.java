import androidmediaplayer.playlist.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
public class LegacyC204Seed {
 public static void main(String[] args) throws Exception {
   MediaPlaylistStore store=new MediaPlaylistStore(new File(args[0]),1024*1024,8*1024*1024);
   DevicePlayerSettingsStore settings=new DevicePlayerSettingsStore(store);
   settings.save(settings.read().settingsVersion,PlaylistPolicy.Mode.RETURN_FIRST,Map.of(),4321,DevicePlayerSettingsStore.DisplayMode.WINDOW);
   System.out.println("Legacy C20.4 fixture revision="+settings.read().settingsVersion);
 }
}
