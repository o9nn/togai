/**
 * libcubism-jni.so: a thin JNI layer over Purism Core (third_party/purism-core), the MIT-licensed
 * reimplementation of the Live2D Cubism Core API. It loads a .moc3 file into suitably aligned
 * memory, creates the model and copies its parameters, parts and drawables into Java arrays
 * (org.ninelym.animation.CubismJni). Animation (motions, expressions, blinking, lip sync) and
 * rendering are done in Kotlin.
 *
 * Arrays cross JNI with Get/Set<Type>ArrayRegion into arrays the caller allocates once, so a frame
 * costs a handful of copies and no allocations. Per-drawable data (vertex positions, UVs) is packed
 * drawable after drawable in drawable-index order, 2 floats per vertex.
 */
#include <jni.h>

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <string>

#include "Live2DCubismCore.h"

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace {

/** One loaded model: the revived moc and the model instance, each in its own aligned block. */
struct Handle {
    void *moc_memory = nullptr;
    void *model_memory = nullptr;
    csmMoc *moc = nullptr;
    csmModel *model = nullptr;
    unsigned int moc_size = 0;
};

void throw_java(JNIEnv *env, const char *class_name, const std::string &message) {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass(class_name);
    if (cls == nullptr) return;
    env->ThrowNew(cls, message.c_str());
    env->DeleteLocalRef(cls);
}

void core_log(const char *message) {
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO, "PurismCore", "%s", message);
#else
    (void)message;  // host test runs: keep the JVM's output clean
#endif
}

/** The model behind [handle], or null with an IllegalStateException pending. */
csmModel *model_of(JNIEnv *env, jlong handle) {
    auto *h = reinterpret_cast<Handle *>(handle);
    if (h == nullptr || h->model == nullptr) {
        throw_java(env, "java/lang/IllegalStateException", "Live2D model handle is released or invalid");
        return nullptr;
    }
    return h->model;
}

void free_handle(Handle *h) {
    if (h == nullptr) return;
    std::free(h->model_memory);
    std::free(h->moc_memory);
    delete h;
}

void *aligned_block(size_t alignment, size_t size) {
    void *p = nullptr;
    const size_t rounded = (size + alignment - 1) / alignment * alignment;
    if (posix_memalign(&p, alignment, rounded == 0 ? alignment : rounded) != 0) return nullptr;
    std::memset(p, 0, rounded == 0 ? alignment : rounded);
    return p;
}

jobjectArray string_array(JNIEnv *env, const char **values, int count) {
    jclass string_class = env->FindClass("java/lang/String");
    if (string_class == nullptr) return nullptr;
    jobjectArray array = env->NewObjectArray(count, string_class, nullptr);
    env->DeleteLocalRef(string_class);
    if (array == nullptr) return nullptr;
    for (int i = 0; i < count; i++) {
        jstring s = env->NewStringUTF(values[i] != nullptr ? values[i] : "");
        if (s == nullptr) return nullptr;
        env->SetObjectArrayElement(array, i, s);
        env->DeleteLocalRef(s);
    }
    return array;
}

jintArray int_array(JNIEnv *env, const int *values, int count) {
    jintArray array = env->NewIntArray(count);
    if (array != nullptr && count > 0 && values != nullptr) env->SetIntArrayRegion(array, 0, count, values);
    return array;
}

/** True when [array] holds at least [needed] elements; otherwise throws IllegalArgumentException. */
bool has_room(JNIEnv *env, jarray array, jsize needed, const char *what) {
    if (array == nullptr || env->GetArrayLength(array) < needed) {
        throw_java(env, "java/lang/IllegalArgumentException",
                   std::string(what) + " array must hold at least " + std::to_string(needed) + " elements");
        return false;
    }
    return true;
}

int total_vertices(const csmModel *model) {
    const int count = csmGetDrawableCount(model);
    const int *counts = csmGetDrawableVertexCounts(model);
    int total = 0;
    for (int i = 0; i < count; i++) total += counts[i];
    return total;
}

}  // namespace

#define CUBISM_JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_org_ninelym_animation_CubismJni_##name

CUBISM_JNI(jstring, coreVersion)(JNIEnv *env, jclass) {
    return env->NewStringUTF(csmGetExtendedVersionString());
}

CUBISM_JNI(jint, latestMocVersion)(JNIEnv *, jclass) {
    return static_cast<jint>(csmGetLatestMocVersion());
}

