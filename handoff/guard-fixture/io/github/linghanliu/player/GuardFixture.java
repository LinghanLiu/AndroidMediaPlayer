package io.github.linghanliu.player;
import amp.http.PasswordAccount;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

final class GuardFixture {
 private static final String USER="management_username", VERIFIER="management_password_verifier";
 private static File root;
 private static int cases;
 private static String encoded;

 static final class Memory implements SharedPreferences {
  final Map<String,Object> committed=new HashMap<>(), volatileValues=new HashMap<>();
  boolean failNext;
  @Override public boolean contains(String k){return volatileValues.containsKey(k);}
  @Override public String getString(String k,String def){Object v=volatileValues.get(k);return v==null?def:(String)v;}
  @Override public SharedPreferences.Editor edit(){
   final Map<String,Object> staged=new HashMap<>();
   return new SharedPreferences.Editor(){
    @Override public SharedPreferences.Editor putString(String k,String v){staged.put(k,v);return this;}
    @Override public SharedPreferences.Editor putBoolean(String k,boolean v){staged.put(k,v);return this;}
    @Override public boolean commit(){
     volatileValues.putAll(staged);
     if(failNext){failNext=false;return false;}
     committed.putAll(staged);
     return true;
    }
   };
  }
  void restart(){volatileValues.clear();volatileValues.putAll(committed);}
  void loseAllCredentialFields(){committed.clear();restart();}
 }

 static final class Box extends Context {
  final File dir;
  final Memory creds=new Memory();
  Box() throws Exception {dir=Files.createTempDirectory(root.toPath(),"case-").toFile();}
  @Override public SharedPreferences getSharedPreferences(String name,int mode){return creds;}
  @Override public File getNoBackupFilesDir(){return dir;}
  File marker(){return new File(dir,"v1_c06_custom_account.guard");}
  void marker(byte m) throws Exception {Files.write(marker().toPath(),new byte[]{m});}
 }

 private static void resetProcess() throws Exception {
   Field w=V1LanConfig.class.getDeclaredField("accountWriteFailed");w.setAccessible(true);w.setBoolean(null,false);
   AtomicFile.failReady=false;
 }
 private static void check(boolean truth,String label){
   if(!truth)throw new AssertionError(label);
   cases++;System.out.println("PASS "+label);
 }
 private static boolean is(Box b,V1LanConfig.AccountState state){return V1LanConfig.accountState(b)==state;}
 private static boolean locked(Box b){return is(b,V1LanConfig.AccountState.LOCKED);}
 private static void seedValid(Box b){
   b.creds.edit().putString(USER,"administrator").putString(VERIFIER,encoded).commit();
 }
 @FunctionalInterface interface Work { void run() throws Exception; }
 private static boolean denied(Work work) throws Exception {
   try {work.run();return false;} catch(IllegalStateException expected){return true;}
 }
 private static void save(Box box){V1LanConfig.saveAccount(box,"administrator",encoded);}
 public static void main(String[] args) throws Exception {
   root=new File(args[0]);
   char[] fixture="disposable-C06-fixture-2026".toCharArray();
   try {encoded=PasswordAccount.newRecord(fixture);}
   finally {Arrays.fill(fixture,'\0');}
   Box fresh=new Box();
   check(is(fresh,V1LanConfig.AccountState.FRESH),"never configured and marker absent is fresh");
   check(denied(() -> V1LanConfig.readLanAccount(fresh)),"fresh account cannot enter TLS LAN");
   check(V1LanConfig.readLocalAccount(fresh).usesFactoryPassword(),"fresh local read produces factory account");
   check(!fresh.marker().isFile() && fresh.creds.committed.isEmpty(),"factory read never persists verifier, username or marker");
   resetProcess();
   check(is(fresh,V1LanConfig.AccountState.FRESH),"default remains ordinary local sign-in after process restart");
   save(fresh);
   check(is(fresh,V1LanConfig.AccountState.PROVISIONED) && fresh.marker().isFile(),"optional custom commit gives durable ready");
   check(!V1LanConfig.readLocalAccount(fresh).usesFactoryPassword() && !V1LanConfig.readLanAccount(fresh).usesFactoryPassword(),
      "custom account supersedes factory locally and qualifies for explicit TLS");
   V1LanConfig.saveAccount(fresh,"changed",encoded);
   check("changed".equals(V1LanConfig.savedUsername(fresh)),"voluntary later change survives and replaces previous username");
   fresh.creds.loseAllCredentialFields();
   resetProcess();
   check(locked(fresh) && denied(() -> V1LanConfig.readLocalAccount(fresh)) && denied(() -> V1LanConfig.readLanAccount(fresh)),"lost credential record restores neither default login nor TLS");
   Box interrupted=new Box();interrupted.marker((byte)'W');
   check(locked(interrupted),"durable W without credentials remains locked after crash");
   Box interruptedWithRecord=new Box();interruptedWithRecord.marker((byte)'W');seedValid(interruptedWithRecord);
   check(locked(interruptedWithRecord),"durable W with complete credentials remains locked after crash");
   Box corrupt=new Box();corrupt.marker((byte)'X');
   check(locked(corrupt),"corrupt independent marker never treated as fresh");
   Box orphan=new Box();Files.write(new File(orphan.marker()+".new").toPath(),new byte[]{'W'});
   check(locked(orphan),"orphaned AtomicFile write never treated as fresh");
   Box legacy=new Box();seedValid(legacy);
   check(is(legacy,V1LanConfig.AccountState.PROVISIONED) && legacy.marker().isFile() &&
         "administrator".equals(legacy.creds.getString(USER,"")) &&
         encoded.equals(legacy.creds.getString(VERIFIER,"")),"legacy complete record adopted without rekeying");
   legacy.creds.loseAllCredentialFields(); resetProcess();
   check(locked(legacy),"legacy account fields lost after adoption remain locked");
   Box half=new Box();half.creds.edit().putString(USER,"admin").commit();
   check(locked(half),"partial credential pair remains locked");
   Box unknown=new Box();unknown.creds.failNext=true;
   check(denied(() -> save(unknown)) && locked(unknown),
      "uncertain credentials commit fails closed even if memory shows values");
   unknown.creds.restart();resetProcess();
   check(locked(unknown),"uncertain credentials commit still locked after simulated restart");
   Box finalWrite=new Box();AtomicFile.failReady=true;
   check(denied(() -> save(finalWrite)) && locked(finalWrite),
      "failure of ready marker blocks a complete password record");
   finalWrite.creds.restart();resetProcess();
   check(locked(finalWrite),"failure of ready marker still locked after simulated restart");
   Box malformed=new Box();
   malformed.creds.edit().putString(USER,"administrator").putString(VERIFIER,"invalid").commit();
   check(locked(malformed) && denied(() -> V1LanConfig.readLocalAccount(malformed)),"invalid format never falls back to default");
   Box otherType=new Box(); otherType.creds.edit().putBoolean(USER,true).putString(VERIFIER,encoded).commit();
   check(locked(otherType) && V1LanConfig.savedUsername(otherType).isEmpty(),"wrong preference type cannot be displayed or used");
   System.out.println("C06 guard JVM fixture "+cases+"/"+cases);
 }
}
