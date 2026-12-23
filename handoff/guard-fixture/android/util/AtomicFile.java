package android.util;
import java.io.*;
import java.nio.file.*;
public final class AtomicFile {
 private final File base;
 public static boolean failReady;
 public AtomicFile(File base){this.base=base;}
 public File getBaseFile(){return base;}
 private File next(){return new File(base+".new");}
 public FileInputStream openRead() throws FileNotFoundException {return new FileInputStream(base);}
 public FileOutputStream startWrite() throws IOException {
   if(failReady && base.isFile()) throw new IOException("fixture: ready marker unavailable");
   return new FileOutputStream(next());
 }
 public void finishWrite(FileOutputStream s) throws IOException {
   s.close(); Files.move(next().toPath(),base.toPath(),StandardCopyOption.REPLACE_EXISTING);
 }
 public void failWrite(FileOutputStream s){
   try{s.close();}catch(IOException e){}
   next().delete();
 }
}
