package io.github.linghanliu.player;

import android.content.Context;
import io.github.linghanliu.player.performance.PlayerPerformanceMonitor;
import static io.github.linghanliu.player.performance.PlayerPerformanceMonitor.*;
import io.github.linghanliu.player.input.VideoFrameSource;
import io.github.linghanliu.player.input.SurfaceTextureVideoInput;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.opengles.GL10;

/** Both decoder inputs feed the same external OES texture and mesh shader. */
final class WarpGLView extends GLSurfaceView implements GLSurfaceView.Renderer {
    interface SurfaceListener { void onSurfaceReady(Surface surface,Runnable releasePrevious); }

    private static final String VIDEO_VERTEX =
            "attribute vec2 aPosition; attribute vec2 aUv; attribute float aBrightness; " +
            "uniform mat4 uTextureMatrix; varying vec2 vUv; varying float vBrightness; " +
            "void main(){ gl_Position=vec4(aPosition,0.0,1.0); " +
            "vUv=(uTextureMatrix*vec4(aUv,0.0,1.0)).xy; vBrightness=aBrightness; }";
    private static final String VIDEO_FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; uniform samplerExternalOES uTexture; " +
            "varying vec2 vUv; varying float vBrightness; " +
            "void main(){ vec4 c=texture2D(uTexture,vUv); gl_FragColor=vec4(c.rgb*vBrightness,1.0); }";
    // Four subpixel samples in source UV space of each output pixel. Keep all
    // mesh, brightness and geometry AA processing in the existing video draw.
    private static final String VIDEO_FRAGMENT_FILTER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#extension GL_OES_standard_derivatives : require\n" +
            "precision highp float; uniform samplerExternalOES uTexture; " +
            "varying highp vec2 vUv; varying mediump float vBrightness; " +
            "void main(){ vec2 x=.25*dFdx(vUv); vec2 y=.25*dFdy(vUv); " +
            "vec3 c=texture2D(uTexture,vUv-x-y).rgb+texture2D(uTexture,vUv+x-y).rgb+ " +
            "texture2D(uTexture,vUv-x+y).rgb+texture2D(uTexture,vUv+x+y).rgb; " +
            "gl_FragColor=vec4(.25*c*vBrightness,1.0); }";
    private static final String LINE_VERTEX =
            "attribute vec2 aPosition; uniform float uPointSize; " +
            "void main(){ gl_Position=vec4(aPosition,0.0,1.0); gl_PointSize=uPointSize; }";
    private static final String LINE_FRAGMENT =
            "precision mediump float; uniform vec4 uColor; " +
            "void main(){ gl_FragColor=uColor; }";

    private final int displayWidth, displayHeight;
    private final SurfaceListener listener;
    private final PlayerPerformanceMonitor metrics;
    private volatile WarpGrid grid;
    private volatile boolean gridVisible = true;
    private volatile boolean editMode;
    private volatile int selectedPoint;
    private int videoProgram, lineProgram, textureId;
    private final AtomicBoolean frameAvailable = new AtomicBoolean();
    private VideoFrameSource input;
    private final boolean useImageReader, useFences, textureCache, nativeRelease, filterRequested, edgeAA;
    private final String requestedScale;
    private final int consumerWidth,consumerHeight;
    private boolean hasVideoFrame;
    private final float[] textureMatrix = new float[16];
    private int bufferColumns=-1, bufferRows=-1;
    private FloatBuffer vertexData,lineData,handlesData;
    private static final int VERTEX_STRIDE=6*Float.BYTES;
    private int coverageHandle;
    private int[] perimeter;
    private int vbo,ibo,positionHandle,uvHandle,brightnessHandle,samplerHandle,matrixHandle;
    private WarpGrid uploadedGrid;
    private final boolean bypass;
    private final String p0;
    private final ByteBuffer diagnosticPixel=ByteBuffer.allocateDirect(4);
    private int mrtFramebuffer, mrtColor, staticTexture, destinationWidth, destinationHeight, p0Batches;
    private boolean staticRgba(){return "T02".equals(p0)||"T03".equals(p0);}
    private boolean heldImage(){return "T04".equals(p0);}
    private boolean texturePattern(){return "ST_CANVAS".equals(p0);}
    private final android.os.Handler patternHandler=new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable patternLoop;
    private void startPattern(android.view.Surface s){
        patternLoop=new Runnable(){
            int n;
            public void run(){
                if(!s.isValid()||!isAttachedToWindow())return;
                try{
                    android.graphics.Canvas c=s.lockCanvas(null);
                    try{
                        c.drawColor((n&1)==0?0xff204080:0xff702010);
                        android.graphics.Paint paint=new android.graphics.Paint();
                        paint.setColor((n&1)==0?0xff30dd40:0xff30aaf0);
                        c.drawRect(c.getWidth()/4f,c.getHeight()/4f,c.getWidth()*3/4f,c.getHeight()*3/4f,paint);
                        n++;
                    }finally{s.unlockCanvasAndPost(c);}
                }catch(RuntimeException e){android.util.Log.w("AmpP0","Synthetic producer failure",e);return;}
                patternHandler.postDelayed(this,370);
            }
        };
        patternHandler.post(patternLoop);
    }
    private boolean offscreen(){return staticRgba()||heldImage()||"T08".equals(p0)||"T09".equals(p0);}
    private boolean isolated(){return staticRgba()||heldImage();}
    private final WarpGrid flatGrid;
    private java.nio.ShortBuffer triangleData;
    private int triangleCount, lineVertexCount;

