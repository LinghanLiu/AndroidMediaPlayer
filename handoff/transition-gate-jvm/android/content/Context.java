package android.content;
public class Context {
 public Context getApplicationContext(){return this;}
 public java.io.File getCacheDir(){throw new AssertionError();}
 public ContentResolver getContentResolver(){throw new AssertionError();}
}