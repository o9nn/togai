# Native libraries (llama.cpp + ggml neural-symbolic kernel)

Everything here is built by `CMakeLists.txt`, for Android (arm64-v8a, through the Gradle
`externalNativeBuild`) and for the host (linux-x86_64, for JVM tests).

| Library | Source | Used by |
| --- | --- | --- |
| `libllama-jni.so` | `llama_jni.cpp` | `org.ninelym.jni.LlamaCppJni` → `org.ninelym.llm.LlamaCppModel` / `OnDeviceModel` |
| `libggml-neural-symbolic.so` | `neural_symbolic_kernel.cpp`, `jni_bridge.cpp` | `org.ninecog.cognitive.neural.GgmlNeuralSymbolicKernel` |
| `libllama.so`, `libggml.so`, `libggml-base.so` | llama.cpp | both JNI libraries |
| `libggml-cpu-android_*.so` (Android) / `libggml-cpu.so` (host) | llama.cpp | ggml CPU backend, loaded by ggml |
| `libcubism-jni.so` | `cubism_jni.cpp` + `third_party/purism-core` (static) | `org.ninelym.animation.CubismJni` → `CubismCoreModel` / `Live2DAvatar` |
| `libc++_shared.so` | NDK | all of the above (Android) |

## llama.cpp version

llama.cpp is fetched by CMake `FetchContent` from `https://github.com/ggml-org/llama.cpp.git`,
tag **`b13368`** (release v1.2.0), and the configure step fails if the checkout is not at commit
`7b923e60af99239b876f33c192b736623ab573cf`. The source tree is not committed. To use a local
checkout (offline builds): `-Ptogai.llamaCppSourceDir=/path/to/llama.cpp` (Gradle) or
`-DFETCHCONTENT_SOURCE_DIR_LLAMA_CPP=...` (CMake), or `LLAMA_CPP_SOURCE_DIR=...` for `build-host.sh`.