    WarpGLView(Context context, int displayWidth, int displayHeight, WarpGrid grid,
               PlayerPerformanceMonitor metrics, String requestedInput, String scale, boolean allowUnqualifiedSurface, boolean useFences, boolean textureCache, int msaa, boolean bypass, String p0, SurfaceListener listener) {
        super(context);
        this.displayWidth = displayWidth;
        this.displayHeight = displayHeight;
        this.grid = grid.copy();
        this.listener = listener;
        this.metrics = metrics; this.p0=p0;
        this.useFences=useFences;this.textureCache=textureCache;
        nativeRelease="NATIVE_IMAGE_READER".equalsIgnoreCase(requestedInput)
                ||"NATIVE_IMAGE_READER_ANALYTIC_AA".equalsIgnoreCase(requestedInput);
        edgeAA=!bypass && ("IMAGE_READER_ANALYTIC_AA".equalsIgnoreCase(requestedInput)
                ||"NATIVE_IMAGE_READER_ANALYTIC_AA".equalsIgnoreCase(requestedInput));
        filterRequested="IMAGE_READER_ADAPTIVE_FILTER".equalsIgnoreCase(requestedInput);
        this.bypass=bypass; flatGrid=bypass?new WarpGrid(displayWidth,displayHeight,2,2):null;
        String candidate=scale==null?"NONE":scale.toUpperCase(java.util.Locale.ROOT);
        if(!candidate.equals("NONE")&&!candidate.equals("MEDIACODEC_IMAGEREADER")
            &&!candidate.equals("MEDIACODEC_SURFACE")&&!candidate.equals("RGA")){
            android.util.Log.w("Downscale","Unknown mode "+candidate+"; using V2 baseline");candidate="NONE";
        }
        requestedScale=candidate;
        boolean blockedSurface=Rk3528VideoInput.isRequired()&&!allowUnqualifiedSurface
                && (candidate.equals("MEDIACODEC_SURFACE")||"SURFACE_TEXTURE".equalsIgnoreCase(requestedInput));
        boolean sizeRequest=candidate.startsWith("MEDIACODEC_")&&Build.VERSION.SDK_INT>=29&&!blockedSurface;
        consumerWidth="ST_CANVAS".equals(p0)?1920:(sizeRequest?1920:3840);
        consumerHeight="ST_CANVAS".equals(p0)?1080:(sizeRequest?1080:2160);
        useImageReader=blockedSurface || Build.VERSION.SDK_INT>=29 && !candidate.equals("MEDIACODEC_SURFACE")
                && (candidate.equals("MEDIACODEC_IMAGEREADER")||candidate.equals("RGA")
                ||(!"SURFACE_TEXTURE".equalsIgnoreCase(requestedInput)
                && ("IMAGE_READER".equalsIgnoreCase(requestedInput)||Rk3528VideoInput.isRequired())));
        metrics.videoScale(requestedScale,consumerWidth,consumerHeight);
        if(blockedSurface) {
            metrics.scaler("none","SurfaceTexture unqualified on RK3528: using ImageReader");
            android.util.Log.w("Downscale","SurfaceTexture not qualified on this model; using ImageReader");
        }
        if(!candidate.equals("NONE")&&Build.VERSION.SDK_INT<29)
            android.util.Log.w("Downscale","Requested mode requires API 29; using original input");
        setEGLContextClientVersion(2);
        setEGLConfigChooser(new AntialiasConfigChooser(edgeAA?0:(msaa==0||msaa==2?msaa:4)));
        setPreserveEGLContextOnPause(true);
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    void updateGrid(WarpGrid updated) {
        grid = updated.copy();
        requestRender();
    }

    void setGridVisible(boolean visible) { gridVisible=visible; requestRender(); }
    void setEditor(boolean enabled,int selected) { editMode=enabled; selectedPoint=selected; requestRender(); }

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        if (metrics.enabled) { int[] v=new int[2]; GLES20.glGetIntegerv(0x80A9,v,0); GLES20.glGetIntegerv(0x80A8,v,1); metrics.egl(v[0],v[1]); }
        lineProgram = link(LINE_VERTEX, LINE_FRAGMENT);
        int[] names = new int[1];
        videoProgram=0;
        if(filterRequested){
            String ex=GLES20.glGetString(GLES20.GL_EXTENSIONS);
            int[] range=new int[2],prec=new int[1];
            GLES20.glGetShaderPrecisionFormat(GLES20.GL_FRAGMENT_SHADER,GLES20.GL_HIGH_FLOAT,range,0,prec,0);
            if(ex!=null&&(" "+ex+" ").contains(" GL_OES_standard_derivatives ")&&prec[0]>=16){
                try { videoProgram=link(VIDEO_VERTEX.replace("varying vec2 vUv","varying highp vec2 vUv")
                     .replace("varying float vBrightness","varying mediump float vBrightness"),VIDEO_FRAGMENT_FILTER); }
                catch(RuntimeException e){android.util.Log.w("AmpNativeReader","Filter shader unavailable",e);}
            }
            android.util.Log.i("AmpNativeReader","filter_active="+(videoProgram!=0)+" fragment_highp_bits="+prec[0]);
        }
        if(videoProgram==0 && edgeAA) {
            String vert=VIDEO_VERTEX.replace("attribute vec2 aPosition;",
                "attribute float aCoverage; varying mediump float vCoverage; attribute vec2 aPosition;")
                .replace("void main(){","void main(){ vCoverage=aCoverage;");
            String frag=VIDEO_FRAGMENT.replace("varying vec2 vUv;","varying mediump float vCoverage; varying vec2 vUv;")
                .replace("c.rgb*vBrightness","c.rgb*(vBrightness*vCoverage)");
            videoProgram=link(vert,frag);
            android.util.Log.i("AmpNativeReader","edge_aa=shader_fringe");
        }
        if("T05".equals(p0) || "SOLID".equals(p0)) {
            if(videoProgram!=0)GLES20.glDeleteProgram(videoProgram);
            String basic=VIDEO_FRAGMENT.replace("c.rgb*vBrightness","c.rgb");
            if("SOLID".equals(p0))basic="precision mediump float; void main(){ gl_FragColor=vec4(.25,.5,.75,1.0); }";
            videoProgram=link(VIDEO_VERTEX,basic);
        }
        if(videoProgram==0)videoProgram=link(VIDEO_VERTEX, VIDEO_FRAGMENT);
        if(staticRgba()){
            // RGBA analog of the same mesh, brightness, linear filtering and edge fringe.
            GLES20.glDeleteProgram(videoProgram);
            String v=VIDEO_VERTEX.replace("attribute vec2 aPosition;","attribute float aCoverage; varying mediump float vCoverage; attribute vec2 aPosition;").replace("void main(){","void main(){ vCoverage=aCoverage;");
            String f=VIDEO_FRAGMENT.substring(VIDEO_FRAGMENT.indexOf('\n')+1).replace("samplerExternalOES","sampler2D").replace("varying vec2 vUv;","varying mediump float vCoverage; varying vec2 vUv;").replace("c.rgb*vBrightness","c.rgb*(vBrightness*vCoverage)");
            videoProgram=link(v,f);
        }
        positionHandle=GLES20.glGetAttribLocation(videoProgram,"aPosition");
        uvHandle=GLES20.glGetAttribLocation(videoProgram,"aUv");
        brightnessHandle=GLES20.glGetAttribLocation(videoProgram,"aBrightness");
        coverageHandle=GLES20.glGetAttribLocation(videoProgram,"aCoverage");
        samplerHandle=GLES20.glGetUniformLocation(videoProgram,"uTexture");
        matrixHandle=GLES20.glGetUniformLocation(videoProgram,"uTextureMatrix");
        int[] buffers=new int[2]; GLES20.glGenBuffers(2,buffers,0);vbo=buffers[0];ibo=buffers[1];
        bufferColumns=-1;bufferRows=-1;uploadedGrid=null;
        GLES20.glGenTextures(1, names, 0); textureId = names[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        VideoFrameSource previous=input;
        frameAvailable.set(false);
        input=null;
        p0Batches=0; mrtFramebuffer=0; mrtColor=0; staticTexture=0;
        if(!staticRgba()&&nativeRelease&&useImageReader&&Build.VERSION.SDK_INT>=33) {
            try { input=new NativeFenceVideoInput(textureId,consumerWidth,consumerHeight,textureCache,this::onVideoFrame,
                  ()->postDelayed(this::retryVideoFrame,4),metrics); }
            catch(LinkageError|RuntimeException e){android.util.Log.w("AmpNativeReader","Native init failed; Java reader retained",e);}
        }
        if(input==null&&!staticRgba()){
            if (useImageReader && Build.VERSION.SDK_INT >= 29) input=new HardwareBufferVideoInput(textureId,this::onVideoFrame,
                    ()->postDelayed(this::retryVideoFrame,4),useFences,textureCache,consumerWidth,consumerHeight,requestedScale,metrics);
            else input=new SurfaceTextureVideoInput(textureId,consumerWidth,consumerHeight,this::onVideoFrame,metrics);
        }
        if(metrics.enabled) {
            String ext=GLES20.glGetString(GLES20.GL_EXTENSIONS);
            android.util.Log.i("AmpNativeReader","renderer="+GLES20.glGetString(GLES20.GL_RENDERER)
                   +" timer_query="+(ext!=null&&(" "+ext+" ").contains(" GL_EXT_disjoint_timer_query ")));
        }
        if(staticRgba()){
            if(previous!=null)previous.close();
            setupStatic("T02".equals(p0)?1920:3840,"T02".equals(p0)?1080:2160);
        }else if(texturePattern()){
            if(previous!=null)previous.close();
            startPattern(input.surface());
        }else listener.onSurfaceReady(input.surface(),()->{if(previous!=null)previous.close();});
        if(metrics.enabled&&p0!=null){
            android.opengl.EGLDisplay d=android.opengl.EGL14.eglGetCurrentDisplay();
            android.opengl.EGLSurface surf=android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_DRAW);
            int[] v=new int[1]; android.opengl.EGL14.eglQuerySurface(d,surf,android.opengl.EGL14.EGL_WIDTH,v,0); int windowW=v[0];
            android.opengl.EGL14.eglQuerySurface(d,surf,android.opengl.EGL14.EGL_HEIGHT,v,0);
            int[] max=new int[1]; GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE,max,0);
            android.util.Log.i("AmpP0","GL_VENDOR="+GLES20.glGetString(GLES20.GL_VENDOR)+" GL_VERSION="+GLES20.glGetString(GLES20.GL_VERSION)+" maxTexture="+max[0]+" EGL_VERSION="+android.opengl.EGL14.eglQueryString(d,android.opengl.EGL14.EGL_VERSION)+" window="+windowW+"x"+v[0]);
            android.util.Log.i("AmpP0","GL_EXTENSIONS="+GLES20.glGetString(GLES20.GL_EXTENSIONS));
            android.util.Log.i("AmpP0","EGL_EXTENSIONS="+android.opengl.EGL14.eglQueryString(d,android.opengl.EGL14.EGL_EXTENSIONS));
        }
        hasVideoFrame = false;
        GLES20.glClearColor(0f, 0f, 0f, 1f);
    }

    private void onVideoFrame() {
        metrics.event(NOTICE);
        frameAvailable.set(true);
        requestRender();
    }

    private void retryVideoFrame(){frameAvailable.set(true);requestRender();}

    @Override public void onPause(){
        queueEvent(()->{if(input!=null)input.drainWithCurrentContext();});
        super.onPause();
    }

    private void releaseInput() {
        if(input!=null){input.close();input=null;}
    }

    @Override protected void onDetachedFromWindow() {
        if(patternLoop!=null)patternHandler.removeCallbacks(patternLoop);
        super.onDetachedFromWindow(); // Wait for the GL thread to stop using the input.
        releaseInput();
    }

    @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
        destinationWidth=width; destinationHeight=height;
        GLES20.glViewport(0, 0, width, height);
        requestRender();
    }

    @Override public void onDrawFrame(GL10 gl) {
        long drawStart=metrics.begin();
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (frameAvailable.getAndSet(false) && input!=null && (!heldImage()||!hasVideoFrame)) hasVideoFrame=input.latch(textureMatrix);
        if(staticRgba()) android.opengl.Matrix.setIdentityM(textureMatrix,0);
        if(heldImage()&&hasVideoFrame&&p0Batches>=5)return;
        WarpGrid current = bypass?flatGrid:grid;
        if(current!=uploadedGrid) {
            long meshStart=metrics.begin();
            ensureBuffers(current);
            vertexData.clear();
            for (WarpGrid.Point p:current.points) vertex(p,p.x,p.y,1f);
            if(edgeAA) for(int i=0;i<perimeter.length;i++){
                WarpGrid.Point p=current.points[perimeter[i]];
                WarpGrid.Point a=current.points[perimeter[(i+perimeter.length-1)%perimeter.length]];
                WarpGrid.Point b=current.points[perimeter[(i+1)%perimeter.length]];
                float ax=p.x-a.x,ay=p.y-a.y,bx=b.x-p.x,by=b.y-p.y;
                double al=Math.hypot(ax,ay),bl=Math.hypot(bx,by);
                float dx=0,dy=0;
                if(al>.01 && bl>.01){
                    float nx1=(float)(ay/al),ny1=(float)(-ax/al),nx2=(float)(by/bl),ny2=(float)(-bx/bl);
                    // Outward one-pixel miter; clamp tiny/acute concavities.
                    float den=Math.max(.40f,1+nx1*nx2+ny1*ny2);
                    dx=(nx1+nx2)/den;dy=(ny1+ny2)/den;
                }
                vertex(p,p.x+dx,p.y+dy,0f);
            }
            vertexData.flip();
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,vbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER,vertexData.remaining()*Float.BYTES,vertexData,GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,0);
            uploadedGrid=current;
            metrics.timed(VERTEX_NS,meshStart);
        }
        if (hasVideoFrame||staticRgba()) {
            if(offscreen()) beginOffscreen();
            long t=metrics.begin();
            if(isolated()){
                // All commands in this timed batch complete on GPU. This is service throughput, not presentation.
                final int n=16;
                long start=System.nanoTime();
                for(int j=0;j<n;j++){
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    drawVideoMesh();
                    // Drain each draw to avoid the driver eliding opaque draws superseded by later clears.
                    GLES20.glFinish();
                }
                double elapsed=(System.nanoTime()-start)/1e6;
                if(p0Batches==0) verifyFbo();
                android.util.Log.i("AmpP0","batch mode="+p0+" number="+p0Batches+" n="+n+" elapsedMs="+elapsed+" fps="+(n*1000.0/elapsed));
                if(++p0Batches<5)requestRender();
            }else {
                drawVideoMesh();
                // Diagnostics only. A tiny read forces a sampled target to materialize and adds a blocking wait.
                if(offscreen())GLES20.glReadPixels(640,360,1,1,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,diagnosticPixel);
            }
            metrics.timed(VIDEO_DRAW_CPU_NS,t);
            if(input!=null){
                if(!isolated())metrics.videoDrawPts(input.timestampNs(),nativeRelease?60:0);
                input.afterDraw();
            }
            if(offscreen()){
                if(!isolated()&&p0Batches++==0)verifyFbo();
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,0);
                GLES20.glViewport(0,0,destinationWidth,destinationHeight);
            }
        }
        if(gridVisible&&!bypass) drawGrid(current);
        metrics.event(DRAW); metrics.timed(SUBMIT_NS,drawStart);
    }

    private void setupStatic(int w,int h){
        // Upload once, outside every timed batch. Diagnostic synthetic texture, not video pixel processing.
        ByteBuffer b=ByteBuffer.allocateDirect(w*h*4).order(ByteOrder.nativeOrder());
        java.nio.IntBuffer pixels=b.asIntBuffer();
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)pixels.put(0xff000000 | ((x/16+y/8)&255)<<16 | (48+(x/8)%190)<<8 | (40+(y/8)%190));
        staticTexture=rgbaTexture(w,h,b);
    }
    private int rgbaTexture(int w,int h,ByteBuffer b){
        int[] a=new int[1]; GLES20.glGenTextures(1,a,0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,a[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D,0,GLES20.GL_RGBA,w,h,0,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,b);
        int e=GLES20.glGetError(); if(e!=0)throw new IllegalStateException("RGBA "+w+"x"+h+" glError="+e);
        return a[0];
    }
    private void beginOffscreen(){
        int w="T08".equals(p0)?1280:1920,h="T08".equals(p0)?720:1080;
        if(mrtFramebuffer==0){
            mrtColor=rgbaTexture(w,h,null);
            int[] a=new int[1]; GLES20.glGenFramebuffers(1,a,0); mrtFramebuffer=a[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,mrtFramebuffer);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER,GLES20.GL_COLOR_ATTACHMENT0,GLES20.GL_TEXTURE_2D,mrtColor,0);
            if(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)!=GLES20.GL_FRAMEBUFFER_COMPLETE)throw new IllegalStateException("FBO incomplete "+w+"x"+h);
        }else GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,mrtFramebuffer);
        GLES20.glViewport(0,0,w,h); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    }
    private void verifyFbo(){
        int x="T08".equals(p0)?640:960, y="T08".equals(p0)?360:540;
        ByteBuffer b=ByteBuffer.allocateDirect(16*16*4);
        GLES20.glReadPixels(x,y,16,16,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,b);
        int error=GLES20.glGetError(), colors=0;
        for(int i=0;i<16*16;i++)if(((b.get(4*i)&255)+(b.get(4*i+1)&255)+(b.get(4*i+2)&255))>30)colors++;
        android.util.Log.i("AmpP0","fbo "+p0+" nonBlack="+colors+" glError="+error);
    }
    private void vertex(WarpGrid.Point p,float x,float y,float a) {
        vertexData.put(2f*x/displayWidth-1f).put(1f-2f*y/displayHeight)
                  .put(p.u).put(p.v).put(p.brightness).put(a);
    }
    private void drawVideoMesh() {
        int program = videoProgram;
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        if(staticRgba()) GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,staticTexture);
        else GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,input.texture());
        GLES20.glUniform1i(samplerHandle,0);
        GLES20.glUniformMatrix4fv(matrixHandle,1,false,textureMatrix,0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,vbo);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER,ibo);
        GLES20.glEnableVertexAttribArray(positionHandle);
        GLES20.glVertexAttribPointer(positionHandle,2,GLES20.GL_FLOAT,false,VERTEX_STRIDE,0);
        if(uvHandle>=0)GLES20.glEnableVertexAttribArray(uvHandle);
        if(uvHandle>=0)GLES20.glVertexAttribPointer(uvHandle,2,GLES20.GL_FLOAT,false,VERTEX_STRIDE,2*Float.BYTES);
        if(brightnessHandle>=0)GLES20.glEnableVertexAttribArray(brightnessHandle);
        if(brightnessHandle>=0)GLES20.glVertexAttribPointer(brightnessHandle,1,GLES20.GL_FLOAT,false,VERTEX_STRIDE,4*Float.BYTES);
        if(coverageHandle>=0){
            GLES20.glEnableVertexAttribArray(coverageHandle);
            GLES20.glVertexAttribPointer(coverageHandle,1,GLES20.GL_FLOAT,false,VERTEX_STRIDE,5*Float.BYTES);
        }
        GLES20.glDrawElements(GLES20.GL_TRIANGLES,triangleCount,GLES20.GL_UNSIGNED_SHORT,0);
        if(coverageHandle>=0)GLES20.glDisableVertexAttribArray(coverageHandle);
        GLES20.glDisableVertexAttribArray(positionHandle);
        if(uvHandle>=0)GLES20.glDisableVertexAttribArray(uvHandle);
        if(brightnessHandle>=0)GLES20.glDisableVertexAttribArray(brightnessHandle);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER,0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,0);
    }

    private void drawGrid(WarpGrid g) {
        lineData.clear();
        for (int y = 0; y <= g.rows; y++) for (int x = 0; x < g.columns; x++) {
            addPoint(lineData, g.points[g.index(x,y)]); addPoint(lineData, g.points[g.index(x+1,y)]);
        }
        for (int x = 0; x <= g.columns; x++) for (int y = 0; y < g.rows; y++) {
            addPoint(lineData, g.points[g.index(x,y)]); addPoint(lineData, g.points[g.index(x,y+1)]);
        }
        GLES20.glUseProgram(lineProgram);
        int pos = GLES20.glGetAttribLocation(lineProgram, "aPosition");
        lineData.position(0);
        GLES20.glEnableVertexAttribArray(pos);
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, lineData);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(lineProgram, "uPointSize"), 1f);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(lineProgram, "uColor"), 0.15f, 1f, 0.3f, 0.95f);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, lineVertexCount);
        if(editMode) {
            handlesData.clear();
            for(int i=0;i<g.points.length;i++){
                handlesData.put(2f*g.points[i].x/displayWidth-1f);
                handlesData.put(1f-2f*g.points[i].y/displayHeight);
            }
            handlesData.position(0);
            GLES20.glVertexAttribPointer(pos,2,GLES20.GL_FLOAT,false,0,handlesData);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(lineProgram,"uPointSize"),selectedPoint>=0?18f:12f);
            GLES20.glUniform4f(GLES20.glGetUniformLocation(lineProgram,"uColor"),1f,.72f,.05f,1f);
            GLES20.glDrawArrays(GLES20.GL_POINTS,0,g.points.length);
            if(selectedPoint>=0&&selectedPoint<g.points.length){
                handlesData.position(selectedPoint*2);
                GLES20.glVertexAttribPointer(pos,2,GLES20.GL_FLOAT,false,0,handlesData);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(lineProgram,"uPointSize"),20f);
                GLES20.glUniform4f(GLES20.glGetUniformLocation(lineProgram,"uColor"),1f,.15f,.05f,1f);
                GLES20.glDrawArrays(GLES20.GL_POINTS,0,1);
            }
        }
        GLES20.glDisableVertexAttribArray(pos);
    }

    private void addPoint(FloatBuffer buffer, WarpGrid.Point p) {
        buffer.put(2f*p.x/displayWidth-1f); buffer.put(1f-2f*p.y/displayHeight);
    }

    private void ensureBuffers(WarpGrid g) {
        if(bufferColumns==g.columns && bufferRows==g.rows)return;
        bufferColumns=g.columns; bufferRows=g.rows;
        int count=g.points.length;
        if(edgeAA) {
            perimeter=new int[2*(g.columns+g.rows)];
            int i=0;
            for(int x=0;x<g.columns;x++)perimeter[i++]=g.index(x,0);
            for(int y=0;y<g.rows;y++)perimeter[i++]=g.index(g.columns,y);
            for(int x=g.columns;x>0;x--)perimeter[i++]=g.index(x,g.rows);
            for(int y=g.rows;y>0;y--)perimeter[i++]=g.index(0,y);
        }
        vertexData=allocateFloats(6*(count+(edgeAA?perimeter.length:0)));
        lineVertexCount=(g.columns*(g.rows+1)+g.rows*(g.columns+1))*2;
        lineData=allocateFloats(lineVertexCount*2); handlesData=allocateFloats(count*2);
        triangleCount=(bypass?6:g.columns*g.rows*6)+(edgeAA?perimeter.length*6:0);
        triangleData=ByteBuffer.allocateDirect(triangleCount*2).order(ByteOrder.nativeOrder()).asShortBuffer();
        if(bypass) triangleData.put((short)0).put((short)6).put((short)2).put((short)2).put((short)6).put((short)8);
        else
        for (int y = 0; y < g.rows; y++) for (int x = 0; x < g.columns; x++) {
            int a = y*(g.columns+1)+x, b=a+1, c=a+g.columns+1, d=c+1;
            triangleData.put((short)a).put((short)c).put((short)b).put((short)b).put((short)c).put((short)d);
        }
        if(edgeAA)for(int i=0;i<perimeter.length;i++){
            int k=(i+1)%perimeter.length;short a=(short)perimeter[i],b=(short)perimeter[k];
            short f=(short)(count+i),h=(short)(count+k);
            triangleData.put(a).put(f).put(b).put(b).put(f).put(h);
        }
        triangleData.flip();
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER,ibo);
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER,triangleCount*Short.BYTES,triangleData,GLES20.GL_STATIC_DRAW);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER,0);
    }

    private static FloatBuffer allocateFloats(int count) {
        return ByteBuffer.allocateDirect(count*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }
    private static int link(String vertex, String fragment) {
        int vs=compile(GLES20.GL_VERTEX_SHADER,vertex), fs=compile(GLES20.GL_FRAGMENT_SHADER,fragment);
        int program=GLES20.glCreateProgram(); GLES20.glAttachShader(program,vs); GLES20.glAttachShader(program,fs); GLES20.glLinkProgram(program);
        int[] status=new int[1]; GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,status,0);
        if(status[0]==0) throw new IllegalStateException("GL link: "+GLES20.glGetProgramInfoLog(program));
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs); return program;
    }
    private static int compile(int type,String source) {
        int shader=GLES20.glCreateShader(type); GLES20.glShaderSource(shader,source); GLES20.glCompileShader(shader);
        int[] status=new int[1]; GLES20.glGetShaderiv(shader,GLES20.GL_COMPILE_STATUS,status,0);
        if(status[0]==0) throw new IllegalStateException("GL compile: "+GLES20.glGetShaderInfoLog(shader));
        return shader;
    }

    private static final class AntialiasConfigChooser implements EGLConfigChooser {
        private final int samples;
        AntialiasConfigChooser(int samples) { this.samples=samples; }
        @Override public EGLConfig chooseConfig(EGL10 egl, EGLDisplay display) {
            int[] available=samples==4?new int[]{4,2,0}:samples==2?new int[]{2,0}:new int[]{0};
            for(int actual:available){
                int[] attrs={0x3024,8,0x3023,8,0x3022,8,0x3021,8,0x3040,4,0x3033,4,
                             0x3032,actual>0?1:0,0x3031,actual,0x3038};
                int[] count=new int[1],value=new int[1];
                if(!egl.eglChooseConfig(display,attrs,null,0,count)||count[0]==0)continue;
                EGLConfig[] configs=new EGLConfig[count[0]];
                if(!egl.eglChooseConfig(display,attrs,configs,configs.length,count))continue;
                for(int i=0;i<count[0];i++){
                    if(!egl.eglGetConfigAttrib(display,configs[i],0x3031,value)||value[0]!=actual)continue;
                    if(!egl.eglGetConfigAttrib(display,configs[i],0x3032,value)||value[0]!=(actual==0?0:1))continue;
                    android.util.Log.i("WarpGLView","EGL samples requested="+samples+" selected="+actual);
                    return configs[i];
                }
            }
            throw new IllegalArgumentException("No compatible EGL window configuration");
        }
    }
}
