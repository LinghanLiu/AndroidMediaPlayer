package android.os;
public class Looper {private static final Looper ONE=new Looper(); public static Looper getMainLooper(){return ONE;} public static Looper myLooper(){return ONE;}}