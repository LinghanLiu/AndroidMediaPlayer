#pragma once
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <cmath>

struct UploadProbe {
    EGLDisplay d=EGL_NO_DISPLAY;
    EGLContext c=EGL_NO_CONTEXT;
    EGLSurface s=EGL_NO_SURFACE;
    GLuint program=0,tex[2]{};
    unsigned rendered=0, pixels=0;
    double sum_ms=0,max_ms=0;
    ~UploadProbe() {
        if(d==EGL_NO_DISPLAY)return;
        if(c!=EGL_NO_CONTEXT && eglGetCurrentContext()==c) {
            glDeleteTextures(2,tex); if(program)glDeleteProgram(program);
            eglMakeCurrent(d,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
        }
        if(s!=EGL_NO_SURFACE)eglDestroySurface(d,s);
        if(c!=EGL_NO_CONTEXT)eglDestroyContext(d,c);
        eglTerminate(d);
    }
    static GLuint shader(GLenum type,const char *src) {
        GLuint sh=glCreateShader(type);
        glShaderSource(sh,1,&src,nullptr);glCompileShader(sh);
        GLint result=0; glGetShaderiv(sh,GL_COMPILE_STATUS,&result);
        if(!result){char log[512]{};glGetShaderInfoLog(sh,sizeof log,nullptr,log);
            __android_log_print(ANDROID_LOG_ERROR,"MPP23","shader: %s",log);glDeleteShader(sh);return 0;}
        return sh;
    }
    bool open(int w,int h) {
        d=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if(d==EGL_NO_DISPLAY||!eglInitialize(d,nullptr,nullptr)||!eglBindAPI(EGL_OPENGL_ES_API))return false;
        const EGLint attr[]={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_SAMPLE_BUFFERS,0,EGL_NONE};
        EGLConfig cfg; EGLint n=0;
        if(!eglChooseConfig(d,attr,&cfg,1,&n)||n<1)return false;
        EGLint samples=-1; if(!eglGetConfigAttrib(d,cfg,EGL_SAMPLES,&samples)||samples!=0)return false;
        const EGLint ca[]={EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE};
        const EGLint pa[]={EGL_WIDTH,w,EGL_HEIGHT,h,EGL_NONE};
        c=eglCreateContext(d,cfg,EGL_NO_CONTEXT,ca);
        s=eglCreatePbufferSurface(d,cfg,pa);
        if(c==EGL_NO_CONTEXT||s==EGL_NO_SURFACE||!eglMakeCurrent(d,s,s,c))return false;
        auto vs=shader(GL_VERTEX_SHADER,"attribute vec2 p; varying vec2 uv;void main(){gl_Position=vec4(p,0.,1.);uv=(p+1.)*.5;}");
        auto fs=shader(GL_FRAGMENT_SHADER,"precision mediump float; varying vec2 uv; uniform sampler2D yTex, uvTex; void main(){float y=(texture2D(yTex,uv).r-16./255.)*1.164384; vec4 t=texture2D(uvTex,uv); float u=t.r-128./255.,v=t.a-128./255.; gl_FragColor=vec4(y+1.792741*v,y-.213249*u-.532909*v,y+2.112402*u,1.);}");
        if(!vs||!fs){if(vs)glDeleteShader(vs);if(fs)glDeleteShader(fs);return false;}
        program=glCreateProgram();glAttachShader(program,vs);glAttachShader(program,fs);
        glBindAttribLocation(program,0,"p");glLinkProgram(program);glDeleteShader(vs);glDeleteShader(fs);
        GLint linked=0;glGetProgramiv(program,GL_LINK_STATUS,&linked);if(!linked)return false;
        glUseProgram(program);glUniform1i(glGetUniformLocation(program,"yTex"),0);glUniform1i(glGetUniformLocation(program,"uvTex"),1);
        glGenTextures(2,tex);glPixelStorei(GL_UNPACK_ALIGNMENT,1);
        for(int i=0;i<2;++i){
            glActiveTexture(GL_TEXTURE0+i);glBindTexture(GL_TEXTURE_2D,tex[i]);
            for(GLenum k:{GL_TEXTURE_MIN_FILTER,GL_TEXTURE_MAG_FILTER})glTexParameteri(GL_TEXTURE_2D,k,GL_NEAREST);
            for(GLenum k:{GL_TEXTURE_WRAP_S,GL_TEXTURE_WRAP_T})glTexParameteri(GL_TEXTURE_2D,k,GL_CLAMP_TO_EDGE);
            const GLenum fmt=i?GL_LUMINANCE_ALPHA:GL_LUMINANCE;
            glTexImage2D(GL_TEXTURE_2D,0,fmt,w>>i,h>>i,0,fmt,GL_UNSIGNED_BYTE,nullptr);
        }
        glViewport(0,0,w,h); glDisable(GL_DITHER);
        __android_log_print(ANDROID_LOG_INFO,"MPP23","gles_upload_renderer=%s samples=%d",glGetString(GL_RENDERER),samples);
        return glGetError()==GL_NO_ERROR;
    }
    bool draw(const unsigned char* src,int w,int h,int vs,bool check) {
        glActiveTexture(GL_TEXTURE0);glTexSubImage2D(GL_TEXTURE_2D,0,0,0,w,h,GL_LUMINANCE,GL_UNSIGNED_BYTE,src);
        const auto* chroma=src+w*vs;
        glActiveTexture(GL_TEXTURE1);glTexSubImage2D(GL_TEXTURE_2D,0,0,0,w/2,h/2,GL_LUMINANCE_ALPHA,GL_UNSIGNED_BYTE,chroma);
        const GLfloat points[]={-1,-1,1,-1,-1,1,1,1};
        glVertexAttribPointer(0,2,GL_FLOAT,GL_FALSE,0,points);
        glEnableVertexAttribArray(0);glDrawArrays(GL_TRIANGLE_STRIP,0,4);glFinish();
        if(glGetError()!=GL_NO_ERROR)return false;
        ++rendered;
        if(!check)return true;
        for(int row=0;row<4;row++)for(int col=0;col<6;col++){
            int x=(col*2+1)*w/12, y=(row*2+1)*h/8;
            double l=1.164384*(src[y*w+x]-16);
            double u=chroma[y/2*w+(x&~1)]-128, v=chroma[y/2*w+(x&~1)+1]-128;
            const double expected[]={l+1.792741*v,l-.213249*u-.532909*v,l+2.112402*u};
            GLubyte out[4]{};
            glReadPixels(x,y,1,1,GL_RGBA,GL_UNSIGNED_BYTE,out);
            for(int i=0;i<3;i++)if(std::abs(std::clamp(expected[i],0.,255.)-out[i])>5.0){
                __android_log_print(ANDROID_LOG_ERROR,"MPP23","GPU pixel frame=%u xy=%d,%d channel=%d expected=%.2f actual=%u",rendered,x,y,i,expected[i],out[i]);
                return false;
            }
            if(glGetError()!=GL_NO_ERROR)return false;
            ++pixels;
        }
        return true;
    }
};

