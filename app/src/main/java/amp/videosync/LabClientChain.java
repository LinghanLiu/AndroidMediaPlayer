package amp.videosync;

import java.io.ByteArrayInputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import javax.security.auth.x500.X500Principal;

/** Strict explicit loopback-follower enrollment evidence; separate from TLS peer trust and leaf pin. */
public final class LabClientChain {
    private LabClientChain(){}
    public static X509Certificate[] verify(byte[] presented,byte[] caPin,PublicKey expected,X500Principal subject)
            throws GeneralSecurityException {
        if(presented==null||presented.length<1||presented.length>65536||caPin==null||caPin.length!=32)
            throw new GeneralSecurityException("Invalid client chain input");
        Collection<? extends Certificate> certificates=CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(presented));
        if(certificates.size()!=2)throw new GeneralSecurityException("Exact lab client chain required");
        Iterator<? extends Certificate> it=certificates.iterator();
        X509Certificate leaf=(X509Certificate)it.next(), ca=(X509Certificate)it.next();
        if(!MessageDigest.isEqual(caPin,MessageDigest.getInstance("SHA-256").digest(ca.getEncoded())))
            throw new GeneralSecurityException("Configured client issuer did not match");
        leaf.checkValidity();ca.checkValidity();
        boolean[] leafUsage=leaf.getKeyUsage(), caUsage=ca.getKeyUsage();
        List<String> eku=leaf.getExtendedKeyUsage();
        if(ca.getBasicConstraints()<0||caUsage==null||caUsage.length<6||!caUsage[5]
                ||!ca.getIssuerX500Principal().equals(ca.getSubjectX500Principal())
                ||!leaf.getIssuerX500Principal().equals(ca.getSubjectX500Principal())
                ||leaf.getBasicConstraints()>=0||leafUsage==null||leafUsage.length==0||!leafUsage[0]
                ||eku==null||eku.size()!=1||!eku.contains("1.3.6.1.5.5.7.3.2")
                ||!leaf.getSubjectX500Principal().equals(subject)||!"EC".equals(leaf.getPublicKey().getAlgorithm())
                ||!MessageDigest.isEqual(expected.getEncoded(),leaf.getPublicKey().getEncoded())
                ||leaf.hasUnsupportedCriticalExtension()||ca.hasUnsupportedCriticalExtension())
            throw new GeneralSecurityException("Invalid client chain constraints");
        ca.verify(ca.getPublicKey());leaf.verify(ca.getPublicKey());
        return new X509Certificate[]{leaf,ca};
    }
}

