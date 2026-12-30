package io.github.linghanliu.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import amp.http.PasswordAccount;
import java.security.GeneralSecurityException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/** C06 custom credentials and an explicit one-peer LAN configuration. No cross-package migration. */
final class V1LanConfig {
    static final int PORT=80;
    static final int FALLBACK_PORT=8080;
    static final long MAX_UPLOAD_BYTES=1024L * 1024 * 1024;
    static final long STORAGE_QUOTA_BYTES=4L * MAX_UPLOAD_BYTES;
    private static final String PREFS="v1_c03_management_private";
    private static final String USERNAME="management_username";
    private static final String RECORD="management_password_verifier";
    private static final String ENROLLED="custom_web_account_initialized";
    // A separate durable file survives loss of the two credential fields in their preferences.
    private static final String INITIALIZATION_GUARD="v1_c06_custom_account.guard";
    private static final int GUARD_WRITING='W', GUARD_READY='R';
    private enum GuardState { ABSENT, WRITING, READY, INVALID }
    private static final Object ACCOUNT_IO=new Object();
    private static volatile boolean accountWriteFailed;
    enum AccountState { FRESH, PROVISIONED, LOCKED }
    private static final Pattern USER=Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.@-]{0,63}");

    final InetAddress binding;
    final InetAddress peer;
    final PasswordAccount account;
    final String origin;
    final boolean tls;

    private V1LanConfig(InetAddress binding, InetAddress peer, PasswordAccount account, boolean tls) {
        this.binding=binding; this.peer=peer; this.account=account; this.tls=tls;
        this.origin=(tls?"https://":"http://") + binding.getHostAddress() + ":" + PORT;
    }

    static final class BindingNotReady extends IllegalArgumentException {
        BindingNotReady() { super("The saved listener address is not assigned to this device."); }
    }
    static V1LanConfig create(String localIp, String allowedClient, PasswordAccount account, boolean tls) throws SocketException {
        if (account==null) throw new IllegalStateException("Management account is not available.");
        InetAddress local=parsePrivate(localIp), peer=parsePrivate(allowedClient);
        if (local.isLoopbackAddress() != peer.isLoopbackAddress())
            throw new IllegalArgumentException("Loopback test requires 127.0.0.1 on both sides.");
        if (NetworkInterface.getByInetAddress(local) == null)
            throw new BindingNotReady();
        return new V1LanConfig(local, peer, account, tls);
    }

    static boolean validUsername(String username) {
        return username!=null && USER.matcher(username).matches();
    }

    static AccountState accountState(Context context) {
        synchronized(ACCOUNT_IO) {
            if(accountWriteFailed) return AccountState.LOCKED;
            try {
                SharedPreferences prefs=credentials(context);
                AtomicFile guard=initializationGuard(context);
                boolean hasName=prefs.contains(USERNAME),hasVerifier=prefs.contains(RECORD);
                GuardState marker=readGuard(guard);
                // Uncertain writes and damaged markers remain locked across process restarts.
                if(marker==GuardState.WRITING || marker==GuardState.INVALID) return AccountState.LOCKED;
                if(!hasName && !hasVerifier)
                    return marker==GuardState.READY || prefs.contains(ENROLLED) ? AccountState.LOCKED : AccountState.FRESH;
                if(!hasName || !hasVerifier) return AccountState.LOCKED;
                String username=prefs.getString(USERNAME,null);
                String record=prefs.getString(RECORD,null);
                if(!validUsername(username) || record==null) return AccountState.LOCKED;
                PasswordAccount.fromEncoded(username,record);
                // Adopt a pre-existing valid record without changing that account.
                // Do this before serving anything so later pair loss cannot re-enable factory setup.
                if(marker==GuardState.ABSENT && !writeGuard(guard,GUARD_READY,GuardState.READY)) {
                    accountWriteFailed=true;
                    return AccountState.LOCKED;
                }
                return AccountState.PROVISIONED;
            } catch(IllegalArgumentException | IllegalStateException | ClassCastException | SecurityException invalid) {
                return AccountState.LOCKED;
            }
        }
    }
    /** Only the worker handling an explicit start of the exact loopback listener uses this. */
    static PasswordAccount readLocalAccount(Context context) throws GeneralSecurityException {
        synchronized(ACCOUNT_IO) {
            switch(accountState(context)) {
                case FRESH: return PasswordAccount.localFactoryAccount();
                case PROVISIONED: return readProvisionedAccount(context);
                default: throw new IllegalStateException("Stored management account is invalid. No listener was opened.");
            }
        }
    }

    /** Apply unique factory credentials only to a never-provisioned installation. */
    static void seedFactoryAccount(Context context,String username,String encoded) throws GeneralSecurityException {
        synchronized(ACCOUNT_IO) {
            if(accountState(context)!=AccountState.FRESH || (username==null && encoded==null)) return;
            PasswordAccount candidate=PasswordAccount.fromEncoded(username,encoded);
            if(candidate.usesFactoryPassword())
                throw new IllegalArgumentException("A unique factory-issued administrator password is required.");
            saveAccount(context,username,encoded);
        }
    }

    /** LAN must not use a built-in account or even an imported verifier matching its password. */
    static PasswordAccount readLanAccount(Context context) throws GeneralSecurityException {
        synchronized(ACCOUNT_IO) {
            AccountState state=accountState(context);
            if(state==AccountState.FRESH)
                throw new IllegalStateException("Set a custom local account before enabling HTTPS LAN.");
            if(state!=AccountState.PROVISIONED)
                throw new IllegalStateException("Stored management account is invalid. No listener was opened.");
            PasswordAccount account=readProvisionedAccount(context);
            if(account.usesFactoryPassword())
                throw new IllegalStateException("The local default password cannot be used on LAN.");
            return account;
        }
    }

    private static PasswordAccount readProvisionedAccount(Context context) {
        SharedPreferences prefs=credentials(context);
        return PasswordAccount.fromEncoded(prefs.getString(USERNAME,null),prefs.getString(RECORD,null));
    }

    static String savedUsername(Context context) {
        synchronized(ACCOUNT_IO) {
            try {
                String value=credentials(context).getString(USERNAME,"");
                return validUsername(value)?value:"";
            } catch(ClassCastException | SecurityException invalid) { return ""; }
        }
    }

    /** Called after the owner voluntarily sets an account; no factory verifier is stored. */
    static void saveAccount(Context context,String username,String encoded) {
        synchronized(ACCOUNT_IO) {
            if(accountState(context)==AccountState.LOCKED)
                throw new IllegalStateException("Existing management credentials are damaged and were not overwritten.");
            PasswordAccount.fromEncoded(username,encoded);
            AtomicFile guard=initializationGuard(context);
            if(!writeGuard(guard,GUARD_WRITING,GuardState.WRITING)) {
                accountWriteFailed=true;
                throw new IllegalStateException("The custom account could not be safely saved.");
            }
            if(!credentials(context).edit().putString(USERNAME,username).putString(RECORD,encoded)
                   .putBoolean(ENROLLED,true).commit()) {
                accountWriteFailed=true;
                throw new IllegalStateException("The custom account could not be safely saved.");
            }
            if(!writeGuard(guard,GUARD_READY,GuardState.READY)
                   || accountState(context)!=AccountState.PROVISIONED) {
                accountWriteFailed=true;
                throw new IllegalStateException("The custom account could not be safely saved.");
            }
        }
    }
    private static AtomicFile initializationGuard(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(),INITIALIZATION_GUARD));
    }

    private static GuardState readGuard(AtomicFile guard) {
        File f=guard.getBaseFile();
        // An interrupted AtomicFile write or unreadable existing state is not a missing file.
        boolean present=f.exists() || new File(f.getPath()+".bak").exists() || new File(f.getPath()+".new").exists();
        if(!present) return GuardState.ABSENT;
        try(FileInputStream input=guard.openRead()) {
            int marker=input.read();
            if(input.read()!=-1) return GuardState.INVALID;
            if(marker==GUARD_WRITING) return GuardState.WRITING;
            if(marker==GUARD_READY) return GuardState.READY;
        } catch(IOException | SecurityException ignored) { }
        return GuardState.INVALID;
    }

    private static boolean writeGuard(AtomicFile guard,int mark,GuardState expected) {
        FileOutputStream output=null;
        try {
            output=guard.startWrite();
            output.write(mark);
            output.getFD().sync();
            guard.finishWrite(output);
            output=null;
            return readGuard(guard)==expected;
        } catch(IOException | SecurityException failed) {
            if(output!=null) guard.failWrite(output);
            return false;
        }
    }
    private static SharedPreferences credentials(Context context) {
        return context.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
    }

    static InetAddress parsePrivate(String input) {
        String ip=input == null ? "" : input.trim();
        String[] segments=ip.split("\\.", -1);
        if (segments.length != 4) throw new IllegalArgumentException("Enter a numeric private IPv4 address.");
        byte[] bytes=new byte[4];
        int[] parts=new int[4];
        for(int i=0; i<4; i++) {
            if (!segments[i].matches("0|[1-9][0-9]{0,2}"))
                throw new IllegalArgumentException("Enter a numeric private IPv4 address.");
            parts[i]=Integer.parseInt(segments[i]);
            if(parts[i]>255) throw new IllegalArgumentException("IPv4 octets must be in [0,255].");
            bytes[i]=(byte)parts[i];
        }
        boolean loopback=ip.equals("127.0.0.1");
        boolean rfc1918=parts[0]==10 || (parts[0]==172 && parts[1]>=16 && parts[1]<=31)
            || (parts[0]==192 && parts[1]==168);
        if (!loopback && !rfc1918)
            throw new IllegalArgumentException("Use an RFC1918 private address (or exact 127.0.0.1 for a local test).");
        try { return InetAddress.getByAddress(bytes); }
        catch (UnknownHostException impossible) { throw new AssertionError(impossible); }
    }
}







