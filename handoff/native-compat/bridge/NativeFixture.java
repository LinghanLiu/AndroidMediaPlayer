package amp.http;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class NativeFixture {
    private static byte[] reference(char[] p,byte[] salt,int iter)throws Exception {
        PBEKeySpec spec=new PBEKeySpec(p,salt,iter,256);
        try {return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();}
        finally {spec.clearPassword();}
    }
    private static void rejects(char[] password,byte[] salt,int it)throws Exception {
        try {
            byte[] out=NativePasswordKdf.derive(password,salt,it);
            Arrays.fill(out,(byte)0);
            throw new AssertionError("Invalid input accepted");
        } catch(GeneralSecurityException expected) { }
    }
    public static void main(String[] args)throws Exception {
        final byte[] salt=new byte[16];
        for(int i=0;i<salt.length;i++)salt[i]=(byte)(3*i+1);
        String[] examples={"synthetic_ascii_2026!", "synthetic_\u4e2d\u6587_\u5bc6\u7801_2026",
             "synthetic_\ud83d\udd13_2026!", "synthetic_caf\u00e9_2026!", "synthetic_cafe\u0301_2026!",
             "synthetic_public_fixture_len_crossing_block_abcdefghijklmnopqrstuvwxyz_0123456789"};
        for(int i=0;i<examples.length;i++) {
            char[] p=examples[i].toCharArray();
            long t=System.nanoTime();
            byte[] nativeValue=NativePasswordKdf.derive(p,salt,600000);
            long delta=System.nanoTime()-t;
            byte[] javaValue=reference(p,salt,600000);
            boolean correct=MessageDigest.isEqual(nativeValue,javaValue);
            Arrays.fill(nativeValue,(byte)0);Arrays.fill(javaValue,(byte)0);Arrays.fill(p,'\0');
            if(!correct)throw new AssertionError("Synthetic parity failed at index "+i);
            System.out.printf(java.util.Locale.ROOT,"PASS synthetic native parity %d, local Windows native %.1fms%n",i,delta/1_000_000.0);
        }
        rejects(new char[]{'a','\uD83D'},salt,600000);
        rejects(new char[]{'a','\uDD13'},salt,600000);
        rejects(new char[]{'a',0},salt,600000);
        rejects(new char[]{'a'},new byte[15],600000);
        rejects(new char[]{'a'},salt,599999);
        rejects(new char[]{'a'},salt,2000001);
        rejects(new char[129],salt,600000);
        byte[] bound=NativePasswordKdf.derive(examples[0].toCharArray(),salt,2_000_000);
        byte[] ref=reference(examples[0].toCharArray(),salt,2_000_000);
        if(!MessageDigest.isEqual(bound,ref))throw new AssertionError("Upper accepted record cost incompatible");
        Arrays.fill(bound,(byte)0);Arrays.fill(ref,(byte)0);
        System.out.println("Native bridge functional: 7 valid synthetic comparisons, 7 invalid rejections; no app account read or changed.");
    }
}