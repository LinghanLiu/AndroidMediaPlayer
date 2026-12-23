#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>

JNIEXPORT jint JNICALL
Java_io_github_linghanliu_player_DownscaleNative_stride(JNIEnv *env,jclass klass,jobject object) {
    (void)klass;
    AHardwareBuffer *buf=object?AHardwareBuffer_fromHardwareBuffer(env,object):NULL;
    if(!buf)return -1;
    AHardwareBuffer_Desc desc={0};
    AHardwareBuffer_describe(buf,&desc);
    return (jint)desc.stride;
}
JNIEXPORT jstring JNICALL
Java_io_github_linghanliu_player_DownscaleNative_rgaAccess(JNIEnv *env,jclass klass) {
    (void)klass;
    int fd=open("/dev/rga",O_RDWR|O_CLOEXEC), saved=errno;
    if(fd>=0)close(fd);
    dlerror();
    void *lib=dlopen("/vendor/lib64/librga.so",RTLD_NOW|RTLD_LOCAL);
    char result[700];
    if(lib){
        void *imp=dlsym(lib,"_Z28importbuffer_AHardwareBufferP15AHardwareBuffer");
        void *wrap=dlsym(lib,"_Z26wrapbuffer_AHardwareBufferP15AHardwareBuffer");
        snprintf(result,sizeof result,"app /dev/rga=%s; vendor dlopen=OK; AHB import=%s wrap=%s",
            fd>=0?"open":strerror(saved),imp?"yes":"no",wrap?"yes":"no");
        dlclose(lib);
    } else {
        const char *err=dlerror();
        snprintf(result,sizeof result,"app /dev/rga=%s; vendor dlopen=%s",
            fd>=0?"open":strerror(saved),err?err:"unknown error");
    }
    return (*env)->NewStringUTF(env,result);
}
