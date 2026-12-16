// The bridge between Orbit's proxy process and Concord's C ABI (libconcord.so).
// Concord is loaded first by the module loader; this library finds it by its absolute path,
// starts it once and moves JSON-RPC frames between it and
// com.ai.assistance.operit.features.orbit.proxy.ConcordNative.
//
// SPDX-License-Identifier: GPL-3.0-or-later

#include <jni.h>
#include <dlfcn.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <android/log.h>

#define TAG "OrbitConcord"
#define CLASS "com/ai/assistance/operit/features/orbit/proxy/ConcordNative"

typedef bool (*deliver_fn)(void *context, const uint8_t *data, size_t len);
typedef void (*release_fn)(void *context);
typedef int32_t (*start_fn)(void (*on_thread_start)(void *), void *context);
typedef uint64_t (*open_fn)(deliver_fn deliver, void *context, release_fn release);
typedef int32_t (*send_fn)(uint64_t session, const uint8_t *data, size_t len);
typedef void (*close_fn)(uint64_t session);

static JavaVM *vm;
static jclass bridge;
static jmethodID on_frame;
static jmethodID on_closed;
static open_fn concord_open_callback;
static send_fn concord_send;
static close_fn concord_close;

static JNIEnv *thread_env(void) {
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*vm)->AttachCurrentThreadAsDaemon(vm, &env, NULL) == JNI_OK) return env;
    return NULL;
}

static void on_thread_start(void *context) {
    (void) context;
    thread_env();
}

static bool deliver(void *context, const uint8_t *data, size_t len) {
    JNIEnv *env = thread_env();
    if (env == NULL || len > 0x7fffffff) return false;
    jbyteArray frame = (*env)->NewByteArray(env, (jsize) len);
    if (frame == NULL) {
        (*env)->ExceptionClear(env);
        return false;
    }
    (*env)->SetByteArrayRegion(env, frame, 0, (jsize) len, (const jbyte *) data);
    jboolean kept = (*env)->CallStaticBooleanMethod(env, bridge, on_frame, (jlong) (intptr_t) context, frame);
    (*env)->DeleteLocalRef(env, frame);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return false;
    }
    return kept == JNI_TRUE;
}

static void release(void *context) {
    JNIEnv *env = thread_env();
    if (env == NULL) return;
    (*env)->CallStaticVoidMethod(env, bridge, on_closed, (jlong) (intptr_t) context);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *jvm, void *reserved) {
    (void) reserved;
    vm = jvm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass found = (*env)->FindClass(env, CLASS);
    if (found == NULL) return JNI_ERR;
    bridge = (jclass) (*env)->NewGlobalRef(env, found);
    on_frame = (*env)->GetStaticMethodID(env, found, "onFrame", "(J[B)Z");
    on_closed = (*env)->GetStaticMethodID(env, found, "onClosed", "(J)V");
    if (on_frame == NULL || on_closed == NULL) return JNI_ERR;
    return JNI_VERSION_1_6;
}

/** Starts Concord from the library at [path]; 0 when it runs, a negative value otherwise. */
JNIEXPORT jint JNICALL
Java_com_ai_assistance_operit_features_orbit_proxy_ConcordNative_nativeStart(JNIEnv *env, jclass clazz, jstring path) {
    (void) clazz;
    const char *file = (*env)->GetStringUTFChars(env, path, NULL);
    if (file == NULL) return -10;
    void *library = dlopen(file, RTLD_NOW | RTLD_GLOBAL);
    (*env)->ReleaseStringUTFChars(env, path, file);
    if (library == NULL) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "dlopen: %s", dlerror());
        return -11;
    }
    start_fn concord_start = (start_fn) dlsym(library, "concord_start");
    concord_open_callback = (open_fn) dlsym(library, "concord_open_callback");
    concord_send = (send_fn) dlsym(library, "concord_send");
    concord_close = (close_fn) dlsym(library, "concord_close");
    if (concord_start == NULL || concord_open_callback == NULL || concord_send == NULL || concord_close == NULL) {
        return -12;
    }
    return concord_start(on_thread_start, NULL);
}

/** Opens a session whose frames go to ConcordNative.onFrame(token, ...); 0 when it could not. */
JNIEXPORT jlong JNICALL
Java_com_ai_assistance_operit_features_orbit_proxy_ConcordNative_nativeOpen(JNIEnv *env, jclass clazz, jlong token) {
    (void) env;
    (void) clazz;
    if (concord_open_callback == NULL) return 0;
    return (jlong) concord_open_callback(deliver, (void *) (intptr_t) token, release);
}

JNIEXPORT jboolean JNICALL
Java_com_ai_assistance_operit_features_orbit_proxy_ConcordNative_nativeSend(JNIEnv *env, jclass clazz, jlong session,
                                                                          jbyteArray frame) {
    (void) clazz;
    if (concord_send == NULL || frame == NULL) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, frame);
    jbyte *bytes = (*env)->GetByteArrayElements(env, frame, NULL);
    if (bytes == NULL) return JNI_FALSE;
    int32_t sent = concord_send((uint64_t) session, (const uint8_t *) bytes, (size_t) len);
    (*env)->ReleaseByteArrayElements(env, frame, bytes, JNI_ABORT);
    return sent != 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_ai_assistance_operit_features_orbit_proxy_ConcordNative_nativeClose(JNIEnv *env, jclass clazz, jlong session) {
    (void) env;
    (void) clazz;
    if (concord_close != NULL) concord_close((uint64_t) session);
}
