package androidmediaplayer.playlist;
import java.io.*;
import java.util.*;

public final class SeedFixture{
    public static void main(String[]args)throws Exception{
        File known=new File(args[0]), target=new File(args[1]);
        if(!known.isFile()||known.length()>2*1024*1024||target.exists())throw new IOException("Synthetic fixture/new target required");
        MediaPlaylistStore store=new MediaPlaylistStore(target,4L*1024*1024,16L*1024*1024);
        try(InputStream in=new FileInputStream(known)){
            MediaPlaylistStore.MediaRecord r=store.importMedia(in,known.length(),"Synthetic Sync Fixture.mp4",PlaylistPolicy.Media.VIDEO);
            if(!r.sha256.equals("5bc1a5774dc8ff53d45bb1ee0bfcd8bc8f4e16d18ed5d62a810ab9cc00fbb3e8"))
                throw new IOException("Fixture bytes are not authorized");
            // Follower requires matching media in its library, no playlist mutation.
            System.out.println("Synthetic fixture verified: "+r.sha256);
        }
    }
}