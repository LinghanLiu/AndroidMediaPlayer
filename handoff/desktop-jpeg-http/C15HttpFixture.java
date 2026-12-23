
package amp.http;
import androidmediaplayer.playlist.ImagePayload;
import androidmediaplayer.playlist.MediaPlaylistStore;
import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.Collections;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.net.ServerSocketFactory;

/** Desktop-only exact portable API with safe real workstation image decoder; Android decoder is not substituted in the APK. */
public final class C15HttpFixture {
    static int decodes=0;
    public static void main(String[] args) throws Exception {
        File storeDir=new File(args[0]);
        int port=Integer.parseInt(args[1]);
        Path assets=Paths.get(args[2]);
        MediaPlaylistStore store=new MediaPlaylistStore(storeDir,100L*1024*1024,400L*1024*1024);
        ImagePayload.Validator decoder=(file,format)->{
            if(format==ImagePayload.Format.PNG || format==ImagePayload.Format.JPEG){
                try(ImageInputStream input=ImageIO.createImageInputStream(file)){
                    java.util.Iterator<ImageReader> readers=ImageIO.getImageReaders(input);
                    if(!readers.hasNext())throw new IOException("Invalid test image");
                    ImageReader reader=readers.next();
                    try {
                        reader.setInput(input,true,true);
                        ImagePayload.Dimensions dims=new ImagePayload.Dimensions(reader.getWidth(0),reader.getHeight(0));
                        javax.imageio.ImageReadParam p=reader.getDefaultReadParam();
                        p.setSourceSubsampling(4,4,0,0);
                        BufferedImage image=reader.read(0,p);
                        if(image==null) throw new IOException("Invalid test image");
                        image.flush();decodes++;
                        return dims;
                    } finally {reader.dispose();}
                }
            }
            throw new IOException("Invalid image format");
        };
        StorePlayerPorts.Player player=new StorePlayerPorts.Player() {
            public Routes.State state(){return new Routes.State("idle",null,0,0,100,"list",0,0,false);}
            public long submit(Routes.Command command){throw new AssertionError("Test must not invoke playback");}
            public JsonObject commandResult(long id){return null;}
        };
        StorePlayerPorts.Assets staticFiles=path->{
            String name="/".equals(path)?"index.html":"/playlist".equals(path)?"playlist.html":
                       path.startsWith("/assets/")?path.substring("/assets/".length()):"";
            if(!name.matches("(?:index|playlist)\\.html|control\\.(?:js|css)"))return null;
            try {
                String type=name.endsWith(".html")?"text/html":name.endsWith(".css")?"text/css":"application/javascript";
                return new Routes.Response(200,type+"; charset=utf-8",Files.readAllBytes(assets.resolve(name)));
            } catch(IOException e){throw new IllegalStateException("Missing fixture asset");}
        };
        String local="127.0.0.1", origin="http://"+local+":"+port;
        Routes.Config config=new Routes.Config(Collections.singleton(origin),local::equals,PasswordAccount.localFactoryAccount(),
                100L*1024*1024,1,60_000L,local);
        try(LanHttpServer server=new LanHttpServer(new Routes(new StorePlayerPorts(store,player,staticFiles,decoder),config),
                InetAddress.getByName(local),port,2,5000,20000,ServerSocketFactory.getDefault())){
            System.out.println("READY");
            System.in.read();
        }
        System.out.println("JVM real sampled pixel decodes: "+decodes);
    }
}
