package io.github.linghanliu.player;

import android.content.Context;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;
import android.view.Surface;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;

import tv.danmaku.ijk.media.player.IjkMediaPlayer;

/** Shared controls for the bundled engines and Android's native MediaPlayer. */
interface PlaybackEngine {
    interface Listener { void onReady(); void onError(String message); void onDecoder(String name); }
    void prepare(File file, Surface surface, boolean playWhenReady);
    void play();
    void pause();
    void stop();
    void seekTo(long positionMs);
    void setVolume(float volume);
    long getPosition();
    boolean isReady();
    String getModeName();
    String getStats();
    long getRenderedFrames();
    long getDroppedFrames();
    void release();
    default void samplePerformance(io.github.linghanliu.player.performance.PlayerPerformanceMonitor m) {
        m.engine(getModeName(),"unavailable",-1,-1);
    }

    static PlaybackEngine create(Context context, int mode, Listener listener, boolean verifiedAsset) {
        switch (mode) {
            case 1: return new IjkEngine(listener, verifiedAsset);
            case 2: return new ExoEngine(context, listener, true);
            case 3: return new SystemEngine(context, listener);
            default: return new ExoEngine(context, listener, false);
        }
    }

    final class ExoEngine implements PlaybackEngine {
        private final Context context;
        private final Listener listener;
        private final boolean requestedAsync;
        private ExoPlayer player;
        private Surface surface;
        private File file;
        private boolean playWhenReady, ready, fallback;
        private String decoder = "等待解码器";

