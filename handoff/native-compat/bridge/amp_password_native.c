#include <jni.h>
#include <openssl/evp.h>
#include <openssl/crypto.h>

enum { SALT_BYTES=16, KEY_BYTES=32, MAX_PASSWORD_BYTES=384, MIN_ITER=600000, MAX_ITER=2000000 };

static jbyteArray derive(JNIEnv *env,jclass unused,jbyteArray utf8,jint len,jbyteArray salt,jint iterations) {
    (void)unused;
    if (utf8 == NULL || salt == NULL || len < 1 || len > MAX_PASSWORD_BYTES ||
            iterations < MIN_ITER || iterations > MAX_ITER ||
            (*env)->GetArrayLength(env, utf8) < len ||
            (*env)->GetArrayLength(env, salt) != SALT_BYTES) return NULL;
    unsigned char password[MAX_PASSWORD_BYTES] = {0};
    unsigned char salt_copy[SALT_BYTES] = {0};
    unsigned char out[KEY_BYTES] = {0};
    jbyteArray result = NULL;
    (*env)->GetByteArrayRegion(env, utf8, 0, len, (jbyte *)password);
    if ((*env)->ExceptionCheck(env)) goto clear;
    (*env)->GetByteArrayRegion(env, salt, 0, SALT_BYTES, (jbyte *)salt_copy);
    if ((*env)->ExceptionCheck(env)) goto clear;
    if (PKCS5_PBKDF2_HMAC((const char *)password, len, salt_copy, SALT_BYTES, iterations,
            EVP_sha256(), KEY_BYTES, out) != 1) goto clear;
    result = (*env)->NewByteArray(env, KEY_BYTES);
    if (result != NULL) (*env)->SetByteArrayRegion(env, result, 0, KEY_BYTES, (const jbyte *)out);
clear:
    OPENSSL_cleanse(password, sizeof(password));
    OPENSSL_cleanse(salt_copy, sizeof(salt_copy));
    OPENSSL_cleanse(out, sizeof(out));
    return result;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm,void *unused) {
    (void)unused;
    if (OPENSSL_init_crypto(OPENSSL_INIT_NO_LOAD_CONFIG, NULL) != 1) return JNI_ERR;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass owner = (*env)->FindClass(env, "amp/http/NativePasswordKdf");
    if (owner == NULL) return JNI_ERR;
    const JNINativeMethod methods[] = {{"deriveNative", "([BI[BI)[B", (void *)derive}};
    jint rc = (*env)->RegisterNatives(env, owner, methods, 1);
    (*env)->DeleteLocalRef(env, owner);
    return rc == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}