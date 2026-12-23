package io.github.linghanliu.player;

import android.content.Context;
import android.content.RestrictionsManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Objects;

/** Installer policy contains references and scope, never passwords or private keys. */
final class V1LanTlsSettings {
    static final String HOST="web_https_hostname";
    static final String MODE="web_https_address_mode";
    static final String KEY="web_https_key_alias";
    static final String PEER="web_https_control_peer";
    static final String SUBNET="web_https_control_subnet";
    static final String INITIAL_USER="web_initial_admin_username";
    static final String INITIAL_VERIFIER="web_initial_admin_verifier";
    final String host,alias;
    final boolean useLanIp;
    final Scope scope;
    final String initialUser,initialVerifier;

    V1LanTlsSettings(String host,String alias,String peer,String subnet,String initialUser,String initialVerifier) {
        this("dns",host,alias,peer,subnet,initialUser,initialVerifier);
    }

    V1LanTlsSettings(String addressMode,String hostname,String alias,String peer,String subnet,String initialUser,String initialVerifier) {
        String mode=addressMode==null || addressMode.isEmpty()?"dns":addressMode;
        if("ip".equals(mode)) {
            if(hostname!=null && !hostname.isEmpty())
                throw new IllegalArgumentException("A manual hostname cannot be supplied in IP mode.");
            useLanIp=true;
            host=null;
        } else if("dns".equals(mode)) {
            useLanIp=false;
            host=V1TlsCredential.canonicalHost(hostname);
        } else throw new IllegalArgumentException("Unsupported managed HTTPS address mode.");
        if(alias==null || !alias.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))
            throw new IllegalArgumentException("The granted HTTPS key alias is invalid.");
        this.alias=alias;
        this.scope=Scope.parse(peer,subnet);
        this.initialUser=initialUser;
        this.initialVerifier=initialVerifier;
    }

    static V1LanTlsSettings read(Context context) {
        RestrictionsManager restrictions=context.getSystemService(RestrictionsManager.class);
        if(restrictions==null) return null;
        Bundle state=restrictions.getApplicationRestrictions();
        if(state==null || !state.containsKey(HOST) && !state.containsKey(MODE) && !state.containsKey(KEY) && !state.containsKey(PEER) && !state.containsKey(SUBNET)) return null;
        return new V1LanTlsSettings(state.getString(MODE),state.getString(HOST),state.getString(KEY),state.getString(PEER),state.getString(SUBNET),
            state.getString(INITIAL_USER),state.getString(INITIAL_VERIFIER));
    }

    String discoverBind(ConnectivityManager connectivity) {
        if(connectivity==null) return null;
        Network network=connectivity.getActiveNetwork();
        if(network==null) return null;
        NetworkCapabilities caps=connectivity.getNetworkCapabilities(network);
        if(caps==null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !(caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                  caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))) return null;
        LinkProperties properties=connectivity.getLinkProperties(network);
        if(properties==null) return null;
        String selected=null;
        for(LinkAddress link:properties.getLinkAddresses()) {
            InetAddress addr=link.getAddress();
            if(!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
            String address=addr.getHostAddress();
            try { V1LanConfig.parsePrivate(address); } catch(IllegalArgumentException notPrivate) { continue; }
            if(!scope.onLink(addr.getAddress(),link.getPrefixLength())) continue;
            if(selected!=null && !selected.equals(address)) return null; // No guessing on ambiguous scope.
            selected=address;
        }
        return selected;
    }

    static boolean sameSubnet(byte[] first,byte[] second,int bits) {
        if(first.length!=4 || second.length!=4 || bits<1 || bits>32) return false;
        for(int i=0;i<4 && bits>0;i++) {
            int used=Math.min(8,bits);
            int mask=(0xff<<(8-used))&0xff;
            if(((first[i]^second[i])&mask)!=0) return false;
            bits-=used;
        }
        return true;
    }
    boolean sameAs(V1LanTlsSettings other) {
        return other!=null && useLanIp==other.useLanIp && Objects.equals(host,other.host) && alias.equals(other.alias) && scope.identity.equals(other.scope.identity) &&
            Objects.equals(initialUser,other.initialUser) && Objects.equals(initialVerifier,other.initialVerifier);
    }

    String endpointHost(String bind) {
        if(!useLanIp) return host;
        InetAddress address=V1LanConfig.parsePrivate(bind);
        if(address.isLoopbackAddress()) throw new IllegalArgumentException("Direct private LAN IPv4 is required.");
        return address.getHostAddress();
    }
    String bindingKey(String bind) { return endpointHost(bind)+"|"+alias+"|"+scope.identity+"|"+bind; }

    static final class Scope {
        final String identity;
        private final byte[] address;
        private final int prefix;
        private final boolean exact;
        private Scope(String identity,byte[] address,int prefix,boolean exact) {
            this.identity=identity; this.address=address; this.prefix=prefix; this.exact=exact;
        }
        private static boolean present(String v) { return v!=null && !v.isEmpty(); }
        static Scope parse(String peer,String subnet) {
            if(present(peer)==present(subnet))
                throw new IllegalArgumentException("One factory LAN scope is required.");
            if(present(peer)) {
                InetAddress ip=V1LanConfig.parsePrivate(peer);
                if(ip.isLoopbackAddress()) throw new IllegalArgumentException("A factory LAN peer cannot be loopback.");
                return new Scope(ip.getHostAddress(),ip.getAddress(),32,true);
            }
            String[] parts=subnet.split("/",-1);
            if(parts.length!=2 || !parts[1].matches("[1-9][0-9]?"))
                throw new IllegalArgumentException("An explicit canonical CIDR is required.");
            InetAddress network=V1LanConfig.parsePrivate(parts[0]);
            byte[] ip=network.getAddress();
            int prefix=Integer.parseInt(parts[1]);
            int min=(ip[0]&255)==10?8:(ip[0]&255)==172?12:16;
            if(network.isLoopbackAddress() || prefix<min || prefix>30)
                throw new IllegalArgumentException("Only an explicit private IPv4 subnet is allowed.");
            for(int bit=prefix;bit<32;bit++)
                if((ip[bit>>>3]&(1<<(7-(bit&7))))!=0)
                    throw new IllegalArgumentException("Use the network address for the allowed subnet.");
            return new Scope(network.getHostAddress()+"/"+prefix,ip,prefix,false);
        }
        boolean onLink(byte[] local,int linkPrefix) {
            if(exact) return !java.util.Arrays.equals(local,address) && sameSubnet(local,address,linkPrefix);
            // A restriction may narrow the assigned trusted link, never reach beyond it.
            return linkPrefix<=prefix && sameSubnet(local,address,prefix);
        }
        boolean allows(String peer) {
            try {
                InetAddress ip=V1LanConfig.parsePrivate(peer);
                return !ip.isLoopbackAddress() && sameSubnet(ip.getAddress(),address,prefix);
            } catch(IllegalArgumentException invalid) { return false; }
        }
    }
}
