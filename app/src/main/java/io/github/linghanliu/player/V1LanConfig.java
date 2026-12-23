package io.github.linghanliu.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import amp.http.PasswordAccount;
import amp.http.LocalAdminEnrollment;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/** C05 credential storage and explicit one-peer LAN configuration. No cross-package migration. */
final class V1LanConfig {
    static final int PORT=8081;
    static final long MAX_UPLOAD_BYTES=1024L * 1024 * 1024;
    static final long STORAGE_QUOTA_BYTES=4L * MAX_UPLOAD_BYTES;
    private static final String PREFS="v1_c03_management_private";
    private static final String USERNAME="management_username";
    private static final String RECORD="management_password_verifier";
    private static final String ENROLLED="native_or_loopback_enrolled";
    // A separate durable file survives loss of the two credential fields in their preferences.
    private static final String INITIALIZATION_GUARD="v1_c05_initialization.guard";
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

    static V1LanConfig create(String localIp, String allowedClient, PasswordAccount account, boolean tls) throws SocketException {
        if (account==null) throw new IllegalStateException("Set the local management account first.");
        InetAddress local=parsePrivate(localIp), peer=parsePrivate(allowedClient);
        if (local.isLoopbackAddress() != peer.isLoopbackAddress())
            throw new IllegalArgumentException("Loopback test requires 127.0.0.1 on both sides.");
        if (NetworkInterface.getByInetAddress(local) == null)
            throw new IllegalArgumentException("The listener address is not assigned to this device.");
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
                if(LocalAdminEnrollment.open(username,record,false).status()!=LocalAdminEnrollment.Status.PROVISIONED)
                    return AccountState.LOCKED;
                // Adopt a pre-existing valid record without changing that account.
                // Do this before serving anything so later pair loss cannot re-enable factory setup.
                if(marker==GuardState.ABSENT && !writeGuard(guard,GUARD_READY,GuardState.READY)) {
                    accountWriteFailed=true;
                    return AccountState.LOCKED;
                }
                return AccountState.PROVISIONED;
            } catch(IllegalArgumentException | ClassCastException | SecurityException invalid) {
                return AccountState.LOCKED;
            }
        }
    }
    static LocalAdminEnrollment openFactoryEnrollment(Context context) {
        synchronized(ACCOUNT_IO) {
            if(accountState(context)!=AccountState.FRESH)
                throw new IllegalStateException("Factory setup is unavailable; existing account data was not changed.");
            return LocalAdminEnrollment.open(null,null,true);
        }
    }

    static PasswordAccount readAccount(Context context) {
        synchronized(ACCOUNT_IO) {
            AccountState status=accountState(context);
            if(status==AccountState.LOCKED)
                throw new IllegalStateException("The management account is locked. Factory credentials are unavailable.");
            if(status!=AccountState.PROVISIONED)
                throw new IllegalStateException("Complete local first setup before enabling playback or web control.");
            SharedPreferences prefs=credentials(context);
            return LocalAdminEnrollment.open(prefs.getString(USERNAME,null),prefs.getString(RECORD,null),false).accountForLan();
        }
    }

    /** The only write for first setup, called by the restricted loopback listener. */
    static boolean commitFirstAccount(Context context,String username,String encoded) {
        synchronized(ACCOUNT_IO) {
            if(!"admin".equals(username) || accountState(context)!=AccountState.FRESH) return false;
            PasswordAccount.fromEncoded(username,encoded);
            AtomicFile guard=initializationGuard(context);
            // Fence re-enrollment first, in a separate durable file. If any later step has
            // an uncertain outcome, the persistent WRITING marker keeps all control locked.
            if(!writeGuard(guard,GUARD_WRITING,GuardState.WRITING)) {
                accountWriteFailed=true;
                return false;
            }
            if (!credentials(context).edit().putString(USERNAME,username).putString(RECORD,encoded)
                   .putBoolean(ENROLLED,true).commit()) {
                accountWriteFailed=true;
                return false;
            }
            if(!writeGuard(guard,GUARD_READY,GuardState.READY)) {
                accountWriteFailed=true;
                return false;
            }
            return accountState(context)==AccountState.PROVISIONED;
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