CUBISM_JNI(jlong, loadModel)(JNIEnv *env, jclass, jbyteArray moc_bytes) {
    static bool log_set = false;
    if (!log_set) {
        csmSetLogFunction(core_log);
        log_set = true;
    }
    if (moc_bytes == nullptr) {
        throw_java(env, "java/lang/IllegalArgumentException", "No .moc3 data");
        return 0;
    }
    const jsize size = env->GetArrayLength(moc_bytes);
    if (size <= 0) {
        throw_java(env, "java/lang/IllegalArgumentException", "The .moc3 file is empty");
        return 0;
    }
    auto *h = new Handle();
    h->moc_size = static_cast<unsigned int>(size);
    h->moc_memory = aligned_block(csmAlignofMoc, static_cast<size_t>(size));
    if (h->moc_memory == nullptr) {
        free_handle(h);
        throw_java(env, "java/lang/OutOfMemoryError", "Cannot allocate memory for the .moc3 file");
        return 0;
    }
    env->GetByteArrayRegion(moc_bytes, 0, size, static_cast<jbyte *>(h->moc_memory));

    const csmMocVersion version = csmGetMocVersion(h->moc_memory, h->moc_size);
    if (version == csmMocVersion_Unknown) {
        free_handle(h);
        throw_java(env, "java/lang/IllegalArgumentException", "Not a .moc3 file (unrecognized header)");
        return 0;
    }
    if (version > csmGetLatestMocVersion()) {
        free_handle(h);
        throw_java(env, "java/lang/IllegalArgumentException",
                   "The .moc3 file format version " + std::to_string(version) +
                       " is newer than this Live2D core supports (" + std::to_string(csmGetLatestMocVersion()) + ")");
        return 0;
    }
    if (!csmHasMocConsistency(h->moc_memory, h->moc_size)) {
        free_handle(h);
        throw_java(env, "java/lang/IllegalArgumentException", "The .moc3 file is corrupt (consistency check failed)");
        return 0;
    }
    h->moc = csmReviveMocInPlace(h->moc_memory, h->moc_size);
    if (h->moc == nullptr) {
        free_handle(h);
        throw_java(env, "java/lang/IllegalArgumentException", "The .moc3 file could not be loaded");
        return 0;
    }
    const unsigned int model_size = csmGetSizeofModel(h->moc);
    if (model_size == 0) {
        std::string reason = csmGetErrorString(csmGetMocError(h->moc));
        free_handle(h);
        throw_java(env, "java/lang/IllegalArgumentException", "The model could not be sized: " + reason);
        return 0;
    }
    h->model_memory = aligned_block(csmAlignofModel, model_size);
    if (h->model_memory == nullptr) {
        free_handle(h);
        throw_java(env, "java/lang/OutOfMemoryError", "Cannot allocate memory for the Live2D model");
        return 0;
    }
    h->model = csmInitializeModelInPlace(h->moc, h->model_memory, model_size);
    if (h->model == nullptr) {
        std::string reason = csmGetErrorString(csmGetMocError(h->moc));
        free_handle(h);
        throw_java(env, "java/lang/IllegalArgumentException", "The model could not be initialized: " + reason);
        return 0;
    }
    return reinterpret_cast<jlong>(h);
}

CUBISM_JNI(void, release)(JNIEnv *, jclass, jlong handle) {
    free_handle(reinterpret_cast<Handle *>(handle));
}

CUBISM_JNI(jint, mocVersion)(JNIEnv *env, jclass, jlong handle) {
    auto *h = reinterpret_cast<Handle *>(handle);
    if (model_of(env, handle) == nullptr) return 0;
    return static_cast<jint>(csmGetMocVersion(h->moc_memory, h->moc_size));
}

CUBISM_JNI(jstring, lastError)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const csmError error = csmGetLastError(model);
    if (error == csmError_NoError) return nullptr;
    return env->NewStringUTF(csmGetErrorString(error));
}

CUBISM_JNI(jfloatArray, canvasInfo)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    csmVector2 size{}, origin{};
    float ppu = 0.f;
    csmReadCanvasInfo(model, &size, &origin, &ppu);
    const float values[5] = {size.X, size.Y, origin.X, origin.Y, ppu};
    jfloatArray array = env->NewFloatArray(5);
    if (array != nullptr) env->SetFloatArrayRegion(array, 0, 5, values);
    return array;
}

