package io.github.linghanliu.player;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.os.Build;
import androidmediaplayer.playlist.ImagePayload;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;

/** Bounds untrusted JPEG/PNG before decode. No partial, animated or hardware bitmap is accepted. */
final class AndroidStillImageDecoder {
    static final long MAX_INPUT_BYTES=25L*1024*1024;
    private static final int MAX_DECODE_SIDE=3840;
    private static final long MAX_DECODE_PIXELS=3840L*2160L;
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

    /** Fast single-pass in-memory decode for DLNA/AirPlay remote photos (zero disk I/O). */
    static Bitmap decodeBytes(byte[] data, String mime) throws IOException {
        if (!supported()) throw new IOException("Still images require Android API 28 or higher.");
        if (data == null || data.length == 0 || data.length > 32L * 1024L * 1024L) {
            throw new IOException("Remote still image is empty or exceeds its byte budget.");
        }
        return Api28.decodeBytes(data);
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
        if(!mime.equals(opt.outMimeType)) throw new IOException("Image MIME does not match its content.");
        ImagePayload.Dimensions bounds=new ImagePayload.Dimensions(w,h);
        return new int[]{bounds.width,bounds.height};
    }

    /** Compute exact proportional target dimensions within 4K UHD budget (avoids crude 1/2 or 1/4 power-of-2 blur). */
    private static int[] targetSize(int w, int h) {
        if (w <= 0 || h <= 0) return new int[]{1, 1};
        double scale = 1.0;
        if (w > MAX_DECODE_SIDE) scale = Math.min(scale, (double) MAX_DECODE_SIDE / w);
        if (h > MAX_DECODE_SIDE) scale = Math.min(scale, (double) MAX_DECODE_SIDE / h);
        double pixels = (double) w * h * scale * scale;
        if (pixels > MAX_DECODE_PIXELS) {
            scale *= Math.sqrt((double) MAX_DECODE_PIXELS / pixels);
        }
        if (scale >= 0.999) return null; // Decode at 100% native resolution
        int tw = Math.max(1, (int) Math.floor(w * scale));
        int th = Math.max(1, (int) Math.floor(h * scale));
        return new int[]{tw, th};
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
                    int[] dst = targetSize(w, h);
                    if (dst != null) decoder.setTargetSize(dst[0], dst[1]);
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
            return ensureArgb8888(result);
        }

        static Bitmap decodeBytes(byte[] data) throws IOException {
            Bitmap result;
            try {
                result = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data)), (decoder, info, ignored) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    if (w <= 0 || h <= 0) throw new BadHeader();
                    int[] dst = targetSize(w, h);
                    if (dst != null) decoder.setTargetSize(dst[0], dst[1]);
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setOnPartialImageListener(error -> false);
                });
            } catch (BadHeader invalid) {
                throw new IOException("Remote image dimensions are invalid.");
            } catch (OutOfMemoryError allocation) {
                throw new IOException("Remote image exceeds available decode resources", allocation);
            }
            if (result.getWidth() <= 0 || result.getHeight() <= 0) {
                result.recycle();
                throw new IOException("Decoded remote image is empty.");
            }
            return ensureArgb8888(result);
        }

        /** Convert 16-bit PNG (RGBA_F16) or other non-8-bit configs to sRGB ARGB_8888 for OpenGL ES 2.0 compatibility. */
        private static Bitmap ensureArgb8888(Bitmap src) throws IOException {
            if (src.getConfig() == Bitmap.Config.ARGB_8888) return src;
            Bitmap converted = null;
            try {
                converted = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(converted);
                canvas.drawBitmap(src, 0f, 0f, null);
                src.recycle();
                return converted;
            } catch (OutOfMemoryError | RuntimeException e) {
                if (converted != null) converted.recycle();
                src.recycle();
                throw new IOException("Failed to convert still image to ARGB_8888", e);
            }
        }
    }
    private static final class BadHeader extends RuntimeException {
        private static final long serialVersionUID=1L;
    }
}