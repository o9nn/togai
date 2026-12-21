/**
 * Helpers shared by the app's JNI libraries (libllama-jni, libggml-neural-symbolic):
 * logging that works on Android (logcat) and on the host JVM build (stderr), loading the ggml CPU
 * backend that matches the device, and throwing Java exceptions.
 */
#ifndef TOGAI_NATIVE_COMMON_H
#define TOGAI_NATIVE_COMMON_H

#include <jni.h>
#include <dlfcn.h>
#include <mutex>
#include <string>

#include "ggml.h"
#include "ggml-backend.h"

#ifdef __ANDROID__
#include <android/log.h>
#define TOGAI_LOG(prio, tag, ...) __android_log_print(prio, tag, __VA_ARGS__)
#define TOGAI_INFO  ANDROID_LOG_INFO
#define TOGAI_WARN  ANDROID_LOG_WARN
#define TOGAI_ERROR ANDROID_LOG_ERROR
#else
#include <cstdio>
#define TOGAI_INFO  0
#define TOGAI_WARN  1
#define TOGAI_ERROR 2
#define TOGAI_LOG(prio, tag, ...) \
    do { if ((prio) >= TOGAI_WARN) { std::fprintf(stderr, "%s: ", tag); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } } while (0)
#endif

namespace togai {

/** Directory holding the shared object that contains this function (the app's native lib dir). */
inline std::string own_library_dir() {
    Dl_info info{};
    if (dladdr(reinterpret_cast<void *>(&own_library_dir), &info) == 0 || info.dli_fname == nullptr) {
        return std::string();
    }
    std::string path(info.dli_fname);
    const size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? std::string() : path.substr(0, slash);
}

/**
 * Makes sure a ggml CPU backend is registered. In the Android build the CPU backend is a set of
 * dynamically loaded variants (libggml-cpu-android_*.so) next to this library; ggml picks the best
 * one for the CPU it runs on. In the host build the CPU backend is linked in and already
 * registered. Returns false when no CPU backend could be found.
 */
inline bool ensure_cpu_backend() {
    static std::mutex mutex;
    std::lock_guard<std::mutex> lock(mutex);
    if (ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU) != nullptr) {
        return true;
    }
    const std::string dir = own_library_dir();
    if (!dir.empty()) {
        ggml_backend_load_all_from_path(dir.c_str());
    }
    if (ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU) == nullptr) {
        ggml_backend_load_all();
    }
    return ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU) != nullptr;
}

/** Throws a new Java exception of [class_name] (e.g. "java/lang/IllegalStateException"). */
inline void throw_java(JNIEnv * env, const char * class_name, const std::string & message) {
    if (env->ExceptionCheck()) {
        return; // keep the pending exception
    }
    jclass cls = env->FindClass(class_name);
    if (cls == nullptr) {
        return; // FindClass left NoClassDefFoundError pending
    }
    env->ThrowNew(cls, message.c_str());
    env->DeleteLocalRef(cls);
}

/** Converts a Java string to UTF-8 (standard UTF-8, not JNI's modified UTF-8). */
inline std::string to_utf8(JNIEnv * env, jstring str) {
    if (str == nullptr) {
        return std::string();
    }
    jclass string_class = env->FindClass("java/lang/String");
    jmethodID get_bytes = env->GetMethodID(string_class, "getBytes", "(Ljava/lang/String;)[B");
    jstring charset = env->NewStringUTF("UTF-8");
    auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(str, get_bytes, charset));
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(string_class);
    if (env->ExceptionCheck() || bytes == nullptr) {
        return std::string();
    }
    const jsize len = env->GetArrayLength(bytes);
    std::string out(static_cast<size_t>(len), '\0');
    if (len > 0) {
        env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte *>(&out[0]));
    }
    env->DeleteLocalRef(bytes);
    return out;
}

/** Converts UTF-8 bytes to a Java string (handles 4-byte sequences, unlike NewStringUTF). */
inline jstring from_utf8(JNIEnv * env, const std::string & text) {
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(text.size()));
    if (bytes == nullptr) {
        return nullptr;
    }
    if (!text.empty()) {
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(text.size()), reinterpret_cast<const jbyte *>(text.data()));
    }
    jclass string_class = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(string_class, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto result = static_cast<jstring>(env->NewObject(string_class, ctor, bytes, charset));
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(string_class);
    env->DeleteLocalRef(bytes);
    return result;
}

} // namespace togai

#endif // TOGAI_NATIVE_COMMON_H