// ---- parameters ------------------------------------------------------------------------------

CUBISM_JNI(jobjectArray, parameterIds)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return string_array(env, csmGetParameterIds(model), csmGetParameterCount(model));
}

CUBISM_JNI(jintArray, parameterTypes)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return int_array(env, csmGetParameterTypes(model), csmGetParameterCount(model));
}

CUBISM_JNI(void, parameterRanges)(JNIEnv *env, jclass, jlong handle, jfloatArray min, jfloatArray max, jfloatArray def) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    const int n = csmGetParameterCount(model);
    if (!has_room(env, min, n, "minimum") || !has_room(env, max, n, "maximum") || !has_room(env, def, n, "default")) return;
    env->SetFloatArrayRegion(min, 0, n, csmGetParameterMinimumValues(model));
    env->SetFloatArrayRegion(max, 0, n, csmGetParameterMaximumValues(model));
    env->SetFloatArrayRegion(def, 0, n, csmGetParameterDefaultValues(model));
}

CUBISM_JNI(void, getParameterValues)(JNIEnv *env, jclass, jlong handle, jfloatArray out) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    const int n = csmGetParameterCount(model);
    if (!has_room(env, out, n, "parameter value")) return;
    env->SetFloatArrayRegion(out, 0, n, csmGetParameterValues(model));
}

CUBISM_JNI(void, setParameterValues)(JNIEnv *env, jclass, jlong handle, jfloatArray values) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    const int n = csmGetParameterCount(model);
    if (!has_room(env, values, n, "parameter value")) return;
    env->GetFloatArrayRegion(values, 0, n, csmGetParameterValues(model));
}

// ---- parts -----------------------------------------------------------------------------------

CUBISM_JNI(jobjectArray, partIds)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return string_array(env, csmGetPartIds(model), csmGetPartCount(model));
}

CUBISM_JNI(jintArray, partParents)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return int_array(env, csmGetPartParentPartIndices(model), csmGetPartCount(model));
}

CUBISM_JNI(void, getPartOpacities)(JNIEnv *env, jclass, jlong handle, jfloatArray out) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    const int n = csmGetPartCount(model);
    if (!has_room(env, out, n, "part opacity")) return;
    env->SetFloatArrayRegion(out, 0, n, csmGetPartOpacities(model));
}

CUBISM_JNI(void, setPartOpacities)(JNIEnv *env, jclass, jlong handle, jfloatArray values) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    const int n = csmGetPartCount(model);
    if (!has_room(env, values, n, "part opacity")) return;
    env->GetFloatArrayRegion(values, 0, n, csmGetPartOpacities(model));
}

// ---- update ----------------------------------------------------------------------------------

CUBISM_JNI(void, update)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    csmUpdateModel(model);
}

CUBISM_JNI(void, resetDynamicFlags)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    csmResetDrawableDynamicFlags(model);
}

// ---- drawables: constant data ----------------------------------------------------------------

CUBISM_JNI(jobjectArray, drawableIds)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return string_array(env, csmGetDrawableIds(model), csmGetDrawableCount(model));
}

CUBISM_JNI(jbyteArray, drawableConstantFlags)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const int n = csmGetDrawableCount(model);
    jbyteArray array = env->NewByteArray(n);
    if (array != nullptr && n > 0) {
        env->SetByteArrayRegion(array, 0, n, reinterpret_cast<const jbyte *>(csmGetDrawableConstantFlags(model)));
    }
    return array;
}

CUBISM_JNI(jintArray, drawableTextureIndices)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return int_array(env, csmGetDrawableTextureIndices(model), csmGetDrawableCount(model));
}

CUBISM_JNI(jintArray, drawableBlendModes)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return int_array(env, csmGetDrawableBlendModes(model), csmGetDrawableCount(model));
}

CUBISM_JNI(jintArray, drawableVertexCounts)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return int_array(env, csmGetDrawableVertexCounts(model), csmGetDrawableCount(model));
}

CUBISM_JNI(jintArray, drawableParentParts)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    return int_array(env, csmGetDrawableParentPartIndices(model), csmGetDrawableCount(model));
}

