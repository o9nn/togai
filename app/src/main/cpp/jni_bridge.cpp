/**
 * JNI Bridge for Neural-Symbolic Kernel
 *
 * Connects the ggml-based neural-symbolic kernel to
 * org.ninecog.cognitive.neural.GgmlNeuralSymbolicKernel. Failures surface as Java exceptions
 * (IllegalStateException / IllegalArgumentException) carrying the kernel's error message, never as
 * a null array.
 *
 * @file jni_bridge.cpp
 * @brief JNI bridge implementation
 */

#include <jni.h>

#include <cstring>
#include <mutex>
#include <string>

#include "native_common.h"
#include "neural_symbolic_kernel.h"

#define TAG "NSK-JNI"

namespace {

// One kernel context per process, guarded by a mutex: the Kotlin class has no handle field
nsk_context_t * g_nsk_context = nullptr;
std::mutex g_mutex;

const char * const ISE = "java/lang/IllegalStateException";
const char * const IAE = "java/lang/IllegalArgumentException";

bool backend_from_name(const std::string & name, nsk_backend_t * out) {
    if (name == "ggml-cpu") { *out = NSK_BACKEND_CPU; return true; }
    if (name == "ggml-opencl") { *out = NSK_BACKEND_OPENCL; return true; }
    if (name == "ggml-vulkan") { *out = NSK_BACKEND_VULKAN; return true; }
    if (name == "ggml-hexagon") { *out = NSK_BACKEND_HEXAGON; return true; }
    return false;
}

struct tensor_holder {
    nsk_tensor_t * t = nullptr;
    ~tensor_holder() { nsk_tensor_free(t); }
};

struct batch_holder {
    nsk_batch_t * b = nullptr;
    ~batch_holder() { nsk_batch_free(b); }
};

nsk_tensor_t * to_tensor(JNIEnv * env, jfloatArray array) {
    if (array == nullptr) return nullptr;
    const jsize len = env->GetArrayLength(array);
    if (len == 0) return nullptr;
    nsk_tensor_t * tensor = nsk_tensor_alloc(static_cast<size_t>(len), NSK_MIN_TENSOR_DIMS);
    if (tensor != nullptr) env->GetFloatArrayRegion(array, 0, len, tensor->data);
    return tensor;
}

jfloatArray to_array(JNIEnv * env, const nsk_tensor_t * tensor) {
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(tensor->size));
    if (result != nullptr) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(tensor->size), tensor->data);
    return result;
}

typedef int (*single_op)(nsk_context_t *, const nsk_tensor_t *, const nsk_tensor_t *, nsk_tensor_t *);
typedef int (*batch_op)(nsk_context_t *, const nsk_batch_t *, nsk_batch_t *);

jfloatArray run_single(JNIEnv * env, jfloatArray input, jfloatArray weights, single_op op, const char * name) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_nsk_context == nullptr) {
        togai::throw_java(env, ISE, "Neural-symbolic kernel is not initialized");
        return nullptr;
    }
    tensor_holder in, w, out;
    in.t = to_tensor(env, input);
    if (in.t == nullptr || in.t->size < NSK_MIN_TENSOR_DIMS) {
        togai::throw_java(env, IAE, std::string(name) + ": input needs at least 5 values");
        return nullptr;
    }
    w.t = to_tensor(env, weights);
    nsk_tensor_t empty = {nullptr, 0, NSK_MIN_TENSOR_DIMS};
    out.t = nsk_tensor_alloc(in.t->size, NSK_MIN_TENSOR_DIMS);
    if (out.t == nullptr) {
        togai::throw_java(env, ISE, std::string(name) + ": out of memory");
        return nullptr;
    }
    const int status = op(g_nsk_context, in.t, w.t != nullptr ? w.t : &empty, out.t);
    if (status != NSK_SUCCESS) {
        togai::throw_java(env, status == NSK_ERROR_INVALID ? IAE : ISE, std::string(name) + " failed: " + nsk_get_error_string(status));
        return nullptr;
    }
    return to_array(env, out.t);
}

