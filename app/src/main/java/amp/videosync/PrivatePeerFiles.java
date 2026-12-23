package amp.videosync;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/** Canonical app base; exact direct child, never follows configuration file/directory links. */
public final class PrivatePeerFiles {
    private PrivatePeerFiles(){}
    public static File directory(File appFiles)throws IOException{
        Path root=appFiles.toPath().toRealPath();
        if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))throw new IOException("APP_FILES_KIND");
        Path expected=root.resolve("sync-peer");
        if(Files.exists(expected,LinkOption.NOFOLLOW_LINKS)){
            if(Files.isSymbolicLink(expected)||!Files.isDirectory(expected,LinkOption.NOFOLLOW_LINKS)
                    ||!expected.equals(expected.toRealPath()))throw new IOException("PEER_DIRECTORY_LINK_OR_KIND");
        }
        return expected.toFile();
    }
    public static byte[] read(File canonicalDirectory,String name,int max)throws IOException{
        if(name==null||!name.matches("[a-z0-9.-]{1,40}")||name.startsWith(".")||max<1||max>262144)
            throw new IllegalArgumentException("INTERNAL_PROFILE_FILE_CONTRACT");
        Path parent=canonicalDirectory.toPath();
        if(!parent.isAbsolute()||!parent.equals(parent.normalize())||Files.isSymbolicLink(parent)
                ||!parent.equals(parent.toRealPath()))throw new IOException("PROFILE_PARENT_CHANGED");
        Path path=parent.resolve(name);
        BasicFileAttributes before=attrs(path,max);
        byte[] bytes=new byte[(int)before.size()];
        try(DataInputStream in=new DataInputStream(Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS))){
            in.readFully(bytes);
            if(in.read()!=-1)throw new IOException("PROFILE_FILE_GREW");
        }
        BasicFileAttributes after=attrs(path,max);
        if(!parent.equals(parent.toRealPath())||before.size()!=after.size()
                ||!before.lastModifiedTime().equals(after.lastModifiedTime())
                ||(before.fileKey()!=null&&!Objects.equals(before.fileKey(),after.fileKey())))
            throw new IOException("PROFILE_FILE_CHANGED");
        return bytes;
    }
    private static BasicFileAttributes attrs(Path path,int max)throws IOException{
        BasicFileAttributes attributes=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!attributes.isRegularFile()||Files.isSymbolicLink(path)||!path.equals(path.toRealPath()))
            throw new IOException("PROFILE_FILE_KIND");
        if(attributes.size()<=0||attributes.size()>max)throw new IOException("PROFILE_FILE_SIZE");
        return attributes;
    }
}