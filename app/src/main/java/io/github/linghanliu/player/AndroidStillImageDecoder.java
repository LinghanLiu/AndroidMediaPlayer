package io.github.linghanliu.player;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.os.Build;
import java.io.File;
import java.io.IOException;
import java.util.Locale;

/** Bounds untrusted JPEG/PNG before decode. No partial, animated or hardware bitmap is accepted. */
final class AndroidStillImageDecoder {
    static final long MAX_INPUT_BYTES=25L*1024*1024;
    private static final int MAX_SOURCE_SIDE=8192, MAX_DECODE_SIDE=2048;
    private static final long MAX_SOURCE_PIXELS=16L*1024*1024, MAX_DECODE_PIXELS=2L*1024*1024;
    static boolean supported() { return Build.VERSION.SDK_INT>=28; }

    static String mimeForName(String fileName) {
        if(fileName==null) return null;
        String lower=fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jpg")||lower.endsWith(".jpeg")?"image/jpeg":
            lower.endsWith(".png")?"image/png":null;
    }
    static Bitmap decode(File file,String mime) throws IOException {
        if(!supported()) throw new IOException("Still images require Android API 28 or higher.");
        return Api28.decode(file,mime,dimensions(file,mime));
    }

    /** Return encoded dimensions, not already EXIF-oriented or sampled dimensions. */
    static int[] dimensions(File file,String mime) throws IOException {
        if(!"image/jpeg".equals(mime) && !"image/png".equals(mime)) throw new IOException("Unsupported still image.");
        if(file==null || !file.isFile() || file.length()==0 || file.length()>MAX_INPUT_BYTES)
            throw new IOException("Still image is empty or exceeds its byte budget.");
        BitmapFactory.Options opt=new BitmapFactory.Options();
        opt.inJustDecodeBounds=true;
        BitmapFactory.decodeFile(file.getAbsolutePath(),opt);
        int w=opt.outWidth,h=opt.outHeight;
        if(!mime.equals(opt.outMimeType) || w<=0 || h<=0 || w>MAX_SOURCE_SIDE || h>MAX_SOURCE_SIDE ||
                (long)w*h>MAX_SOURCE_PIXELS) throw new IOException("Invalid image type or image dimensions.");
        return new int[]{w,h};
    }

    private static long estimate(int span,int sample) { return ((long)span+sample-1)/sample; }
    private static int sample(int w,int h) {
        int n=1;
        while(estimate(w,n)>MAX_DECODE_SIDE || estimate(h,n)>MAX_DECODE_SIDE ||
                estimate(w,n)*estimate(h,n)>MAX_DECODE_PIXELS) n*=2;
        return n;
    }

    /** Class loading remains isolated from API 26/27; ImageDecoder applies EXIF once. */
    private static final class Api28 {
        static Bitmap decode(File file,String mime,int[] original) throws IOException {
            Bitmap result;
            try {
                result=ImageDecoder.decodeBitmap(ImageDecoder.createSource(file),(decoder,info,ignored) -> {
                    int w=info.getSize().getWidth(),h=info.getSize().getHeight();
                    boolean matches=(w==original[0] && h==original[1]) || (w==original[1] && h==original[0]);
                    if(!mime.equals(info.getMimeType()) || info.isAnimated() || !matches)
                        throw new BadHeader();
                    decoder.setTargetSampleSize(sample(w,h));
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setOnPartialImageListener(error -> false);
                });
            } catch(BadHeader invalid) {
                throw new IOException("Image decoder format, animation or dimensions do not match.");
            } catch(OutOfMemoryError allocation) {
                throw new IOException("Image exceeds available decode resources",allocation);
            }
            int w=result.getWidth(),h=result.getHeight();
            if(w<=0 || h<=0 || w>MAX_DECODE_SIDE || h>MAX_DECODE_SIDE || (long)w*h>MAX_DECODE_PIXELS) {
                result.recycle();
                throw new IOException("Sampled image exceeds its pixel budget.");
            }
            return result;
        }
    }
    private static final class BadHeader extends RuntimeException {
        private static final long serialVersionUID=1L;
    }
}