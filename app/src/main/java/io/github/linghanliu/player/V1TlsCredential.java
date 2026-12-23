package io.github.linghanliu.player;

import android.content.Context;
import android.security.KeyChain;
import android.security.KeyChainException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Principal;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import javax.net.ServerSocketFactory;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Factory-granted HTTPS server identity. Never prompts or changes platform/browser trust. */
final class V1TlsCredential {
    private static final String SERVER_AUTH="1.3.6.1.5.5.7.3.1";
    private static final int DNS_SAN=2, IP_ADDRESS_SAN=7;

    static final class Endpoint {
        final String host;
        final ServerSocketFactory factory;
        private Endpoint(String host,ServerSocketFactory factory) { this.host=host; this.factory=factory; }
        String origin(int port) { return "https://"+host+":"+port; }
    }

    static Endpoint openGranted(Context context,String host,String alias) throws GeneralSecurityException {
        return openGrantedIdentity(context,canonicalHost(host),alias,DNS_SAN);
    }

    static Endpoint openGrantedPrivateIpv4(Context context,String host,String alias) throws GeneralSecurityException {
        return openGrantedIdentity(context,canonicalPrivateIpv4(host),alias,IP_ADDRESS_SAN);
    }

    private static Endpoint openGrantedIdentity(Context context,String host,String alias,int sanType) throws GeneralSecurityException {
        final PrivateKey key;
        final X509Certificate[] chain;
        try {
            key=KeyChain.getPrivateKey(context,alias);
            chain=KeyChain.getCertificateChain(context,alias);
        } catch(KeyChainException e) {
            throw new GeneralSecurityException("No granted HTTPS identity.",e);
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new GeneralSecurityException("HTTPS identity loading interrupted.",interrupted);
        }
        if(key==null || key.getEncoded()!=null ||
                !("RSA".equalsIgnoreCase(key.getAlgorithm()) || "EC".equalsIgnoreCase(key.getAlgorithm())))
            throw new GeneralSecurityException("A protected RSA or EC HTTPS identity is required.");
        return serverIdentity(host,key,chain,sanType);
    }

    static Endpoint server(String host,PrivateKey key,X509Certificate[] chain) throws GeneralSecurityException {
        return serverIdentity(canonicalHost(host),key,chain,DNS_SAN);
    }

    static Endpoint serverPrivateIpv4(String host,PrivateKey key,X509Certificate[] chain) throws GeneralSecurityException {
        return serverIdentity(canonicalPrivateIpv4(host),key,chain,IP_ADDRESS_SAN);
    }

    private static Endpoint serverIdentity(String host,PrivateKey key,X509Certificate[] chain,int sanType) throws GeneralSecurityException {
        validateChain(chain);
        if(!hasExactSan(chain[0],host,sanType))
            throw new GeneralSecurityException("The saved certificate has no exact SAN for the selected HTTPS address.");
        SSLContext ssl=SSLContext.getInstance("TLS");
        ssl.init(new KeyManager[]{new SingleServerIdentity(key,chain)},null,null);
        return new Endpoint(host,new ModernServerSockets(ssl.getServerSocketFactory()));
    }

    /** Supplies only the selected server certificate to JSSE; TLS and signing remain provider-owned. */
    private static final class SingleServerIdentity extends X509ExtendedKeyManager {
        private static final String NAME="management-server";
        private final PrivateKey key;
        private final X509Certificate[] chain;
        SingleServerIdentity(PrivateKey key,X509Certificate[] chain) {
            this.key=key; this.chain=chain.clone();
        }
        private boolean matches(String keyType) {
            if (keyType==null) return false;
            if ("RSA".equalsIgnoreCase(key.getAlgorithm())) return "RSA".equals(keyType);
            return "EC".equalsIgnoreCase(key.getAlgorithm()) &&
                ("EC".equals(keyType) || "EC_EC".equals(keyType) || "EC_RSA".equals(keyType));
        }
        @Override public String[] getServerAliases(String type,Principal[] issuers) {
            return matches(type)?new String[]{NAME}:null;
        }
        @Override public String chooseServerAlias(String type,Principal[] issuers,Socket socket) {
            return matches(type)?NAME:null;
        }
        @Override public String chooseEngineServerAlias(String type,Principal[] issuers,SSLEngine engine) {
            return matches(type)?NAME:null;
        }
        @Override public X509Certificate[] getCertificateChain(String alias) {
            return NAME.equals(alias)?chain.clone():null;
        }
        @Override public PrivateKey getPrivateKey(String alias) { return NAME.equals(alias)?key:null; }
        @Override public String[] getClientAliases(String type,Principal[] issuers) { return null; }
        @Override public String chooseClientAlias(String[] types,Principal[] issuers,Socket socket) { return null; }
    }

