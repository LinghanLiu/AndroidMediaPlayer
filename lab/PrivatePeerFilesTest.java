import amp.videosync.PrivatePeerFiles;
import java.io.*;
import java.nio.file.*;
import java.util.Arrays;

public final class PrivatePeerFilesTest {
    private static int checks;
    public static void main(String[] args)throws Exception{
        Path root=Paths.get(args[0]);
        Path file=Files.createDirectory(root.resolve("sync-peer")).resolve("profile.properties");
        byte[] profile=("enabled=true\r\nlabLoopback=true\r\nrole=follower\r\nlocal=127.0.0.1\r\npeer=127.0.0.1\r\nport=18764\r\n"+
                        "serverIdentity=127.0.0.1\r\npeerSha256="+String.join("",java.util.Collections.nCopies(64,"a"))).getBytes("US-ASCII");
        Files.write(file,profile);
        File canonical=PrivatePeerFiles.directory(root.toFile());
        File dot=PrivatePeerFiles.directory(root.resolve(".").toFile());
        yes(canonical.equals(dot),"trusted app-files alias canonicalized");
        yes(Arrays.equals(profile,PrivatePeerFiles.read(canonical,"profile.properties",4096)),"exact profile payload");
        yes(Arrays.equals(profile,PrivatePeerFiles.read(dot,"profile.properties",4096)),"same exact bytes when base starts with alias");
        reject(IllegalArgumentException.class,()->PrivatePeerFiles.read(dot,"../../outside",4096));
        reject(IllegalArgumentException.class,()->PrivatePeerFiles.read(dot,"X:\\private",4096));
        reject(IllegalArgumentException.class,()->PrivatePeerFiles.read(dot,"/tmp/key",4096));
        reject(IOException.class,()->PrivatePeerFiles.read(dot,"profile.properties",32));
        Files.move(file,file.resolveSibling("old.profile"));
        Files.createDirectory(file);
        reject(IOException.class,()->PrivatePeerFiles.read(dot,"profile.properties",4096));
        if(args.length>1)reject(IOException.class,()->PrivatePeerFiles.directory(Paths.get(args[1]).toFile()));
        System.out.println("PrivatePeerFiles: "+checks+" checks passed (alias/exact bytes/bounds/replacement + optional junction escape).");
    }
    private interface Call{void run()throws Exception;}
    private static void reject(Class<? extends Exception> type,Call call)throws Exception{
        try{call.run();}catch(Exception e){if(!type.isInstance(e))throw e;checks++;return;}
        throw new AssertionError("Expected "+type);
    }
    private static void yes(boolean value,String message){if(!value)throw new AssertionError(message);checks++;}
}