package androidmediaplayer.playlist;

import java.io.*;

/** Internal boundary for an actual, trusted platform image decoder. */
public final class ImagePayload {
    public static final long MAX_BYTES = 25L * 1024 * 1024;
    public static final int MAX_AXIS = 8192;
    public static final long MAX_PIXELS = 16L * 1024 * 1024;
    public enum Format { PNG, JPEG }

    public interface Validator {
        Dimensions decode(File stagedFile, Format identifiedFormat) throws IOException;
    }

    /** A positive source size that exceeds the same fixed bounds, not a generic decode error. */
    public static final class DimensionsExceeded extends IOException {
        private static final long serialVersionUID = 1L;
        public final int width, height;
        private DimensionsExceeded(int width, int height) {
            super("Image dimensions exceed allowed decoding bounds");
            this.width = width;
            this.height = height;
        }
    }

    public static final class Dimensions {
        public final int width, height;
        public Dimensions(int width, int height) throws IOException {
            if (width <= 0 || height <= 0) throw new IOException("Invalid image dimensions");
            if (width > MAX_AXIS || height > MAX_AXIS || (long) width * height > MAX_PIXELS) {
                throw new DimensionsExceeded(width, height);
            }
            this.width = width;
            this.height = height;
        }
    }

    private ImagePayload() {}

    /** Input staged in our private store only; returns canonical bytes, never edits another file. */
    static long canonicalizeStagedJpeg(File payload,long receivedBytes) throws IOException {
        if(receivedBytes<4) return receivedBytes; // Existing strict inspect handles undersized formats.
        if(payload.length()!=receivedBytes) throw new IOException("Staged file size changed");
        final boolean jpeg;
        try(RandomAccessFile probe=new RandomAccessFile(payload,"r")) {
            jpeg=probe.readUnsignedShort()==0xffd8;
        }
        if(!jpeg) return receivedBytes;
        long canonical=JpegFraming.singleImageEnd(payload,receivedBytes);
        if(canonical==receivedBytes) return canonical;
        try(RandomAccessFile out=new RandomAccessFile(payload,"rw")) {
            out.setLength(canonical);
            out.getFD().sync();
        }
        return canonical;
    }

    static Format inspect(File file) throws IOException {
        long size = file.length();
        if (size < 4 || size > MAX_BYTES) throw new IOException("Unsupported image size");
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            int first = input.readInt();
            if (first == 0x89504e47) {
                if (size < 45 || input.readInt() != 0x0d0a1a0a) throw new IOException("Invalid PNG signature");
                inspectPng(input, size);
                return Format.PNG;
            }
            if ((first >>> 8) == 0x00ffd8ff) {
                inspectJpeg(input, size);
                return Format.JPEG;
            }
            throw new IOException("Unsupported still image format");
        }
    }

    private static void inspectJpeg(RandomAccessFile input, long size) throws IOException {
        input.seek(size - 2);
        if (input.readUnsignedShort() != 0xffd9) throw new IOException("Missing JPEG image terminator");
        // The actual platform decoder validates the image header/pixels with bounded dimensions.
    }

    private static void inspectPng(RandomAccessFile input, long size) throws IOException {
        boolean seenHeader = false, seenData = false;
        DimensionsExceeded oversized = null;
        byte[] buffer = new byte[16 * 1024];
        while (input.getFilePointer() + 12 <= size) {
            long length = input.readInt() & 0xffffffffL;
            int type = input.readInt();
            long start = input.getFilePointer();
            if (length > size - start - 4) throw new IOException("Truncated PNG chunk");
            if (type == 0x6163544c || type == 0x6663544c || type == 0x66644154) {
                throw new IOException("Animated PNG is not a static asset");
            }
            if (!seenHeader && (type != 0x49484452 || length != 13)) throw new IOException("Missing PNG IHDR");
            if (type == 0x49484452) {
                if (seenHeader || length != 13) throw new IOException("Invalid PNG IHDR");
                int width=input.readInt(), height=input.readInt();
                try { new Dimensions(width, height); }
                catch(DimensionsExceeded positiveOversize) { oversized=positiveOversize; }
                // Verify the bounded PNG container before reporting a size from
                // an otherwise corrupt or truncated header. No pixel decode here.
                input.seek(start);
                seenHeader = true;
            }
            if (type == 0x49444154 && length > 0) seenData = true;
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            for (int shift = 24; shift >= 0; shift -= 8) crc.update(type >>> shift);
            for (long remaining = length; remaining > 0;) {
                int count = (int) Math.min(remaining, buffer.length);
                input.readFully(buffer, 0, count);
                crc.update(buffer, 0, count);
                remaining -= count;
            }
            if ((input.readInt() & 0xffffffffL) != crc.getValue()) throw new IOException("Invalid PNG chunk checksum");
            if (type == 0x49454e44) {
                if (!seenData || length != 0 || input.getFilePointer() != size) {
                    throw new IOException("Invalid PNG terminator");
                }
                if(oversized!=null) throw oversized;
                return;
            }
        }
        throw new IOException("Missing PNG image terminator");
    }
}