    static String canonicalHost(String value) {
        if(value==null || !value.equals(value.trim()) || value.length()>253)
            throw new IllegalArgumentException("A certificate hostname is required.");
        String host=value.toLowerCase(Locale.ROOT);
        String[] labels=host.split("\\.",-1);
        if(labels.length<2 || host.matches("[0-9.]+"))
            throw new IllegalArgumentException("A fully qualified certificate hostname is required.");
        for(String label:labels) {
            if(!label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))
                throw new IllegalArgumentException("A certificate DNS hostname with no wildcard is required.");
        }
        return host;
    }

    static String canonicalPrivateIpv4(String value) {
        InetAddress address=V1LanConfig.parsePrivate(value);
        if(address.isLoopbackAddress() || !address.getHostAddress().equals(value))
            throw new IllegalArgumentException("An exact RFC1918 private IPv4 address is required.");
        return address.getHostAddress();
    }

    private static boolean hasExactSan(X509Certificate cert,String host,int sanType) throws GeneralSecurityException {
        Collection<List<?>> alternatives=cert.getSubjectAlternativeNames();
        if(alternatives==null) return false;
        for(List<?> alt : alternatives) {
            if(alt.size()<2 || !Integer.valueOf(sanType).equals(alt.get(0)) || !(alt.get(1) instanceof String)) continue;
            String name=(String)alt.get(1);
            // Type-7 SAN strings are the X509Certificate API's textual form of iPAddress.
            // Never resolve names, accept a numerical dNSName, or fall back to the CN.
            if(sanType==IP_ADDRESS_SAN ? host.equals(name) : host.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private static void validateChain(Certificate[] chain) throws GeneralSecurityException {
        if(chain==null || chain.length==0 || !(chain[0] instanceof X509Certificate))
            throw new GeneralSecurityException("The server certificate chain is missing.");
        X509Certificate leaf=(X509Certificate)chain[0];
        if(leaf.getBasicConstraints()>=0)
            throw new GeneralSecurityException("The selected entry is a CA certificate, not a server identity.");
        List<String> use=leaf.getExtendedKeyUsage();
        if(use!=null && !use.contains(SERVER_AUTH))
            throw new GeneralSecurityException("The selected certificate is not valid for TLS server authentication.");
        boolean[] flags=leaf.getKeyUsage();
        if(flags!=null && (flags.length==0 || !flags[0]))
            throw new GeneralSecurityException("The server certificate does not allow digital signatures.");
        for(int i=0;i<chain.length;i++) {
            if(!(chain[i] instanceof X509Certificate))
                throw new GeneralSecurityException("The certificate chain must contain X.509 certificates.");
            X509Certificate current=(X509Certificate)chain[i];
            current.checkValidity();
            if(i+1<chain.length) {
                if(!(chain[i+1] instanceof X509Certificate))
                    throw new GeneralSecurityException("The certificate chain must contain X.509 certificates.");
                X509Certificate issuer=(X509Certificate)chain[i+1];
                if(!current.getIssuerX500Principal().equals(issuer.getSubjectX500Principal()) ||
                    issuer.getBasicConstraints()<0)
                    throw new GeneralSecurityException("The supplied issuer chain is invalid.");
                current.verify(issuer.getPublicKey());
            }
        }
        // Browser trust is independent: platform/client certificates are not installed or altered here.
    }

    private static final class ModernServerSockets extends ServerSocketFactory {
        private final ServerSocketFactory delegate;
        ModernServerSockets(ServerSocketFactory delegate) { this.delegate=delegate; }
        private ServerSocket secure(ServerSocket source) throws IOException {
            try {
                if(!(source instanceof SSLServerSocket)) throw new IOException("A TLS server socket was not available.");
                SSLServerSocket socket=(SSLServerSocket)source;
                List<String> protocols=new ArrayList<>();
                for(String protocol:socket.getSupportedProtocols())
                    if("TLSv1.3".equals(protocol) || "TLSv1.2".equals(protocol)) protocols.add(protocol);
                if(protocols.isEmpty()) throw new IOException("TLS 1.2 or 1.3 is required.");
                socket.setUseClientMode(false);
                socket.setEnabledProtocols(protocols.toArray(new String[0]));
                List<String> suites=new ArrayList<>();
                // KeyStore identity is signing-only: use the same provider suites except static RSA.
                for (String suite : socket.getEnabledCipherSuites())
                    if (!suite.startsWith("TLS_RSA_") && !suite.startsWith("SSL_RSA_")) suites.add(suite);
                if (suites.isEmpty()) throw new IOException("No ephemeral HTTPS ciphers are available.");
                socket.setEnabledCipherSuites(suites.toArray(new String[0]));
                return socket;
            } catch(IOException | RuntimeException failure) {
                try { source.close(); } catch(IOException ignored) { }
                throw failure;
            }
        }
        @Override public ServerSocket createServerSocket() throws IOException {
            return secure(delegate.createServerSocket());
        }
        @Override public ServerSocket createServerSocket(int port) throws IOException {
            return secure(delegate.createServerSocket(port));
        }
        @Override public ServerSocket createServerSocket(int port,int backlog) throws IOException {
            return secure(delegate.createServerSocket(port,backlog));
        }
        @Override public ServerSocket createServerSocket(int port,int backlog,InetAddress host) throws IOException {
            return secure(delegate.createServerSocket(port,backlog,host));
        }
    }
}

