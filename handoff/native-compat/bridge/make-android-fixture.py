"""Make an Android shell-only public-vector test; does not connect to any device."""
from hashlib import pbkdf2_hmac
from pathlib import Path
import base64
root=Path(__file__).resolve().parent
samples=[
  ("interop-sample-ASCII-2026!",24),
  ("interop-示例́-🔓-2026!",51),
  ("interop-咖啡é-2026 !",73),
]
lines=[]
for secret,n in samples:
    salt=bytes((n+3*i)%256 for i in range(16))
    expected=base64.b64encode(pbkdf2_hmac("sha256",secret.encode("utf-8"),salt,600000,32)).decode()
    java=secret.encode("utf-16-be")
    value="".join("\\u"+java[i:i+2].hex() for i in range(0,len(java),2))
    lines.append('run('+str(n)+',"'+value+'","'+expected+'");')
src=r"""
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
       /* vector-insert */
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
"""
(root/"NativeDeviceFixture.java").write_text(src.replace("/* vector-insert */","\n       ".join(lines)),encoding="utf-8")