jobjectArray run_batch(JNIEnv * env, jobjectArray batch_array, batch_op op, const char * name) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_nsk_context == nullptr) {
        togai::throw_java(env, ISE, "Neural-symbolic kernel is not initialized");
        return nullptr;
    }
    const jsize count = batch_array != nullptr ? env->GetArrayLength(batch_array) : 0;
    if (count == 0) {
        togai::throw_java(env, IAE, std::string(name) + ": empty batch");
        return nullptr;
    }
    batch_holder in, out;
    in.b = nsk_batch_alloc(static_cast<size_t>(count));
    out.b = nsk_batch_alloc(static_cast<size_t>(count));
    if (in.b == nullptr || out.b == nullptr) {
        togai::throw_java(env, ISE, std::string(name) + ": out of memory");
        return nullptr;
    }
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jfloatArray>(env->GetObjectArrayElement(batch_array, i));
        in.b->tensors[i] = to_tensor(env, item);
        env->DeleteLocalRef(item);
        if (in.b->tensors[i] == nullptr || in.b->tensors[i]->size < NSK_MIN_TENSOR_DIMS) {
            togai::throw_java(env, IAE, std::string(name) + ": every tensor needs at least 5 values (item " + std::to_string(i) + ")");
            return nullptr;
        }
        out.b->tensors[i] = nsk_tensor_alloc(in.b->tensors[i]->size, NSK_MIN_TENSOR_DIMS);
        if (out.b->tensors[i] == nullptr) {
            togai::throw_java(env, ISE, std::string(name) + ": out of memory");
            return nullptr;
        }
    }
    const int status = op(g_nsk_context, in.b, out.b);
    if (status != NSK_SUCCESS) {
        togai::throw_java(env, status == NSK_ERROR_INVALID ? IAE : ISE, std::string(name) + " failed: " + nsk_get_error_string(status));
        return nullptr;
    }
    jclass float_array_class = env->FindClass("[F");
    jobjectArray result = env->NewObjectArray(count, float_array_class, nullptr);
    env->DeleteLocalRef(float_array_class);
    if (result == nullptr) return nullptr;
    for (jsize i = 0; i < count; ++i) {
        jfloatArray item = to_array(env, out.b->tensors[i]);
        env->SetObjectArrayElement(result, i, item);
        env->DeleteLocalRef(item);
    }
    return result;
}

} // namespace

extern "C" {

/**
 * Java signature: private external fun initializeNative(backend: String): Boolean
 * Throws IllegalArgumentException for an unknown backend name and IllegalStateException when the
 * backend is not part of this ggml build.
 */
JNIEXPORT jboolean JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_initializeNative(JNIEnv * env, jobject, jstring backend) {
    const std::string name = togai::to_utf8(env, backend);
    nsk_backend_t type;
    if (!backend_from_name(name, &type)) {
        togai::throw_java(env, IAE, "Unknown ggml backend name: " + name);
        return JNI_FALSE;
    }
    std::lock_guard<std::mutex> lock(g_mutex);
    nsk_context_t * ctx = nsk_init(type);
    if (ctx == nullptr) {
        const std::string reason = nsk_last_error();
        TOGAI_LOG(TOGAI_ERROR, TAG, "initialisation for %s failed: %s", name.c_str(), reason.c_str());
        togai::throw_java(env, ISE, "Cannot initialise " + name + ": " + reason);
        return JNI_FALSE;
    }
    if (g_nsk_context != nullptr) nsk_shutdown(g_nsk_context);
    g_nsk_context = ctx;
    return JNI_TRUE;
}

/** Java signature: private external fun destroyNative() */
JNIEXPORT void JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_destroyNative(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    nsk_shutdown(g_nsk_context);
    g_nsk_context = nullptr;
}

JNIEXPORT jfloatArray JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_forwardPass(JNIEnv * env, jobject, jfloatArray input, jfloatArray weights) {
    return run_single(env, input, weights, nsk_forward_pass, "forwardPass");
}

JNIEXPORT jfloatArray JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_backwardPass(JNIEnv * env, jobject, jfloatArray input, jfloatArray weights) {
    return run_single(env, input, weights, nsk_backward_pass, "backwardPass");
}

JNIEXPORT jfloatArray JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_attentionMechanism(JNIEnv * env, jobject, jfloatArray input, jfloatArray weights) {
    return run_single(env, input, weights, nsk_attention_mechanism, "attentionMechanism");
}

JNIEXPORT jfloatArray JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_symbolicReasoning(JNIEnv * env, jobject, jfloatArray input, jfloatArray weights) {
    return run_single(env, input, weights, nsk_symbolic_reasoning, "symbolicReasoning");
}

JNIEXPORT jobjectArray JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_parallelInference(JNIEnv * env, jobject, jobjectArray batch) {
    return run_batch(env, batch, nsk_parallel_inference, "parallelInference");
}

JNIEXPORT jobjectArray JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_sequentialProcessing(JNIEnv * env, jobject, jobjectArray batch) {
    return run_batch(env, batch, nsk_sequential_processing, "sequentialProcessing");
}

JNIEXPORT jobjectArray JNICALL
Java_org_ninecog_cognitive_neural_GgmlNeuralSymbolicKernel_attentionPooling(JNIEnv * env, jobject, jobjectArray batch) {
    return run_batch(env, batch, nsk_attention_pooling, "attentionPooling");
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) {
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *, void *) {
    std::lock_guard<std::mutex> lock(g_mutex);
    nsk_shutdown(g_nsk_context);
    g_nsk_context = nullptr;
}

} // extern "C"