Build configuration: shared libraries, CPU backend only (no OpenCL/Vulkan/Hexagon), no OpenMP
(ggml's own thread pool), no llamafile/KleidiAI/OpenSSL/common/tools. On Android ggml builds its
CPU backend as runtime-selected variants (`GGML_BACKEND_DL` + `GGML_CPU_ALL_VARIANTS`): armv8.0,
armv8.2 + dotprod, + fp16, armv8.6 + i8mm, and with clang ≥ 17 also the SVE2/SME variants
(the clang 14 of NDK r25 crashes on ggml's SVE kernels, so `cmake/skip_android_sve_variants.cmake`
leaves them out there). ggml picks the best variant for the phone's CPU when it loads.
Even Debug builds compile native code with `-O2`.

## Kernel operations (ggml compute graphs)

Each call builds a ggml graph, allocates it with `ggml-alloc` on the backend and runs
`ggml_backend_graph_compute`. `x` is the input (≥ 5 values), `W` the 5×5 row-major weight matrix
(zero-padded), indices ≥ 5 are passed through unless noted:

| Operation | Graph |
| --- | --- |
| forward | `tanh(mul_mat(W, x))` |
| backward | `mul_mat(Wᵀ, 1 - tanh²(W x))` = ∂/∂x Σ tanh(W x) (tail: 0) |
| attention | `x * soft_max(scale(mul_mat(W, x), 1/√5))` |
| symbolic reasoning | `clamp(truth * confidence * rule, 0, 1)` with confidence = x shifted by one (0.5 past the end), rule = weights (1 when missing) |
| parallel inference | `tanh(x_k)` for every tensor, one graph |
| sequential processing | `y_k = tanh(x_k + 0.5 y_{k-1})` on the first 5 values (tail: `tanh`) |
| attention pooling | `x_k * soft_max(salience)_k`, salience = `x_k[3]` |

The backend name selects a backend from ggml's registry; only `ggml-cpu` exists in this build, the
others are rejected with an `IllegalStateException` (so `initialize()` returns false).
`destroyNative()` frees the context.

## Building

Requirements: Android SDK + NDK 25.1.8937393 (AGP 8.2's default), **CMake 3.31.6** with Ninja
(`sdkmanager "cmake;3.31.6"` or `cmake.dir=<CMake 3.31.6 install whose bin/ holds cmake and ninja>`
in `local.properties`), git with access to github.com.

```bash
# Android (arm64-v8a); optional -Ptogai.nativeJobs=2 caps parallel compile jobs
gradle :app:externalNativeBuildDebug        # or :app:assembleDebug

# Host libraries + the JVM tests that load them (org.ninelym.nativehost.*)
gradle :app:buildHostNative :app:testDebugUnitTest --tests 'org.ninelym.nativehost.*'
```

`buildHostNative` runs `build-host.sh` (needs gcc/g++ or clang and a JDK) and writes the libraries
to `app/build/host-native/bin`. The tests load them with `System.load`, download the 1.2 MB test
model `stories260K.gguf` into `app/build/test-models`, and are skipped when either is missing.

## Live2D (Purism Core)

`libcubism-jni.so` loads Live2D `.moc3` models with [Purism Core](third_party/purism-core/README.md),
an MIT-licensed, API-compatible reimplementation of the Live2D Cubism Core (version 1.1.0, v6
ABI), vendored unmodified under `third_party/purism-core` and compiled as a static library. No
Live2D Inc. code is used. The JNI layer only copies data: it validates and revives the moc in
64-byte-aligned memory, initializes the model in 16-byte-aligned memory, and exposes parameters,
parts, canvas info and per-drawable data (flags, blend modes, texture indices, vertex positions,
UVs, indices, opacities, draw/render orders, masks, multiply/screen colors) and the Cubism 5.3
offscreen groups (each part's group, each group's owner part, blend mode, constant flags, masks and
per-frame opacity, render order and multiply/screen colors) as Java arrays.
Animation and rendering are Kotlin (`org.ninelym.animation`).

### Blend modes and offscreen groups

`CubismRenderer` draws normal blending and the pre-5.3 additive/multiplicative modes with
fixed-function GL blending. Every other Cubism 5.3 color blend mode (`csmColorBlendType_*` 3-17:
add, add glow, darken, multiply, color burn, linear burn, lighten, screen, color dodge, overlay,
soft light, hard light, linear light, hue, color) and alpha blend mode (`csmAlphaBlendType_*`:
over, atop, out, conjoint over, disjoint over) is composited in the fragment shader
(`CubismBlendShader`) against a copy of the backdrop (`glCopyTexSubImage2D` of the drawable's
bounding box, taken just before the draw). The math is the W3C *Compositing and Blending Level 1*
blend functions with Porter-Duff alpha operators (uncorrelated/conjoint/disjoint coverage); it is
not derived from Live2D Inc.'s shaders. `CubismBlend` is the same math in plain Kotlin, tested on
the JVM (`CubismBlendTest`) and compared with the GLSL on a device (`Live2DDeviceTest`).

Offscreen groups (`CubismRenderPlan`): the drawables of a part that owns an offscreen (and of its
child parts, unless a nearer part owns one) are drawn into a transparent texture of their own (one
per nesting level); the texture is then composited onto the target below with the group's blend
mode, opacity (which Purism Core already multiplies with the owner part's opacity), multiply and
screen colors and masks, limited to the contents' bounding box. Models using these features are
drawn into an RGBA texture first and then copied to the view, so the backdrop can be read whatever
the window's pixel format.

Interpretations and limits: *add* is linear dodge (B = min(1, Cb + Cs)) under the alpha mode and
*add (glow)* is W3C `plus-lighter` (premultiplied colors and alphas added, alpha mode ignored);
*out* is Porter-Duff source-out, so it clears the backdrop wherever the drawable's triangles (or
the group's bounding box) cover it without source. These follow the published formulas and have not
been compared pixel for pixel with the Cubism Editor (no 5.3 sample model is bundled). The backdrop
copy is taken once per drawable, so triangles of the same drawable that overlap each other do not
see each other under the shader-composited modes. Blend mode values newer than 5.3 are drawn as
normal and listed in `Live2DAvatar.limitations`. The host test
`org.ninelym.nativehost.CubismCoreHostTest` compares the deformed vertices of PurismCore's CC0 test
model with its reference dumps (`app/src/test/resources/live2d`).
