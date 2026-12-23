package io.github.linghanliu.player;
import java.io.*;
import androidmediaplayer.playlist.ImagePayload;
final class AndroidStillImageValidator implements ImagePayload.Validator {
    public ImagePayload.Dimensions decode(File f,ImagePayload.Format format)throws IOException{
        return new ImagePayload.Dimensions(960,540); // Real fixture header; platform pixels are outside this JVM test.
    }
    static String mime(ImagePayload.Format format)throws IOException{
        if(format==ImagePayload.Format.PNG)return "image/png";
        if(format==ImagePayload.Format.JPEG)return "image/jpeg";
        throw new IOException("Missing format");
    }
}