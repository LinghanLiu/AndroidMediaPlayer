package amp.http;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/** Official native KDF binding; no reuse of verifier results or password storage. */
final class NativePasswordKdf {
    private static final int SALT_BYTES=16, KEY_BYTES=32, MIN_COST=600_000, MAX_COST=2_000_000;
    private static final boolean AVAILABLE=loadNative();
    private static boolean loadNative() {
        try {
            System.loadLibrary("amp_password_native");
            return true;
        } catch(LinkageError | SecurityException unavailable) {
            return false;
        }
    }

    static byte[] deriveIfAvailable(char[] password,byte[] salt,int iterations) {
        if(!AVAILABLE) return null;
        try {return derive(password,salt,iterations);}
        catch(GeneralSecurityException | LinkageError | RuntimeException olderOrUnavailable) {return null;}
    }
    private NativePasswordKdf() {}

    static byte[] derive(char[] password,byte[] salt,int iterations) throws GeneralSecurityException {
        if(password==null || password.length<1 || password.length>128 || salt==null ||
                salt.length!=SALT_BYTES || iterations<MIN_COST || iterations>MAX_COST)
            throw new GeneralSecurityException("Invalid password verification inputs");
        // Do not use JNI's modified UTF-8 or a platform-default charset.
        for(int i=0;i<password.length;i++) {
            char c=password[i];
            if(Character.isISOControl(c)) throw new GeneralSecurityException("Invalid password encoding");
            if(Character.isHighSurrogate(c)) {
                if(++i>=password.length || !Character.isLowSurrogate(password[i]))
                    throw new GeneralSecurityException("Invalid password encoding");
            } else if(Character.isLowSurrogate(c)) throw new GeneralSecurityException("Invalid password encoding");
        }
        ByteBuffer buffer=ByteBuffer.allocate(password.length*3);
        try {
            encodeUtf8(password,buffer);
            byte[] key=deriveNative(buffer.array(),buffer.position(),salt,iterations);
            if(key==null || key.length!=KEY_BYTES) {
                if(key!=null) Arrays.fill(key,(byte)0);
                throw new GeneralSecurityException("Native password verification failed");
            }
            return key;
        } catch (CharacterCodingException ex) {
            throw new GeneralSecurityException("Invalid password encoding",ex);
        } finally {
            Arrays.fill(buffer.array(),(byte)0);
        }
    }

    private static void encodeUtf8(char[] password,ByteBuffer buffer) throws CharacterCodingException {
        java.nio.charset.CharsetEncoder enc=StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        CoderResult result=enc.encode(CharBuffer.wrap(password),buffer,true);
        if(!result.isUnderflow()) result.throwException();
        result=enc.flush(buffer);
        if(!result.isUnderflow()) result.throwException();
    }

    private static native byte[] deriveNative(byte[] utf8,int utf8Length,byte[] salt,int iterations);
}