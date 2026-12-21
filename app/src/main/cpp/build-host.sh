#!/usr/bin/env bash
# Builds a host (linux-x86_64) copy of the app's JNI libraries for the JVM tests:
#   app/build/host-native/bin/{libllama-jni.so,libggml-neural-symbolic.so,libcubism-jni.so,libllama.so,libggml*.so}
# from the same sources and the same pinned llama.cpp as the Android build (CMakeLists.txt here).
#
# Usually run through Gradle:  gradle :app:buildHostNative
# Environment:
#   CMAKE                 cmake executable (default: cmake on PATH; Gradle passes cmake.dir from local.properties)
#   LLAMA_CPP_SOURCE_DIR  existing llama.cpp checkout at the pinned commit (default: fetched by CMake)
#   TOGAI_HOST_NATIVE_DIR build directory (default: app/build/host-native)
#   JOBS                  parallel compile jobs (default: 2)
# Needs a C/C++ compiler (gcc/g++ or clang) and a JDK (JNI headers, found via JAVA_HOME).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$(cd "$HERE/../../.." && pwd)"
BUILD_DIR="${TOGAI_HOST_NATIVE_DIR:-$APP_DIR/build/host-native}"
CMAKE="${CMAKE:-cmake}"

args=(-S "$HERE" -B "$BUILD_DIR" -DCMAKE_BUILD_TYPE=Release)
CMAKE_BIN_DIR="$(dirname "$(command -v "$CMAKE")")"
if [ -x "$CMAKE_BIN_DIR/ninja" ]; then
    args+=(-G Ninja -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN_DIR/ninja")
elif command -v ninja >/dev/null 2>&1; then
    args+=(-G Ninja)
fi
if [ -n "${LLAMA_CPP_SOURCE_DIR:-}" ]; then
    args+=(-DFETCHCONTENT_SOURCE_DIR_LLAMA_CPP="$LLAMA_CPP_SOURCE_DIR")
fi
if [ ! -f "$BUILD_DIR/CMakeCache.txt" ]; then
    "$CMAKE" "${args[@]}"
fi
"$CMAKE" --build "$BUILD_DIR" --target llama-jni ggml-neural-symbolic cubism-jni -j "${JOBS:-2}"
echo "Host JNI libraries in $BUILD_DIR/bin:"
ls -1 "$BUILD_DIR/bin"