        ExoEngine(Context context, Listener listener, boolean async) {
            this.context=context; this.listener=listener; requestedAsync=async;
        }
        @Override public void prepare(File file, Surface surface, boolean playWhenReady) {
            this.file=file; this.surface=surface; this.playWhenReady=playWhenReady; create(false);
        }
        private void create(boolean syncFallback) {
            DefaultRenderersFactory factory=new DefaultRenderersFactory(context);
            if(requestedAsync&&!syncFallback) factory.forceEnableMediaCodecAsynchronousQueueing();
            else if(syncFallback) factory.forceDisableMediaCodecAsynchronousQueueing();
            ExoPlayer p=new ExoPlayer.Builder(context,factory).build(); player=p;
            p.addAnalyticsListener(new AnalyticsListener(){
                @Override public void onVideoDecoderInitialized(EventTime time,String name,long timestamp,long duration){
                    if(player==p){decoder=name;listener.onDecoder(name);}
                }
            });
            p.addListener(new Player.Listener(){
                @Override public void onPlaybackStateChanged(int state){
                    if(player==p&&state==Player.STATE_READY){ready=true;listener.onReady();}
                }
                @Override public void onPlayerError(PlaybackException e){
                    if(player!=p)return;
                    if(requestedAsync&&!fallback&&!syncFallback){
                        fallback=true; p.release(); player=null; decoder="异步队列失败，回退同步"; create(true);
                    }else listener.onError(e.getErrorCodeName()+" "+e.getMessage());
                }
            });
            p.setVideoSurface(surface);
            p.setRepeatMode(Player.REPEAT_MODE_ONE);
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(file))); p.setPlayWhenReady(playWhenReady); p.prepare();
        }
        @Override public void play(){playWhenReady=true;if(player!=null)player.play();}
        @Override public void pause(){playWhenReady=false;if(player!=null)player.pause();}
        @Override public void stop(){playWhenReady=false;if(player!=null){player.pause();player.seekTo(0);}}
        @Override public void seekTo(long ms){if(player!=null&&player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))player.seekTo(Math.max(0,ms));}
        @Override public void setVolume(float v){if(player!=null)player.setVolume(v);}
        @Override public long getPosition(){return player==null?0:player.getCurrentPosition();}
        @Override public boolean isReady(){return ready;}
        @Override public String getModeName(){return fallback?"ExoPlayer（Media3 异步→同步兼容）":requestedAsync?"ExoPlayer（Media3 强制异步）":"ExoPlayer（Media3 默认）";}
        @Override public String getStats(){
            if(player==null)return decoder;
            DecoderCounters c=player.getVideoDecoderCounters();
            if(c==null)return decoder;
            c.ensureUpdated(); return decoder+"  累计渲染 "+c.renderedOutputBufferCount+"  丢帧 "+c.droppedBufferCount;
        }
        @Override public long getRenderedFrames(){if(player==null)return 0;DecoderCounters c=player.getVideoDecoderCounters();if(c==null)return 0;c.ensureUpdated();return c.renderedOutputBufferCount;}
        @Override public long getDroppedFrames(){if(player==null)return 0;DecoderCounters c=player.getVideoDecoderCounters();if(c==null)return 0;c.ensureUpdated();return c.droppedBufferCount;}
        @Override public void release(){if(player!=null){player.release();player=null;}ready=false;}
    }

    final class IjkEngine implements PlaybackEngine {
        private final Listener listener;
        private IjkMediaPlayer player;
        private boolean ready, playWhenReady;
        private final boolean verifiedAsset;
        private volatile String selectedCodec="unavailable";
        IjkEngine(Listener listener, boolean verifiedAsset){
            this.listener=listener;
            this.verifiedAsset=verifiedAsset;
        }
        @Override public void prepare(File file,Surface surface,boolean play){
            playWhenReady=play;
            IjkMediaPlayer p=new IjkMediaPlayer();player=p;

            p.native_setLogLevel(IjkMediaPlayer.IJK_LOG_INFO);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,"mediacodec-all-videos",1);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,"mediacodec-hevc",1);
            p.setOnMediaCodecSelectListener((mp,mime,profile,level)->{
                if("video/hevc".equalsIgnoreCase(mime)){
                    String hardware=hardwareHevc();if(hardware!=null){selectedCodec=hardware;return hardware;}
                }
                return IjkMediaPlayer.DefaultMediaCodecSelector.sInstance.onMediaCodecSelect(mp,mime,profile,level);
            });
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,"start-on-prepared",0);
            p.setSurface(surface);
            try { p.setDataSource(file.getAbsolutePath()); }
            catch (IOException e) { listener.onError(e.toString()); return; }
            // The current app repeats the one bundled clip, not a playlist.
            final boolean repeatOne = true;
            p.setLooping(repeatOne);
            int cycleMs = IjkLoopPolicy.cycleMs(repeatOne, verifiedAsset);
            if (cycleMs > 0)
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "ijk-continuous-loop-ms", cycleMs);
            p.setOnPreparedListener(mp->{if(player!=p)return;ready=true;if(playWhenReady)p.start();listener.onReady();});
            p.setOnErrorListener((mp,what,extra)->{if(player==p)listener.onError("IJK "+what+" / "+extra);return true;});
            p.prepareAsync();
        }
        private static String hardwareHevc(){
            android.media.MediaCodecList codecs=new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            for(android.media.MediaCodecInfo info:codecs.getCodecInfos()){
                if(info.isEncoder())continue;boolean hevc=false;
                for(String type:info.getSupportedTypes())if("video/hevc".equalsIgnoreCase(type)){hevc=true;break;}
                if(!hevc)continue;
                if(Build.VERSION.SDK_INT>=29){if(info.isHardwareAccelerated())return info.getName();}
                else {String n=info.getName().toLowerCase(Locale.US);if(!n.startsWith("omx.google.")&&!n.startsWith("c2.android."))return info.getName();}
            }
            return null;
        }
        @Override public void play(){playWhenReady=true;if(ready&&player!=null)player.start();}
        @Override public void pause(){playWhenReady=false;if(ready&&player!=null)player.pause();}
        @Override public void samplePerformance(io.github.linghanliu.player.performance.PlayerPerformanceMonitor m) {
            IjkMediaPlayer p=player;
            if(p!=null&&ready) {
                int type=p.getVideoDecoder();
                m.engine("IJK",type==IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC?selectedCodec:
                    type==IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC?"FFmpeg software":"unavailable",
                    p.getVideoDecodeFramesPerSecond(),p.getVideoOutputFramesPerSecond());
            }
        }
        @Override public void stop(){playWhenReady=false;if(ready&&player!=null){player.pause();player.seekTo(0);}}
        @Override public void seekTo(long ms){if(ready&&player!=null)player.seekTo(ms);}
        @Override public void setVolume(float v){if(player!=null)player.setVolume(v,v);}
        @Override public long getPosition(){return ready&&player!=null?player.getCurrentPosition():0;}
        @Override public boolean isReady(){return ready;}
        @Override public String getModeName(){return "IJKPlayer";}
        @Override public String getStats(){
            if(player==null||!ready)return "正在准备 IJKPlayer";
            int type=player.getVideoDecoder();String path=type==IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC?"MediaCodec":type==IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC?"FFmpeg 软解":"等待解码器";
            return String.format(Locale.US,"%s  解码 %.1f  输出 %.1f fps",path,player.getVideoDecodeFramesPerSecond(),player.getVideoOutputFramesPerSecond());
        }
        @Override public long getRenderedFrames(){return 0;}
        @Override public long getDroppedFrames(){return 0;}
        @Override public void release(){if(player!=null){player.release();player=null;}ready=false;}
    }

    final class SystemEngine implements PlaybackEngine {
        private final Context context;
        private final Listener listener;
        private MediaPlayer player;
        private boolean ready, playWhenReady;
        private static final class FileSource extends MediaDataSource {
            private final RandomAccessFile file;
            FileSource(File source) throws IOException { file = new RandomAccessFile(source, "r"); }

            @Override public synchronized int readAt(long position, byte[] buffer, int offset, int size)
                    throws IOException {
                file.seek(position);
                return file.read(buffer, offset, size);
            }
            @Override public synchronized long getSize() throws IOException { return file.length(); }
            @Override public synchronized void close() throws IOException { file.close(); }
        }

        SystemEngine(Context context,Listener listener){this.context=context;this.listener=listener;}
        @Override public void prepare(File file,Surface surface,boolean play){
            playWhenReady=play;MediaPlayer p=new MediaPlayer();player=p;
            try{
                // The RK3528 path overload selects Rockit, which forces AFBC even
                // when the surface asks for linear buffers. Keep Android MediaPlayer
                // and give it the same file through its random-access API.
                if (Rk3528VideoInput.isRequired()) p.setDataSource(new FileSource(file));
                else p.setDataSource(file.getAbsolutePath());
                p.setSurface(surface);
                p.setLooping(true);p.setVolume(1f,1f);
                p.setOnPreparedListener(mp->{if(player!=p)return;ready=true;if(playWhenReady)p.start();listener.onReady();});
                p.setOnErrorListener((mp,what,extra)->{if(player==p)listener.onError("System MediaPlayer "+what+" / "+extra);return true;});
                p.prepareAsync();
            }catch(IOException e){listener.onError(e.toString());}
        }
        @Override public void play(){playWhenReady=true;if(ready&&player!=null)player.start();}
        @Override public void pause(){playWhenReady=false;if(ready&&player!=null&&player.isPlaying())player.pause();}
        @Override public void stop(){playWhenReady=false;if(ready&&player!=null){if(player.isPlaying())player.pause();player.seekTo(0);}}
        @Override public void seekTo(long ms){if(ready&&player!=null)player.seekTo((int)Math.max(0,ms));}
        @Override public void setVolume(float v){if(player!=null)player.setVolume(v,v);}
        @Override public long getPosition(){return ready&&player!=null?player.getCurrentPosition():0;}
        @Override public boolean isReady(){return ready;}
        @Override public String getModeName(){return "SystemPlayer（Android MediaPlayer）";}
        @Override public String getStats(){
            if(!ready||player==null)return "正在准备 Android MediaPlayer";
            String result="系统解码器指标不可用";
            if(Build.VERSION.SDK_INT>=26){
                try{PersistableBundle b=player.getMetrics();String codec=b.getString("android.media.mediaplayer.video.codec");if(codec!=null)result=codec;}catch(Exception ignored){}
            }
            return result;
        }
        @Override public long getRenderedFrames(){return 0;}
        @Override public long getDroppedFrames(){return 0;}
        @Override public void release(){if(player!=null){player.release();player=null;}ready=false;}
    }
}
