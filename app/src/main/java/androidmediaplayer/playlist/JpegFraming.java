
package androidmediaplayer.playlist;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/** Bounded single-JPEG marker framing for a private upload staging file. Not a decoder. */
final class JpegFraming {
    static final int MAX_TAIL_BYTES=4096;
    private static final int SOI=0xd8, EOI=0xd9, SOS=0xda, DNL=0xdc, APP2=0xe2, TEM=0x01;

    static long singleImageEnd(File file,long size) throws IOException {
        if(size<4 || size>ImagePayload.MAX_BYTES) throw new IOException("JPEG upload size is out of bounds");
        try(FileInputStream input=new FileInputStream(file)) {
            Cursor c=new Cursor(input,size);
            if(c.next()!=0xff || c.next()!=SOI) throw new IOException("Missing JPEG SOI");
            boolean entropy=false,frame=false,scan=false;
            boolean[] frameComponent=new boolean[256];
            boolean[] scanComponent=new boolean[256];
            for(;;) {
                final boolean fromEntropy=entropy;
                int marker;
                if(entropy) {
                    do { while(c.next()!=0xff) { /* entropy-coded byte */ }
                         marker=markerAfterPrefix(c);
                    } while(marker==0 || marker==TEM || restart(marker));
                    entropy=false;
                } else {
                    if(c.next()!=0xff) throw new IOException("Missing JPEG marker prefix");
                    marker=markerAfterPrefix(c);
                    if(marker==TEM) continue;
                }
                if(marker==EOI) {
                    if(!frame || !scan) throw new IOException("JPEG has no image scan");
                    long end=c.position;
                    if(size-end>MAX_TAIL_BYTES) throw new IOException("JPEG trailing bytes exceed limit");
                    int previous=0;
                    while(c.position<size) {
                        int value=c.next();
                        if(previous==0xff && value==SOI) throw new IOException("Additional JPEG after EOI");
                        previous=value;
                    }
                    return end;
                }
                if(marker==SOI || marker<0xc0 || marker==0xff || restart(marker))
                    throw new IOException("Invalid standalone JPEG marker");
                int length=(c.next()<<8)|c.next();
                if(length<2) throw new IOException("Invalid JPEG segment length");
                int body=length-2;
                if(isFrame(marker)) {
                    if(frame || body<9) throw new IOException("Invalid or multiple JPEG frames");
                    c.skip(5); // Sample precision and coded height/width; platform decoder checks values.
                    int components=c.next();
                    if(components<1 || body!=6+3*components) throw new IOException("Invalid JPEG frame component extent");
                    for(int i=0;i<components;i++) {
                        int id=c.next();
                        if(frameComponent[id]) throw new IOException("Duplicate JPEG frame component");
                        frameComponent[id]=true;
                        c.skip(2); // Sampling and quantizer descriptors remain decoder-owned.
                    }
                    body=0;
                    frame=true;
                } else if(marker==SOS) {
                    if(!frame || body<6) throw new IOException("Invalid JPEG scan header");
                    int components=c.next();
                    if(components<1 || components>4 || body!=4+2*components)
                        throw new IOException("Invalid JPEG scan component extent");
                    java.util.Arrays.fill(scanComponent,false);
                    for(int i=0;i<components;i++) {
                        int id=c.next();
                        if(!frameComponent[id] || scanComponent[id]) throw new IOException("Invalid JPEG scan component selector");
                        scanComponent[id]=true;
                        c.skip(1); // Entropy table selectors remain decoder-owned.
                    }
                    c.skip(3); // Spectral and successive approximation parameters remain decoder-owned.
                    body=0;
                }
                if(marker==APP2 && body>=4) {
                    int identifier=(c.next()<<24)|(c.next()<<16)|(c.next()<<8)|c.next();
                    body-=4;
                    if(identifier==0x4d504600) throw new IOException("MPO/MPF is not a single JPEG");
                }
                if(marker==DNL && body!=2) throw new IOException("Invalid JPEG line count extent");
                c.skip(body); // APP/COM payloads may contain thumbnails or byte patterns resembling EOI.
                if(marker==SOS) {
                    scan=true;
                    entropy=true;
                } else if(marker==DNL && fromEntropy) {
                    // A Define Number of Lines segment can interrupt a scan.
                    entropy=true;
                }
            }
        }
    }

    private static int markerAfterPrefix(Cursor c) throws IOException {
        int marker;
        do { marker=c.next(); } while(marker==0xff);
        return marker;
    }

    private static boolean restart(int marker) { return marker>=0xd0 && marker<=0xd7; }

    private static boolean isFrame(int marker) {
        return marker>=0xc0 && marker<=0xcf && marker!=0xc4 && marker!=0xc8 && marker!=0xcc;
    }

    private static final class Cursor {
        private final FileInputStream input;
        private final long size;
        private final byte[] buffer=new byte[32*1024];
        private int offset,end;
        long position;

        Cursor(FileInputStream input,long size) { this.input=input; this.size=size; }

        private void refill() throws IOException {
            if(position>=size) throw new EOFException("JPEG is truncated or missing EOI");
            int count=input.read(buffer,0,(int)Math.min(buffer.length,size-position));
            if(count<=0) throw new EOFException("JPEG segment is truncated");
            offset=0;end=count;
        }

        int next() throws IOException {
            if(offset==end) refill();
            position++;
            return buffer[offset++]&0xff;
        }

        void skip(int count) throws IOException {
            if(count>size-position) throw new EOFException("JPEG segment exceeds the payload");
            while(count>0) {
                if(offset==end) refill();
                int part=Math.min(count,end-offset);
                offset+=part;position+=part;count-=part;
            }
        }
    }
}
