#include <jni.h>
#include <android/native_window_jni.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <media/NdkImageReader.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <unistd.h>
#include <poll.h>
#include <atomic>
#include <array>
#include <mutex>
#include <unordered_map>
#include <cstring>
#include <chrono>

namespace {
using Clock=std::chrono::steady_clock;
JavaVM* vm=nullptr;
std::mutex lock;
std::unordered_map<uintptr_t,jobject> listeners;
std::atomic<uintptr_t> serial{1};
constexpr auto target=GL_TEXTURE_EXTERNAL_OES;
template<class T> T proc(const char* name){return reinterpret_cast<T>(eglGetProcAddress(name));}
bool has(const char* s,const char* name){
    if(!s)return false;
    size_t n=strlen(name);
    for(auto p=strstr(s,name);p;p=strstr(p+1,name))
        if((p==s||p[-1]==' ')&&(p[n]==' '||p[n]==0))return true;
    return false;
}
int64_t ns(){return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now().time_since_epoch()).count();}
void onImage(void* opaque,AImageReader*){
    JNIEnv* e=nullptr;bool attached=false;
    if(vm->GetEnv(reinterpret_cast<void**>(&e),JNI_VERSION_1_6)!=JNI_OK){
        if(vm->AttachCurrentThread(&e,nullptr)!=JNI_OK)return;
        attached=true;
    }
    jobject listener=nullptr;
    {
        std::lock_guard<std::mutex> g(lock);
        auto i=listeners.find(reinterpret_cast<uintptr_t>(opaque));
        if(i!=listeners.end())listener=e->NewLocalRef(i->second);
    }
    if(listener){
        auto cls=e->GetObjectClass(listener);
        if(auto run=e->GetMethodID(cls,"run","()V"))e->CallVoidMethod(listener,run);
        if(e->ExceptionCheck())e->ExceptionClear();
        e->DeleteLocalRef(cls);e->DeleteLocalRef(listener);
    }
    if(attached)vm->DetachCurrentThread();
}
struct Reader {
    AImageReader* reader=nullptr;
    uintptr_t listenerId=0;
    AImage* cur=nullptr;AImage* staged=nullptr;
    int acquireFd=-1, releaseFd=-1;
    int64_t stagedAt=0;
    EGLDisplay d=eglGetCurrentDisplay();
    EGLContext ctx=eglGetCurrentContext();
    PFNEGLCREATESYNCKHRPROC createSync=proc<PFNEGLCREATESYNCKHRPROC>("eglCreateSyncKHR");
    PFNEGLDESTROYSYNCKHRPROC destroySync=proc<PFNEGLDESTROYSYNCKHRPROC>("eglDestroySyncKHR");
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC dupFence=proc<PFNEGLDUPNATIVEFENCEFDANDROIDPROC>("eglDupNativeFenceFDANDROID");
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC client=proc<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>("eglGetNativeClientBufferANDROID");
    PFNEGLCREATEIMAGEKHRPROC image=proc<PFNEGLCREATEIMAGEKHRPROC>("eglCreateImageKHR");
    PFNEGLDESTROYIMAGEKHRPROC destroyImage=proc<PFNEGLDESTROYIMAGEKHRPROC>("eglDestroyImageKHR");
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC bind=proc<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>("glEGLImageTargetTexture2DOES");
    int fallback=0;
    bool useCache=false;
    struct Entry{ uint64_t id=0; GLuint tex=0; int64_t age=0; };
    std::array<Entry,8> cache{};
    GLuint currentTex=0;
    bool supported(){
        auto ext=eglQueryString(d,EGL_EXTENSIONS);
        return createSync&&destroySync&&dupFence&&client&&image&&destroyImage&&bind&&
            has(ext,"EGL_ANDROID_native_fence_sync")&&has(ext,"EGL_ANDROID_image_native_buffer")&&
            has(ext,"EGL_ANDROID_get_native_client_buffer");
    }
    void releaseStaged(){
        if(staged)AImage_deleteAsync(staged,acquireFd);
        else if(acquireFd>=0)close(acquireFd);
        staged=nullptr;acquireFd=-1;
    }
    void releaseCur(){
        if(cur)AImage_deleteAsync(cur,releaseFd);
        else if(releaseFd>=0)close(releaseFd);
        cur=nullptr;releaseFd=-1;
    }
    int afterDraw(){
        if(!cur)return 0;
        auto sync=createSync(d,EGL_SYNC_NATIVE_FENCE_ANDROID,nullptr);
        int fd=-1;
        if(sync!=EGL_NO_SYNC_KHR){
            glFlush();
            fd=dupFence(d,sync);
            destroySync(d,sync);
        }
        if(fd<0){
            // Failure fallback, not used for normal metrics or normal retirement.
            glFinish();++fallback;
            if(fallback==1)__android_log_print(ANDROID_LOG_WARN,"AmpNativeReader","Release fence unavailable; safety glFinish");
        }
        if(releaseFd>=0)close(releaseFd);
        releaseFd=fd;
        return fd>=0?1:-1;
    }
    int latch(GLuint fallbackTexture,jlong* v){
        const int64_t start=ns();v[0]=0;
        if(!staged){
            const media_status_t status=AImageReader_acquireLatestImageAsync(reader,&staged,&acquireFd);
            if(status!=AMEDIA_OK||!staged){v[0]=ns()-start;return status==AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE?0:-4;}
            stagedAt=ns();
        }
        if(acquireFd>=0){
            pollfd p{acquireFd,POLLIN,0};
            int r=poll(&p,1,0);
            if(r<=0||!(p.revents&POLLIN)){
                v[0]=ns()-start;
                if(ns()-stagedAt>250000000){releaseStaged();return -5;}
                return 2;
            }
            close(acquireFd);acquireFd=-1;
        }
        v[0]=ns()-start;
        const int64_t t=ns();
        AHardwareBuffer* b=nullptr;AImageCropRect crop{};int64_t pts=0;
        if(AImage_getHardwareBuffer(staged,&b)!=AMEDIA_OK||!b||
           AImage_getCropRect(staged,&crop)!=AMEDIA_OK||AImage_getTimestamp(staged,&pts)!=AMEDIA_OK){
            releaseStaged();return -6;
        }
        AHardwareBuffer_Desc desc{};AHardwareBuffer_describe(b,&desc);
        if(!desc.width||!desc.height||crop.left<0||crop.top<0||crop.right<=crop.left||crop.bottom<=crop.top||
           static_cast<uint32_t>(crop.right)>desc.width||static_cast<uint32_t>(crop.bottom)>desc.height){
            releaseStaged();return -7;
        }
        uint64_t id=0; GLuint tex=fallbackTexture;Entry* slot=nullptr;
        if(useCache&&AHardwareBuffer_getId(b,&id)==0 && id){
            for(auto& entry:cache){
                if(entry.id==id&&entry.tex){tex=entry.tex;slot=&entry;break;}
                if(entry.tex!=currentTex&&(!slot||entry.age<slot->age))slot=&entry;
            }
        }
        bool hit=slot&&id==slot->id&&slot->tex;
        if(hit){slot->age=ns();}
        else{
            EGLClientBuffer native=client(b);
            if(!native){releaseStaged();return -8;}
            auto im=image(d,EGL_NO_CONTEXT,EGL_NATIVE_BUFFER_ANDROID,native,nullptr);
            if(im==EGL_NO_IMAGE_KHR){releaseStaged();return -8;}
            if(slot)glGenTextures(1,&tex);
            if(!tex){destroyImage(d,im);releaseStaged();return -8;}
            glBindTexture(target,tex);
            if(slot){
                glTexParameteri(target,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
                glTexParameteri(target,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
                glTexParameteri(target,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
                glTexParameteri(target,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            }
            bind(target,im);const auto err=glGetError();destroyImage(d,im);
            if(err!=GL_NO_ERROR){if(slot)glDeleteTextures(1,&tex);releaseStaged();return -9;}
            if(slot){
                if(slot->tex)glDeleteTextures(1,&slot->tex);
                *slot=Entry{id,tex,ns()};
            }
        }
        v[1]=ns()-t;
        if(cur)releaseCur();
        cur=staged;staged=nullptr;currentTex=tex;
        v[2]=pts;v[3]=desc.width;v[4]=desc.height;v[5]=desc.format;v[6]=desc.stride;
        v[7]=crop.left;v[8]=crop.top;v[9]=crop.right;v[10]=crop.bottom;v[11]=tex;v[12]=hit?1:0;v[13]=fallback;
        return 1;
    }
    void shutdown(){
        releaseStaged();releaseCur();
        if(eglGetCurrentContext()==ctx)for(auto& x:cache)if(x.tex)glDeleteTextures(1,&x.tex);
        if(reader){AImageReader_setImageListener(reader,nullptr);AImageReader_delete(reader);}
    }
};
}
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* j,void*){vm=j;return JNI_VERSION_1_6;}
#define JNI_METHOD(X) Java_io_github_linghanliu_player_NativeFenceVideoInput_##X
extern "C" JNIEXPORT jlong JNICALL JNI_METHOD(open)(JNIEnv* e,jclass,jint w,jint h,jboolean cache,jobject callback){
    auto* p=new Reader;
    bool ok=p->supported()&&AImageReader_newWithUsage(w,h,AIMAGE_FORMAT_PRIVATE,
        AHARDWAREBUFFER_USAGE_VIDEO_ENCODE|AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE,4,&p->reader)==AMEDIA_OK;
    if(ok){
        auto global=e->NewGlobalRef(callback);if(!global)ok=false;
        if(ok){
            p->listenerId=serial.fetch_add(1);
            {std::lock_guard<std::mutex> g(lock);listeners.emplace(p->listenerId,global);}
            AImageReader_ImageListener l{reinterpret_cast<void*>(p->listenerId),onImage};
            ok=AImageReader_setImageListener(p->reader,&l)==AMEDIA_OK;
        }
    }
    if(!ok){
        {std::lock_guard<std::mutex> g(lock);auto i=listeners.find(p->listenerId);
         if(i!=listeners.end()){e->DeleteGlobalRef(i->second);listeners.erase(i);}}
        p->shutdown();delete p;return 0;
    }
    p->useCache=cache;
    auto ext=reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
    __android_log_print(ANDROID_LOG_INFO,"AmpNativeReader","async release: TRUE; GL_EXT_disjoint_timer_query=%d",
        has(ext,"GL_EXT_disjoint_timer_query"));
    return reinterpret_cast<jlong>(p);
}
extern "C" JNIEXPORT jobject JNICALL JNI_METHOD(surfaceOf)(JNIEnv* e,jclass,jlong h){
    auto* p=reinterpret_cast<Reader*>(h);ANativeWindow* w=nullptr;
    if(!p||AImageReader_getWindow(p->reader,&w)!=AMEDIA_OK||!w)return nullptr;
    return ANativeWindow_toSurface(e,w);
}
extern "C" JNIEXPORT jint JNICALL JNI_METHOD(latchOf)(JNIEnv* e,jclass,jlong h,jint tex,jlongArray out){
    jlong v[14]{};
    auto* p=reinterpret_cast<Reader*>(h);
    const int result=p?p->latch(tex,v):-3;
    e->SetLongArrayRegion(out,0,14,v);
    return result;
}
extern "C" JNIEXPORT jint JNICALL JNI_METHOD(afterDrawOf)(JNIEnv*,jclass,jlong h){
    auto* p=reinterpret_cast<Reader*>(h);return p?p->afterDraw():0;
}
extern "C" JNIEXPORT void JNICALL JNI_METHOD(closeOf)(JNIEnv* e,jclass,jlong h){
    auto* p=reinterpret_cast<Reader*>(h);if(!p)return;
    {std::lock_guard<std::mutex> g(lock);auto i=listeners.find(p->listenerId);
     if(i!=listeners.end()){e->DeleteGlobalRef(i->second);listeners.erase(i);}}
    p->shutdown();delete p;
}

