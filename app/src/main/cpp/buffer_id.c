#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <stdint.h>

JNIEXPORT jlong JNICALL
Java_io_github_linghanliu_player_BufferId_nativeId(JNIEnv *env, jclass clazz, jobject object) {
    (void)clazz;
    if (!object) return 0;
    AHardwareBuffer *buffer = AHardwareBuffer_fromHardwareBuffer(env, object);
    uint64_t id = 0;
    if (!buffer || AHardwareBuffer_getId(buffer, &id) != 0) return 0;
    return (jlong)id;
}
