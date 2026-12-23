package android.content;
public interface SharedPreferences {
 boolean contains(String key); String getString(String key,String fallback); Editor edit();
 interface Editor {
  Editor putString(String k,String v); Editor putBoolean(String k,boolean v); boolean commit();
 }
}
