package io.github.linghanliu.player;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class IjkLoopPolicy {
    private static final String VERIFIED_ASSET_SHA256 = "b87bfaa0280482cf640194d22d3ca8bf57572953c42defcc593816e9ca584e26";
    static final int VERIFIED_CYCLE_MS = 12000;

    // Run on the file I/O executor, never on the playback UI thread.
    static boolean isVerifiedAsset(File source) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (FileInputStream in = new FileInputStream(source)) {
                byte[] buffer = new byte[131072];
                for (int n; (n = in.read(buffer)) != -1;) md.update(buffer, 0, n);
            }
            byte[] expected = new byte[32];
            for (int i = 0; i < expected.length; i++)
                expected[i] = (byte)Integer.parseInt(VERIFIED_ASSET_SHA256.substring(2*i,2*i+2),16);
            return MessageDigest.isEqual(md.digest(), expected);
        } catch (NoSuchAlgorithmException unavailable) {
            return false;
        }
    }

    static int cycleMs(boolean repeatOne, boolean verifiedAsset) {
        return repeatOne && verifiedAsset ? VERIFIED_CYCLE_MS : 0;
    }

    private IjkLoopPolicy() {}
}
