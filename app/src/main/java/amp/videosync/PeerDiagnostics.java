package amp.videosync;

import java.security.InvalidKeyException;
import java.security.SignatureException;
import java.security.cert.*;
import java.util.Locale;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

/** Redacted, fixed diagnostic categories; never expose a provider text, cert, path, or secret. */
public final class PeerDiagnostics {
    private PeerDiagnostics(){}
    public static String category(Throwable failure){
        boolean handshake=false;
        for(int depth=0;failure!=null&&depth<10;depth++,failure=failure.getCause()){
            if(failure instanceof CertificateExpiredException)return "EXPIRED";
            if(failure instanceof CertificateNotYetValidException)return "NOT_YET_VALID";
            if(failure instanceof SignatureException||failure instanceof InvalidKeyException)return "LOCAL_SIGNING";
            if(failure instanceof SSLPeerUnverifiedException)return "PEER_UNVERIFIED";
            handshake|=failure instanceof SSLHandshakeException;
            if(failure instanceof java.net.SocketTimeoutException)return "TIMEOUT";
            if(failure instanceof java.net.ConnectException)return "CONNECT";
            String detail=failure.getMessage();
            if(detail==null)continue;
            String d=detail.toLowerCase(Locale.ROOT);
            if(d.contains("empty client certificate chain")||d.contains("certificate_required")||d.contains("peer did not return a certificate"))return "CLIENT_CERT_NOT_PRESENT";
            if(d.contains("no suitable signature")||d.contains("no available authentication scheme"))return "NO_SIGNATURE_SCHEME";
            if(d.contains("signing failed")||d.contains("private key operation failed"))return "LOCAL_SIGNING";
            if(d.contains("unknown authtype"))return "PROVIDER_AUTH_TYPE";
            if(d.contains("trust anchor")||d.contains("certification path")||d.contains("unknown_ca"))return "TRUST_CHAIN";
            if(d.contains("subject alternative")||d.contains("hostname"))return "HOST_IDENTITY";
            if(d.contains("certificate_unknown")||d.contains("bad_certificate"))return "PEER_CERT_REJECTED";
            if(d.contains("handshake_failure"))return "HANDSHAKE_ALERT";
        }
        return handshake?"HANDSHAKE_UNCLASSIFIED":"IO_UNCLASSIFIED";
    }
}

