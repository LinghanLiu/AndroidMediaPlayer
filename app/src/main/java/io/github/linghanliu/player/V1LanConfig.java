package io.github.linghanliu.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.security.SecureRandom;

/** Operator-provisioned control plane. Not a public listener and never a default password. */
final class V1LanConfig {
    static final int PORT=8080;
    static final long MAX_UPLOAD_BYTES=1024L * 1024 * 1024;
    static final long STORAGE_QUOTA_BYTES=4L * MAX_UPLOAD_BYTES;
    final InetAddress binding;
    final InetAddress peer;
    final String token;
    final String origin;

    private V1LanConfig(InetAddress binding, InetAddress peer, String token) {
        this.binding=binding; this.peer=peer; this.token=token;
        this.origin="http://" + binding.getHostAddress() + ":" + PORT;
    }

    static V1LanConfig create(String localIp, String allowedClient, String token) throws SocketException {
        InetAddress local=parsePrivate(localIp), peer=parsePrivate(allowedClient);
        if (local.isLoopbackAddress() != peer.isLoopbackAddress())
            throw new IllegalArgumentException("Loopback test requires 127.0.0.1 on both sides");
        if (NetworkInterface.getByInetAddress(local) == null)
            throw new IllegalArgumentException("The listener address is not assigned to this device");
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}"))
            throw new IllegalArgumentException("Invalid administrator token");
        return new V1LanConfig(local, peer, token);
    }

    static String newToken() {
        byte[] secret=new byte[32];
        new SecureRandom().nextBytes(secret);
        return Base64.encodeToString(secret, Base64.NO_WRAP | Base64.NO_PADDING | Base64.URL_SAFE);
    }

    static InetAddress parsePrivate(String input) {
        String ip=input == null ? "" : input.trim();
        String[] segments=ip.split("\\.", -1);
        if (segments.length != 4) throw new IllegalArgumentException("Enter a numeric private IPv4 address");
        byte[] bytes=new byte[4];
        int[] parts=new int[4];
        for(int i=0; i<4; i++) {
            if (!segments[i].matches("0|[1-9][0-9]{0,2}"))
                throw new IllegalArgumentException("Enter a numeric private IPv4 address");
            parts[i]=Integer.parseInt(segments[i]);
            if(parts[i]>255) throw new IllegalArgumentException("IPv4 octets must be in [0,255]");
            bytes[i]=(byte)parts[i];
        }
        boolean loopback=ip.equals("127.0.0.1");
        boolean rfc1918=parts[0]==10 || (parts[0]==172 && parts[1]>=16 && parts[1]<=31)
            || (parts[0]==192 && parts[1]==168);
        if (!loopback && !rfc1918)
            throw new IllegalArgumentException("Use an RFC1918 private address (or exact 127.0.0.1 for a local test)");
        try { return InetAddress.getByAddress(bytes); }
        catch (UnknownHostException impossible) { throw new AssertionError(impossible); }
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("v1_lan_private", Context.MODE_PRIVATE);
    }

    static V1LanConfig saved(Context context) throws SocketException {
        SharedPreferences p=prefs(context);
        if (!p.getBoolean("enabled",false)) return null;
        return create(p.getString("binding",""), p.getString("peer",""), p.getString("token",""));
    }

    void saveEnabled(Context context) {
        prefs(context).edit().putString("binding",binding.getHostAddress())
            .putString("peer",peer.getHostAddress()).putString("token",token)
            .putBoolean("enabled",true).apply();
    }

    static void disable(Context context) { prefs(context).edit().putBoolean("enabled",false).apply(); }
}
