import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
public final class PbkdfCompat {
    public static void main(String[] args) throws Exception {
        String[] fixtures={"synthetic_ascii_2026!", "synthetic_\u4e2d\u6587_\u5bc6\u7801_2026",
            "synthetic_\ud83d\udd13_2026!", "synthetic_caf\u00e9_2026!", "synthetic_cafe\u0301_2026!",
            "synthetic_public_fixture_len_crossing_block_abcdefghijklmnopqrstuvwxyz_0123456789"};
        byte[] salt=new byte[16];
        for (int i=0;i<salt.length;i++) salt[i]=(byte)(3*i+1);
        for(int i=0;i<fixtures.length;i++) {
            char[] secret=fixtures[i].toCharArray();
            PBEKeySpec spec=new PBEKeySpec(secret,salt,600000,256);
            try {
                SecretKeyFactory f=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                byte[] out=f.generateSecret(spec).getEncoded();
                System.out.println(i+":"+Base64.getEncoder().encodeToString(out));
                Arrays.fill(out,(byte)0);
            } finally {spec.clearPassword();Arrays.fill(secret,'\0');}
        }
    }
}