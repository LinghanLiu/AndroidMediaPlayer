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
    private final boolean useImageReader, useFences, textureCache;
    private final String requestedScale;
    private final int consumerWidth,consumerHeight;
    private boolean hasVideoFrame;
    private final float[] textureMatrix = new float[16];
    private int bufferColumns=-1, bufferRows=-1;
    private FloatBuffer vertexData,lineData,handlesData;
    private static final int VERTEX_STRIDE=5*Float.BYTES;
    private int vbo,ibo,positionHandle,uvHandle,brightnessHandle,samplerHandle,matrixHandle;
    private WarpGrid uploadedGrid;
    private final boolean bypass;
    private final WarpGrid flatGrid;
    private java.nio.ShortBuffer triangleData;
    private int triangleCount, lineVertexCount;

    WarpGLView(Context context, int displayWidth, int displayHeight, WarpGrid grid,
               PlayerPerformanceMonitor metrics, String requestedInput, String scale, boolean allowUnqualifiedSurface, boolean useFences, boolean textureCache, int msaa, boolean bypass, SurfaceListener listener) {
        super(context);
        this.displayWidth = displayWidth;
        this.displayHeight = displayHeight;
        this.grid = grid.copy();
        this.listener = listener;
        this.metrics = metrics;
        this.useFences=useFences;this.textureCache=textureCache;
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
        consumerWidth=sizeRequest?1920:3840;
        consumerHeight=sizeRequest?1080:2160;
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
        setEGLConfigChooser(new AntialiasConfigChooser(msaa==0||msaa==2?msaa:4));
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
        videoProgram = link(VIDEO_VERTEX, VIDEO_FRAGMENT);
        positionHandle=GLES20.glGetAttribLocation(videoProgram,"aPosition");
        uvHandle=GLES20.glGetAttribLocation(videoProgram,"aUv");
        brightnessHandle=GLES20.glGetAttribLocation(videoProgram,"aBrightness");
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
        if (useImageReader && Build.VERSION.SDK_INT >= 29) input=new HardwareBufferVideoInput(textureId,this::onVideoFrame,
                ()->postDelayed(this::retryVideoFrame,4),useFences,textureCache,consumerWidth,consumerHeight,requestedScale,metrics);
        else input=new SurfaceTextureVideoInput(textureId,consumerWidth,consumerHeight,this::onVideoFrame,metrics);
        listener.onSurfaceReady(input.surface(),()->{if(previous!=null)previous.close();});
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
        super.onDetachedFromWindow(); // Wait for the GL thread to stop using the input.
        releaseInput();
    }

    @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
        GLES20.glViewport(0, 0, width, height);
        requestRender();
    }

    @Override public void onDrawFrame(GL10 gl) {
        long drawStart=metrics.begin();
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (frameAvailable.getAndSet(false) && input!=null) hasVideoFrame=input.latch(textureMatrix);
        WarpGrid current = bypass?flatGrid:grid;
        if(current!=uploadedGrid) {
            long meshStart=metrics.begin();
            ensureBuffers(current);
            vertexData.clear();
            for (WarpGrid.Point p:current.points) {
                vertexData.put(2f*p.x/displayWidth-1f).put(1f-2f*p.y/displayHeight)
                          .put(p.u).put(p.v).put(p.brightness);
            }
            vertexData.flip();
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,vbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER,current.points.length*VERTEX_STRIDE,vertexData,GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,0);
            uploadedGrid=current;
            metrics.timed(VERTEX_NS,meshStart);
        }
        if (hasVideoFrame) drawVideoMesh();
        if(gridVisible&&!bypass) drawGrid(current);
        metrics.event(DRAW); metrics.timed(SUBMIT_NS,drawStart);
    }

    private void drawVideoMesh() {
        int program = videoProgram;
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.texture());
        GLES20.glUniform1i(samplerHandle,0);
        GLES20.glUniformMatrix4fv(matrixHandle,1,false,textureMatrix,0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,vbo);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER,ibo);
        GLES20.glEnableVertexAttribArray(positionHandle);
        GLES20.glVertexAttribPointer(positionHandle,2,GLES20.GL_FLOAT,false,VERTEX_STRIDE,0);
        GLES20.glEnableVertexAttribArray(uvHandle);
        GLES20.glVertexAttribPointer(uvHandle,2,GLES20.GL_FLOAT,false,VERTEX_STRIDE,2*Float.BYTES);
        GLES20.glEnableVertexAttribArray(brightnessHandle);
        GLES20.glVertexAttribPointer(brightnessHandle,1,GLES20.GL_FLOAT,false,VERTEX_STRIDE,4*Float.BYTES);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES,triangleCount,GLES20.GL_UNSIGNED_SHORT,0);
        GLES20.glDisableVertexAttribArray(positionHandle);
        GLES20.glDisableVertexAttribArray(uvHandle);
        GLES20.glDisableVertexAttribArray(brightnessHandle);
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
        vertexData=allocateFloats(count*5);
        lineVertexCount=(g.columns*(g.rows+1)+g.rows*(g.columns+1))*2;
        lineData=allocateFloats(lineVertexCount*2); handlesData=allocateFloats(count*2);
        triangleCount=bypass?6:g.columns*g.rows*6;
        triangleData=ByteBuffer.allocateDirect(triangleCount*2).order(ByteOrder.nativeOrder()).asShortBuffer();
        if(bypass) triangleData.put((short)0).put((short)6).put((short)2).put((short)2).put((short)6).put((short)8);
        else
        for (int y = 0; y < g.rows; y++) for (int x = 0; x < g.columns; x++) {
            int a = y*(g.columns+1)+x, b=a+1, c=a+g.columns+1, d=c+1;
            triangleData.put((short)a).put((short)c).put((short)b).put((short)b).put((short)c).put((short)d);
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
