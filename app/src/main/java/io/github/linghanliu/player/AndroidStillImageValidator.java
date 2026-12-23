package io.github.linghanliu.player;

import android.graphics.Bitmap;
import androidmediaplayer.playlist.ImagePayload;
import java.io.File;
import java.io.IOException;

/** Upload + legacy validation uses the same bounded Android decode as playback. */
final class AndroidStillImageValidator implements ImagePayload.Validator {
    @Override public ImagePayload.Dimensions decode(File staged,ImagePayload.Format format) throws IOException {
        String mime=mime(format);
        try {
            int[] dimensions=AndroidStillImageDecoder.dimensions(staged,mime);
            Bitmap bitmap=AndroidStillImageDecoder.decode(staged,mime);
            try { return new ImagePayload.Dimensions(dimensions[0],dimensions[1]); }
            finally { bitmap.recycle(); }
        } catch(RuntimeException | OutOfMemoryError invalid) {
            throw new IOException("Android image validation failed",invalid);
        }
    }
    static String mime(ImagePayload.Format format) throws IOException {
        if(format==ImagePayload.Format.JPEG) return "image/jpeg";
        if(format==ImagePayload.Format.PNG) return "image/png";
        throw new IOException("Unrecognized still format");
    }
}