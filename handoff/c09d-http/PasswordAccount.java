package amp.http;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Box-configured account. Only the username, salt and verifier are retained. Android API 26+. */
public final class PasswordAccount {
    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final String LABEL = "pbkdf2-sha256";
    private static final int ITERATIONS = 600_000, MAX_ITERATIONS = 2_000_000, SALT_BYTES = 16, KEY_BYTES = 32;
    private static final Pattern USER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.@-]{0,63}");
    private final byte[] usernameField;
    private final byte[] salt, verifier;
    private final int iterations;
    private final boolean localFactory;

    private PasswordAccount(String username, byte[] salt, byte[] verifier, int iterations, boolean localFactory) {
        this.usernameField = usernameField(username);
        this.salt = salt; this.verifier = verifier; this.iterations = iterations; this.localFactory=localFactory;
    }

    /** Provisioning only. Run off the UI thread, retain the record only, and wipe the caller's password array. */
    public static String newRecord(char[] password) throws GeneralSecurityException {
        if(!validPassword(password,12))throw new IllegalArgumentException("Password must be 12–128 characters without controls.");
        byte[] salt = new byte[SALT_BYTES]; new SecureRandom().nextBytes(salt);
        byte[] verifier = derive(password,salt,ITERATIONS);
        try {
            Base64.Encoder b64=Base64.getEncoder();
            return LABEL+"$"+ITERATIONS+"$"+b64.encodeToString(salt)+"$"+b64.encodeToString(verifier);
        } finally { Arrays.fill(verifier,(byte)0); }
    }

    public static PasswordAccount fromEncoded(String username, String record) {
        if(username==null || !USER.matcher(username).matches() || record==null || record.length()>120)
            throw new IllegalArgumentException("Invalid configured account.");
        String[] fields=record.split("\\$", -1);
        if(fields.length!=4 || !LABEL.equals(fields[0]) || !fields[1].matches("[1-9][0-9]{5,6}"))
            throw new IllegalArgumentException("Invalid configured verifier.");
        int cost=Integer.parseInt(fields[1]);
        if(cost<ITERATIONS || cost>MAX_ITERATIONS)throw new IllegalArgumentException("Verifier cost outside supported bounds.");
        byte[] salt=decode(fields[2],SALT_BYTES), verifier=decode(fields[3],KEY_BYTES);
        try { SecretKeyFactory.getInstance(ALGORITHM); }
        catch (GeneralSecurityException e) { throw new IllegalStateException("Required password verifier provider unavailable.",e); }
        return new PasswordAccount(username,salt,verifier,cost,false);
    }

    /** Disposable in-memory default for explicitly opened 127.0.0.1 management only. Never persist a default verifier. */
    public static PasswordAccount localFactoryAccount() throws GeneralSecurityException {
        byte[] salt=new byte[SALT_BYTES];new SecureRandom().nextBytes(salt);
        char[] password=factoryPassword();
        try {return new PasswordAccount("admin",salt,derive(password,salt,ITERATIONS),ITERATIONS,true);}
        finally {Arrays.fill(password,'\0');}
    }
    boolean isLocalFactory(){return localFactory;}

    /** Device-side explicit LAN setup can refuse any imported verifier for the known factory password. */
    public boolean usesFactoryPassword()throws GeneralSecurityException {
        if(localFactory)return true;
        char[] password=factoryPassword();
        byte[] candidate=null;
        try {
            candidate=derive(password,salt,iterations);
            return MessageDigest.isEqual(verifier,candidate);
        } finally {
            Arrays.fill(password,'\0');
            if(candidate!=null)Arrays.fill(candidate,(byte)0);
        }
    }
    private static char[] factoryPassword(){return new char[]{'a','d','m','i','n'};}

    /** Same derivation path for wrong usernames and wrong passwords of valid shape. */
    boolean verify(String username, char[] password) throws GeneralSecurityException {
        return verify(username,password,null);
    }
    boolean verify(String username, char[] password,AuthDiagnostics.Trace trace) throws GeneralSecurityException {
        if(username==null || !USER.matcher(username).matches() ||
                !validPassword(password,localFactory?1:12))return false;
        byte[] candidate=derive(password,salt,iterations,trace);
        try {
            return MessageDigest.isEqual(verifier,candidate) & MessageDigest.isEqual(usernameField,usernameField(username));
        } finally { Arrays.fill(candidate,(byte)0); }
    }

    private static byte[] decode(String encoded,int expectedLength) {
        int max=((expectedLength+2)/3)*4;
        if(encoded.length()!=max)throw new IllegalArgumentException("Invalid verifier field length.");
        byte[] raw=Base64.getDecoder().decode(encoded);
        if(raw.length!=expectedLength || !Base64.getEncoder().encodeToString(raw).equals(encoded))
            throw new IllegalArgumentException("Invalid verifier field encoding.");
        return raw;
    }
    private static byte[] usernameField(String username) {
        // Fixed width combines with non-short-circuit comparison after the password derivation.
        return Arrays.copyOf(username.getBytes(StandardCharsets.US_ASCII),64);
    }
    private static byte[] derive(char[] password,byte[] salt,int iterations)throws GeneralSecurityException {
        return derive(password,salt,iterations,null);
    }
    private static byte[] derive(char[] password,byte[] salt,int iterations,AuthDiagnostics.Trace trace)
            throws GeneralSecurityException {
        PBEKeySpec spec=new PBEKeySpec(password,salt,iterations,KEY_BYTES*8);
        try {
            long lookupAt=trace==null?0:System.nanoTime();
            SecretKeyFactory factory;
            try { factory=SecretKeyFactory.getInstance(ALGORITHM); }
            finally { if(trace!=null)trace.end(AuthDiagnostics.Phase.PROVIDER_LOOKUP,lookupAt); }
            byte[] bytes;
            long cpuAt=trace==null?-1:trace.nowCpu();
            long deriveAt=trace==null?0:System.nanoTime();
            try { bytes=factory.generateSecret(spec).getEncoded(); }
            finally {
                if(trace!=null){
                    trace.end(AuthDiagnostics.Phase.DERIVE,deriveAt);
                    trace.cpuEnd(cpuAt);
                }
            }
            // Read provider identity only AFTER successful derivation, to avoid changing provider fallback semantics.
            if(trace!=null)trace.provider(factory.getProvider().getName());
            if(bytes==null || bytes.length!=KEY_BYTES)throw new GeneralSecurityException("Unexpected verifier length.");
            return bytes;
        } finally { spec.clearPassword(); }
    }
    private static boolean validPassword(char[] password,int minimum) {
        if(password==null || password.length<minimum || password.length>128)return false;
        for(int i=0;i<password.length;i++) {
            char c=password[i];
            if(Character.isISOControl(c))return false;
            if(Character.isHighSurrogate(c)) {
                if(++i>=password.length || !Character.isLowSurrogate(password[i]))return false;
            } else if(Character.isLowSurrogate(c))return false;
        }
        return true;
    }
}