CUBISM_JNI(void, drawableUvs)(JNIEnv *env, jclass, jlong handle, jfloatArray out) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    if (!has_room(env, out, total_vertices(model) * 2, "UV")) return;
    const int n = csmGetDrawableCount(model);
    const int *counts = csmGetDrawableVertexCounts(model);
    const csmVector2 **uvs = csmGetDrawableVertexUvs(model);
    jsize offset = 0;
    for (int i = 0; i < n; i++) {
        if (counts[i] > 0) env->SetFloatArrayRegion(out, offset, counts[i] * 2, reinterpret_cast<const float *>(uvs[i]));
        offset += counts[i] * 2;
    }
}

CUBISM_JNI(jshortArray, drawableIndices)(JNIEnv *env, jclass, jlong handle, jint drawable) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    if (drawable < 0 || drawable >= csmGetDrawableCount(model)) {
        throw_java(env, "java/lang/IndexOutOfBoundsException", "No drawable " + std::to_string(drawable));
        return nullptr;
    }
    const int count = csmGetDrawableIndexCounts(model)[drawable];
    jshortArray array = env->NewShortArray(count);
    if (array != nullptr && count > 0) {
        env->SetShortArrayRegion(array, 0, count, reinterpret_cast<const jshort *>(csmGetDrawableIndices(model)[drawable]));
    }
    return array;
}

CUBISM_JNI(jobjectArray, drawableMasks)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const int n = csmGetDrawableCount(model);
    const int *mask_counts = csmGetDrawableMaskCounts(model);
    const int **masks = csmGetDrawableMasks(model);
    jclass int_array_class = env->FindClass("[I");
    if (int_array_class == nullptr) return nullptr;
    jobjectArray array = env->NewObjectArray(n, int_array_class, nullptr);
    env->DeleteLocalRef(int_array_class);
    if (array == nullptr) return nullptr;
    for (int i = 0; i < n; i++) {
        jintArray m = int_array(env, masks[i], mask_counts[i]);
        if (m == nullptr) return nullptr;
        env->SetObjectArrayElement(array, i, m);
        env->DeleteLocalRef(m);
    }
    return array;
}

// ---- offscreen groups (Cubism 5.3, moc3 version 6) -----------------------------------------
// A part with an offscreen index draws its contents into a texture of their own, which is then
// composited with the offscreen's blend mode, opacity, multiply/screen colors and masks. Models
// older than 5.3 have none: the count is 0 and every part's offscreen index is -1.

CUBISM_JNI(jint, offscreenCount)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return 0;
    return csmGetOffscreenCount(model);
}

CUBISM_JNI(jintArray, partOffscreenIndices)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const int n = csmGetPartCount(model);
    const int *indices = csmGetOffscreenCount(model) > 0 ? csmGetPartOffscreenIndices(model) : nullptr;
    jintArray array = env->NewIntArray(n);
    if (array == nullptr || n == 0) return array;
    if (indices != nullptr) {
        env->SetIntArrayRegion(array, 0, n, indices);
    } else {
        for (int i = 0; i < n; i++) {
            const jint none = -1;
            env->SetIntArrayRegion(array, i, 1, &none);
        }
    }
    return array;
}

CUBISM_JNI(jintArray, offscreenBlendModes)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const int n = csmGetOffscreenCount(model);
    return int_array(env, n > 0 ? csmGetOffscreenBlendModes(model) : nullptr, n);
}

CUBISM_JNI(jintArray, offscreenOwnerParts)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const int n = csmGetOffscreenCount(model);
    return int_array(env, n > 0 ? csmGetOffscreenOwnerIndices(model) : nullptr, n);
}

CUBISM_JNI(jbyteArray, offscreenConstantFlags)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const int n = csmGetOffscreenCount(model);
    jbyteArray array = env->NewByteArray(n);
    const csmFlags *flags = n > 0 ? csmGetOffscreenConstantFlags(model) : nullptr;
    if (array != nullptr && flags != nullptr) env->SetByteArrayRegion(array, 0, n, reinterpret_cast<const jbyte *>(flags));
    return array;
}

CUBISM_JNI(jobjectArray, offscreenMasks)(JNIEnv *env, jclass, jlong handle) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return nullptr;
    const int n = csmGetOffscreenCount(model);
    const int *mask_counts = n > 0 ? csmGetOffscreenMaskCounts(model) : nullptr;
    const int **masks = n > 0 ? csmGetOffscreenMasks(model) : nullptr;
    jclass int_array_class = env->FindClass("[I");
    if (int_array_class == nullptr) return nullptr;
    jobjectArray array = env->NewObjectArray(n, int_array_class, nullptr);
    env->DeleteLocalRef(int_array_class);
    if (array == nullptr) return nullptr;
    for (int i = 0; i < n; i++) {
        const bool has = mask_counts != nullptr && masks != nullptr && masks[i] != nullptr && mask_counts[i] > 0;
        jintArray m = int_array(env, has ? masks[i] : nullptr, has ? mask_counts[i] : 0);
        if (m == nullptr) return nullptr;
        env->SetObjectArrayElement(array, i, m);
        env->DeleteLocalRef(m);
    }
    return array;
}

