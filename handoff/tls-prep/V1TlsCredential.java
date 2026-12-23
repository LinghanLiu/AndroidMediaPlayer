package io.github.linghanliu.player;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import javax.net.ServerSocketFactory;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Future provisioned HTTPS deployment helper; never generates/imports a trust root. */
final class V1TlsCredential {
    private static final int MAX_BYTES=1024*1024;
    private static final String SERVER_AUTH="1.3.6.1.5.5.7.3.1";

    static final class Endpoint {
        final String host;
        final ServerSocketFactory factory;
        private Endpoint(String host,ServerSocketFactory factory) { this.host=host; this.factory=factory; }
        String origin(int port) { return "https://"+host+":"+port; }
    }

    /**
     * Accepts only a caller-provisioned PKCS#12 with one matching server identity. Owns and clears
     * the password array. The caller owns the supplied stream. No provider bypass or HTTP fallback.
     */
    static Endpoint load(InputStream p12,char[] password,String originHost,InetAddress binding)
            throws IOException,GeneralSecurityException {
        if(password==null) throw new IllegalArgumentException("A PKCS#12 password is required.");
        try {
            if(p12==null || binding==null || binding.isAnyLocalAddress() || binding.isMulticastAddress())
                throw new IllegalArgumentException("An explicit assigned binding address and PKCS#12 file are required.");
            String host=canonicalHost(originHost);
            boolean numeric=host.matches("[0-9.]+");
            if(numeric && !host.equals(binding.getHostAddress()))
                throw new IllegalArgumentException("The HTTPS IP must match the explicitly assigned listener IP.");
            KeyStore source=KeyStore.getInstance("PKCS12");
            source.load(new Limited(p12),password);
            PrivateKey key=null;
            Certificate[] chain=null;
            for(Enumeration<String> ids=source.aliases();ids.hasMoreElements();) {
                String alias=ids.nextElement();
                if(!source.isKeyEntry(alias)) continue;
                Certificate cert=source.getCertificate(alias);
                if(!(cert instanceof X509Certificate) || !hasExactSan((X509Certificate)cert,host,numeric)) continue;
                Certificate[] supplied=source.getCertificateChain(alias);
                validateChain(supplied);
                Key candidate=source.getKey(alias,password);
                if(!(candidate instanceof PrivateKey)) continue;
                if(key!=null) throw new GeneralSecurityException("Multiple private-key entries match the requested HTTPS host.");
                key=(PrivateKey)candidate;
                chain=supplied;
            }
            if(key==null) throw new GeneralSecurityException("No valid server key has an exact SAN for the requested HTTPS host.");

            KeyStore selected=KeyStore.getInstance("PKCS12");
            selected.load(null,password);
            selected.setKeyEntry("management-server",key,password,chain);
            KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            km.init(selected,password);
            SSLContext ssl=SSLContext.getInstance("TLS");
            ssl.init(km.getKeyManagers(),null,null);
            return new Endpoint(host,new ModernServerSockets(ssl.getServerSocketFactory()));
        } finally { Arrays.fill(password,'\0'); }
    }

    private static String canonicalHost(String value) {
        if(value==null || !value.equals(value.trim()) || value.length()>253)
            throw new IllegalArgumentException("Enter a host name without scheme, spaces or port.");
        String host=value.toLowerCase(Locale.ROOT);
        if(host.matches("[0-9.]+")) {
            String[] parts=host.split("\\.",-1);
            if(parts.length==4) {
                for(String p:parts) {
                    if(!p.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(p)>255)
                        throw new IllegalArgumentException("Use a canonical numeric IPv4 address.");
                }
                return host;
            }
            throw new IllegalArgumentException("Use a canonical numeric IPv4 address.");
        }
        String[] labels=host.split("\\.",-1);
        if(labels.length<2) throw new IllegalArgumentException("Use an exact fully qualified certificate DNS name.");
        for(String label:labels) {
            if(!label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))
                throw new IllegalArgumentException("Use an ASCII DNS host name with no wildcard.");
        }
        return host;
    }

    private static boolean hasExactSan(X509Certificate cert,String host,boolean numeric)
            throws GeneralSecurityException {
        Collection<List<?>> alternatives=cert.getSubjectAlternativeNames();
        if(alternatives==null) return false;
        for(List<?> alt:alternatives) {
            if(alt.size()<2 || !(alt.get(0) instanceof Integer)) continue;
            int kind=(Integer)alt.get(0);
            Object value=alt.get(1);
            if(!numeric && kind==2 && value instanceof String && host.equalsIgnoreCase((String)value)) return true;
            if(numeric && kind==7) {
                if(value instanceof String && host.equals(value)) return true;
                if(value instanceof byte[] && ((byte[])value).length==4) {
                    try { if(host.equals(InetAddress.getByAddress((byte[])value).getHostAddress())) return true; }
                    catch(IOException invalid) { throw new GeneralSecurityException("Invalid IP subject alternative name."); }
                }
            }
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

    private static final class Limited extends InputStream {
        private final InputStream source;
        private int accepted;
        Limited(InputStream source) { this.source=source; }
        @Override public int read() throws IOException {
            int value=source.read();
            if(value>=0 && ++accepted>MAX_BYTES) throw new IOException("PKCS#12 exceeds the 1 MiB import limit.");
            return value;
        }
        @Override public int read(byte[] bytes,int offset,int count) throws IOException {
            if(count==0) return 0;
            int actual=source.read(bytes,offset,Math.min(count,MAX_BYTES+1-accepted));
            if(actual>0 && (accepted+=actual)>MAX_BYTES)
                throw new IOException("PKCS#12 exceeds the 1 MiB import limit.");
            return actual;
        }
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
