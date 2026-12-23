package amp.http;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Local factory enrollment only. A factory credential never constructs a PasswordAccount. */
public final class LocalAdminEnrollment {
    public enum Status { FRESH_DISABLED, FACTORY_REQUIRED, PASSWORD_CHANGE_REQUIRED, PROVISIONED, LOCKED }
    public interface Commit {
        /** Atomically and durably persist both username and verifier, then return true. */
        boolean save(String username,String verifier) throws IOException;
    }
    public static final class Permit { private Permit(){} }
    private static final String FACTORY_USER="admin";
    private static final char[] FACTORY_PASSWORD={'a','d','m','i','n'};
    private static final long PERMIT_NS=300_000_000_000L;
    private final boolean explicitlyEnabled;
    private final LongSupplier clock;
    private boolean locked;
    private long permitAtNs;
    private Permit permit;
    private PasswordAccount account;

    public static LocalAdminEnrollment open(String storedUsername,String storedVerifier,boolean explicitlyEnable){
        return new LocalAdminEnrollment(storedUsername,storedVerifier,explicitlyEnable,System::nanoTime);
    }
    LocalAdminEnrollment(String storedUsername,String storedVerifier,boolean explicitlyEnable,LongSupplier clock){
        this.explicitlyEnabled=explicitlyEnable;
        this.clock=Objects.requireNonNull(clock);
        if((storedUsername==null)!=(storedVerifier==null))
            throw new IllegalArgumentException("Incomplete administrator configuration; no factory reset performed.");
        if(storedUsername!=null) account=PasswordAccount.fromEncoded(storedUsername,storedVerifier);
    }
    public synchronized Status status(){
        if(account!=null)return Status.PROVISIONED;
        if(locked)return Status.LOCKED;
        if(!explicitlyEnabled)return Status.FRESH_DISABLED;
        expire();
        return permit==null?Status.FACTORY_REQUIRED:Status.PASSWORD_CHANGE_REQUIRED;
    }
    public synchronized PasswordAccount accountForLan(){
        if(account==null)throw new IllegalStateException("Committed administrator configuration required before normal service.");
        return account;
    }
    public synchronized Permit begin(String username,char[] factoryPassword){
        expire();
        if(account!=null || locked || !explicitlyEnabled || !FACTORY_USER.equals(username) ||
                !Arrays.equals(FACTORY_PASSWORD,factoryPassword))return null;
        permit=new Permit();permitAtNs=clock.getAsLong();
        return permit;
    }
    public synchronized boolean active(Permit submitted){
        expire();
        return !locked && account==null && submitted!=null && submitted==permit;
    }
    public synchronized void cancel(Permit submitted){
        expire();
        if(submitted!=null && submitted==permit)permit=null;
    }
    public synchronized PasswordAccount finish(Permit submitted,char[] password,Commit commit)
            throws IOException,GeneralSecurityException {
        if(!active(submitted))throw new IllegalStateException("No active local factory permission.");
        Objects.requireNonNull(commit);
        String record=PasswordAccount.newRecord(password); // rejects admin and other too-short passwords
        PasswordAccount candidate=PasswordAccount.fromEncoded(FACTORY_USER,record);
        if(!active(submitted))throw new IllegalStateException("The local setup permission expired.");
        // A failed/ambiguous persistence must not quietly reopen the public factory password.
        permit=null;locked=true;
        final boolean saved;
        try{saved=commit.save(FACTORY_USER,record);}
        catch(RuntimeException e){throw new IOException("Administrator configuration not confirmed durable.",e);}
        if(!saved)throw new IOException("Administrator configuration not confirmed durable.");
        account=candidate;locked=false;
        return account;
    }
    private void expire(){
        if(permit!=null && clock.getAsLong()-permitAtNs>=PERMIT_NS)permit=null;
    }
}