CUBISM_JNI(void, readOffscreens)(JNIEnv *env, jclass, jlong handle, jfloatArray opacities, jintArray render_orders,
                                 jfloatArray multiply_colors, jfloatArray screen_colors) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    const int n = csmGetOffscreenCount(model);
    if (!has_room(env, opacities, n, "offscreen opacity") || !has_room(env, render_orders, n, "offscreen render order") ||
        !has_room(env, multiply_colors, n * 4, "offscreen multiply color") ||
        !has_room(env, screen_colors, n * 4, "offscreen screen color")) {
        return;
    }
    if (n <= 0) return;
    // csmGetRenderOrders holds the drawables' orders followed by the offscreens' orders
    const int drawables = csmGetDrawableCount(model);
    const int *orders = csmGetRenderOrders(model);
    const float *opa = csmGetOffscreenOpacities(model);
    const csmVector4 *mul = csmGetOffscreenMultiplyColors(model);
    const csmVector4 *scr = csmGetOffscreenScreenColors(model);
    if (orders != nullptr) env->SetIntArrayRegion(render_orders, 0, n, orders + drawables);
    if (opa != nullptr) env->SetFloatArrayRegion(opacities, 0, n, opa);
    if (mul != nullptr) env->SetFloatArrayRegion(multiply_colors, 0, n * 4, reinterpret_cast<const float *>(mul));
    if (scr != nullptr) env->SetFloatArrayRegion(screen_colors, 0, n * 4, reinterpret_cast<const float *>(scr));
}

// ---- drawables: per-frame data ---------------------------------------------------------------

CUBISM_JNI(void, readDrawables)(JNIEnv *env, jclass, jlong handle, jbyteArray dynamic_flags, jfloatArray opacities,
                                jintArray draw_orders, jintArray render_orders, jfloatArray multiply_colors,
                                jfloatArray screen_colors) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    const int n = csmGetDrawableCount(model);
    if (!has_room(env, dynamic_flags, n, "dynamic flag") || !has_room(env, opacities, n, "opacity") ||
        !has_room(env, draw_orders, n, "draw order") || !has_room(env, render_orders, n, "render order") ||
        !has_room(env, multiply_colors, n * 4, "multiply color") || !has_room(env, screen_colors, n * 4, "screen color")) {
        return;
    }
    if (n == 0) return;
    env->SetByteArrayRegion(dynamic_flags, 0, n, reinterpret_cast<const jbyte *>(csmGetDrawableDynamicFlags(model)));
    env->SetFloatArrayRegion(opacities, 0, n, csmGetDrawableOpacities(model));
    env->SetIntArrayRegion(draw_orders, 0, n, csmGetDrawableDrawOrders(model));
    env->SetIntArrayRegion(render_orders, 0, n, csmGetRenderOrders(model));
    env->SetFloatArrayRegion(multiply_colors, 0, n * 4, reinterpret_cast<const float *>(csmGetDrawableMultiplyColors(model)));
    env->SetFloatArrayRegion(screen_colors, 0, n * 4, reinterpret_cast<const float *>(csmGetDrawableScreenColors(model)));
}

CUBISM_JNI(void, readVertexPositions)(JNIEnv *env, jclass, jlong handle, jfloatArray out) {
    csmModel *model = model_of(env, handle);
    if (model == nullptr) return;
    if (!has_room(env, out, total_vertices(model) * 2, "vertex position")) return;
    const int n = csmGetDrawableCount(model);
    const int *counts = csmGetDrawableVertexCounts(model);
    const csmVector2 **positions = csmGetDrawableVertexPositions(model);
    jsize offset = 0;
    for (int i = 0; i < n; i++) {
        if (counts[i] > 0) env->SetFloatArrayRegion(out, offset, counts[i] * 2, reinterpret_cast<const float *>(positions[i]));
        offset += counts[i] * 2;
    }
}
