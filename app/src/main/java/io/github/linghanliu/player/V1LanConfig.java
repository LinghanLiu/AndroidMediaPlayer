package io.github.linghanliu.player;

import android.content.Context;
import android.content.SharedPreferences;
import amp.http.PasswordAccount;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/** C03 credential storage and explicit one-peer LAN configuration. No c02 migration. */
final class V1LanConfig {
    static final int PORT=8080;
    static final long MAX_UPLOAD_BYTES=1024L * 1024 * 1024;
    static final long STORAGE_QUOTA_BYTES=4L * MAX_UPLOAD_BYTES;
    private static final String PREFS="v1_c03_management_private";
    private static final String USERNAME="management_username";
    private static final String RECORD="management_password_verifier";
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

    static String savedUsername(Context context) {
        String value=credentials(context).getString(USERNAME,"");
        return validUsername(value)?value:"";
    }

    static PasswordAccount readAccount(Context context) {
        SharedPreferences p=credentials(context);
        String username;
        String record;
        try {
            username=p.getString(USERNAME,"");
            record=p.getString(RECORD,"");
        } catch (ClassCastException invalid) {
            throw new IllegalStateException("The stored management verifier is invalid. Set the local account again.");
        }
        if (!validUsername(username) || record.isEmpty())
            throw new IllegalStateException("Set the local management account first.");
        try { return PasswordAccount.fromEncoded(username,record); }
        catch (IllegalArgumentException ex) {
            throw new IllegalStateException("The stored management verifier is invalid. Set the local account again.");
        }
    }

    static void saveAccount(Context context,String username,String encoded) {
        PasswordAccount.fromEncoded(username,encoded);
        if (!credentials(context).edit().clear().putString(USERNAME,username)
                   .putString(RECORD,encoded).commit())
            throw new IllegalStateException("The management account could not be saved.");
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

