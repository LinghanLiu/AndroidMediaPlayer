package android.util;
public class Log { public static int fades; public static final java.util.List<String> lines=new java.util.ArrayList<>();
  public static int i(String tag,String str){if(str.startsWith("Fade started")) fades++;lines.add(tag+" "+str);return 0;}
}
