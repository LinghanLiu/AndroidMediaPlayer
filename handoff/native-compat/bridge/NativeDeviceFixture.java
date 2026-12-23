
package amp.http;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class NativeDeviceFixture {
    private static char[] saved;
    private static byte[] savedSalt, savedExpected;
    private static byte[] salt(int n) {
       byte[] b=new byte[16];for(int j=0;j<b.length;j++)b[j]=(byte)(n+3*j);return b;
    }
    private static void run(int n,String test,String expectedBase64)throws Exception {
       char[] synthetic=test.toCharArray();
       byte[] s=salt(n), expected=Base64.getDecoder().decode(expectedBase64);
       long now=System.nanoTime();
       byte[] got=NativePasswordKdf.derive(synthetic,s,600000);
       long ended=System.nanoTime();
       if(!MessageDigest.isEqual(got,expected))throw new GeneralSecurityException("AArch64 public fixture mismatch");
       System.out.printf(java.util.Locale.ROOT,"PASS ARM64 synthetic client-wall %.1fms%n",(ended-now)/1_000_000.0);
       if(n==51) { saved=synthetic.clone();savedSalt=s.clone();savedExpected=expected.clone(); }
       Arrays.fill(synthetic,'\0');Arrays.fill(got,(byte)0);Arrays.fill(expected,(byte)0);
    }
    public static void main(String[] args)throws Exception {
       run(24,"\u0069\u006e\u0074\u0065\u0072\u006f\u0070\u002d\u0073\u0061\u006d\u0070\u006c\u0065\u002d\u0041\u0053\u0043\u0049\u0049\u002d\u0032\u0030\u0032\u0036\u0021","zRF6tnTDO0zk26s56aRjQtoQ66N57PNUu0usyiqb9ls=");
       run(51,"\u0069\u006e\u0074\u0065\u0072\u006f\u0070\u002d\u793a\u4f8b\u0301\u002d\ud83d\udd13\u002d\u0032\u0030\u0032\u0036\u0021","nufZEDFhkMNn73Giu4A1zIZ0Y82PtS6D2p25OCyb8j8=");
       run(73,"\u0069\u006e\u0074\u0065\u0072\u006f\u0070\u002d\u5496\u5561\u00e9\u002d\u0032\u0030\u0032\u0036\u0020\u0021","1PlGq4AecjfwScMdn8RwOqQP7b7eaCcaoFrgvOEFXGQ=");
       if(Arrays.asList(args).contains("android-reference-once")) {
          SecretKeyFactory factory=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
          PBEKeySpec spec=new PBEKeySpec(saved,savedSalt,600000,256);
          byte[] data=null;
          try {
             long now=System.nanoTime();
             data=factory.generateSecret(spec).getEncoded();
             if(!MessageDigest.isEqual(data,savedExpected))throw new GeneralSecurityException("Android JCA Unicode compatibility mismatch");
             System.out.printf(java.util.Locale.ROOT,"PASS Android %s Unicode parity, one %.1fms reference%n",factory.getProvider().getName(),(System.nanoTime()-now)/1_000_000.0);
          } finally { spec.clearPassword();if(data!=null)Arrays.fill(data,(byte)0); }
       }
       if(saved!=null) Arrays.fill(saved,'\0');
       if(savedExpected!=null) Arrays.fill(savedExpected,(byte)0);
    }
}
