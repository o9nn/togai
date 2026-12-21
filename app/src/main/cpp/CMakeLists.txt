# Native libraries of the Togai app.
#
#   libllama-jni.so            JNI bridge to llama.cpp (org.ninelym.jni.LlamaCppJni)
#   libggml-neural-symbolic.so neural-symbolic kernel as ggml compute graphs
#                              (org.ninecog.cognitive.neural.GgmlNeuralSymbolicKernel)
#   libllama.so, libggml.so, libggml-base.so and the ggml CPU backend(s), built from llama.cpp
#   libcubism-jni.so           Live2D models (org.ninelym.animation.CubismJni) on Purism Core, the
#                              MIT-licensed Cubism Core reimplementation in third_party/purism-core
#
# llama.cpp (with its ggml) is fetched at configure time with FetchContent, pinned to a release tag
# whose commit is verified below. To build from an existing checkout instead (offline builds, or to
# share one clone between the Android and host builds) pass
#   -DFETCHCONTENT_SOURCE_DIR_LLAMA_CPP=/path/to/llama.cpp
# (from Gradle: -Ptogai.llamaCppSourceDir=/path/to/llama.cpp). The checkout must be at the pinned
# commit.
#
# The same file builds a host (linux-x86_64) copy of the JNI libraries for JVM tests:
#   app/src/main/cpp/build-host.sh   (see app/src/main/cpp/README.md)

cmake_minimum_required(VERSION 3.22)

project(togai-native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()
# Never build llama.cpp/ggml unoptimised: even debug APKs must generate tokens at a usable speed.
set(CMAKE_C_FLAGS_DEBUG "-O2 -g")
set(CMAKE_CXX_FLAGS_DEBUG "-O2 -g")

# Optional cap on parallel compile/link jobs (Ninja job pools), e.g. -DTOGAI_MAX_JOBS=2
# (from Gradle: -Ptogai.nativeJobs=2). Default: Ninja's own parallelism.
if(TOGAI_MAX_JOBS)
    set_property(GLOBAL PROPERTY JOB_POOLS togai_compile=${TOGAI_MAX_JOBS} togai_link=${TOGAI_MAX_JOBS})
    set(CMAKE_JOB_POOL_COMPILE togai_compile)
    set(CMAKE_JOB_POOL_LINK togai_link)
endif()

# ---------------------------------------------------------------------------------------------
# llama.cpp
# ---------------------------------------------------------------------------------------------

# v1.2.0 release of llama.cpp (build tag b13368)
set(LLAMA_CPP_GIT_TAG    "b13368")
set(LLAMA_CPP_GIT_COMMIT "7b923e60af99239b876f33c192b736623ab573cf")

# One set of libraries for both llama.cpp and the kernel: shared, so libggml* is packaged once
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL        OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS     OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS   OFF CACHE BOOL "" FORCE)
set(GGML_ALL_WARNINGS    OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE          OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP          OFF CACHE BOOL "" FORCE)  # ggml's own thread pool; no libomp to package
set(GGML_LLAMAFILE       OFF CACHE BOOL "" FORCE)
# CPU only: no OpenCL/Vulkan/Hexagon backend is built (the kernel rejects those backend names)
set(GGML_VULKAN          OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL          OFF CACHE BOOL "" FORCE)

if(ANDROID)
    # Portable arm64 build: every CPU variant (armv8.0, +dotprod, +fp16, +i8mm, SVE2, SME) is built
    # as libggml-cpu-android_*.so and ggml loads the best one the device supports at runtime.
    set(GGML_NATIVE           OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL       ON  CACHE BOOL "" FORCE)
    set(GGML_CPU_ALL_VARIANTS ON  CACHE BOOL "" FORCE)
    # KleidiAI is downloaded as a source archive by ggml's CMake; keep the build to one fetch
    set(GGML_CPU_KLEIDIAI     OFF CACHE BOOL "" FORCE)
else()
    # Host build (JVM tests): one CPU backend linked into libggml, tuned for the build machine
    set(GGML_NATIVE           ON  CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL       OFF CACHE BOOL "" FORCE)
    set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
    # Every library in one directory (bin/, where llama.cpp puts its own), found through $ORIGIN,
    # so System.load(<build>/bin/libllama-jni.so) resolves libllama/libggml
    set(CMAKE_LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)
    set(CMAKE_RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)
    set(CMAKE_BUILD_RPATH "\$ORIGIN")
    set(CMAKE_INSTALL_RPATH "\$ORIGIN")
endif()

include(FetchContent)
FetchContent_Declare(
    llama_cpp
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG        ${LLAMA_CPP_GIT_TAG}
    GIT_SHALLOW    TRUE
    GIT_PROGRESS   FALSE
    # populate only; added below after the compiler-dependent variant fix-up
    SOURCE_SUBDIR  togai-populate-only
)
FetchContent_MakeAvailable(llama_cpp)

if(ANDROID)
    # ggml's SVE/SME kernels crash clang 14 (NDK r25); newer NDKs build every variant
    if(CMAKE_C_COMPILER_ID MATCHES "Clang" AND CMAKE_C_COMPILER_VERSION VERSION_LESS 17)
        set(GGML_CPU_ANDROID_SVE OFF)
        execute_process(
            COMMAND ${CMAKE_COMMAND} -DGGML_SRC_CMAKELISTS=${llama_cpp_SOURCE_DIR}/ggml/src/CMakeLists.txt
                    -P ${CMAKE_CURRENT_SOURCE_DIR}/cmake/skip_android_sve_variants.cmake
            RESULT_VARIABLE TOGAI_PATCH_RESULT)
        if(NOT TOGAI_PATCH_RESULT EQUAL 0)
            message(FATAL_ERROR "Could not adjust ggml's Android CPU variants")
        endif()
        message(STATUS "clang ${CMAKE_C_COMPILER_VERSION}: building ggml Android CPU variants armv8.0-armv8.6 (no SVE/SME)")
    else()
        set(GGML_CPU_ANDROID_SVE ON)
    endif()
endif()
add_subdirectory(${llama_cpp_SOURCE_DIR} ${llama_cpp_BINARY_DIR})

# The tag must still point at the commit this code was written and tested against
find_package(Git QUIET)
if(GIT_FOUND AND EXISTS "${llama_cpp_SOURCE_DIR}/.git")
    execute_process(
        COMMAND ${GIT_EXECUTABLE} rev-parse HEAD
        WORKING_DIRECTORY ${llama_cpp_SOURCE_DIR}
        OUTPUT_VARIABLE LLAMA_CPP_HEAD
        OUTPUT_STRIP_TRAILING_WHITESPACE
        RESULT_VARIABLE LLAMA_CPP_REV_RESULT
    )
    if(LLAMA_CPP_REV_RESULT EQUAL 0 AND NOT LLAMA_CPP_HEAD STREQUAL LLAMA_CPP_GIT_COMMIT)
        message(FATAL_ERROR
            "llama.cpp checkout ${llama_cpp_SOURCE_DIR} is at ${LLAMA_CPP_HEAD}, "
            "expected ${LLAMA_CPP_GIT_COMMIT} (tag ${LLAMA_CPP_GIT_TAG})")
    endif()
endif()

# ---------------------------------------------------------------------------------------------
# JNI libraries
# ---------------------------------------------------------------------------------------------

if(ANDROID)
    find_library(log-lib log)
    set(TOGAI_PLATFORM_LIBS ${log-lib})
else()
    find_package(JNI REQUIRED COMPONENTS JVM)
    set(TOGAI_PLATFORM_LIBS "")
endif()

function(togai_jni_library target)
    add_library(${target} SHARED ${ARGN})
    target_include_directories(${target} PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    if(NOT ANDROID)
        target_include_directories(${target} PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
    target_compile_definitions(${target} PRIVATE
        LLAMA_CPP_BUILD_TAG="${LLAMA_CPP_GIT_TAG}"
        LLAMA_CPP_COMMIT="${LLAMA_CPP_GIT_COMMIT}")
    target_compile_options(${target} PRIVATE -Wall -Wextra -Wno-unused-parameter)
    target_link_libraries(${target} PRIVATE ${TOGAI_PLATFORM_LIBS} m)
endfunction()

togai_jni_library(llama-jni llama_jni.cpp)
target_link_libraries(llama-jni PRIVATE llama ggml ggml-base)

togai_jni_library(ggml-neural-symbolic neural_symbolic_kernel.cpp jni_bridge.cpp)
target_link_libraries(ggml-neural-symbolic PRIVATE ggml ggml-base)
if(NOT ANDROID)
    target_link_libraries(ggml-neural-symbolic PRIVATE dl)
endif()

# ---------------------------------------------------------------------------------------------
# Live2D: Purism Core (vendored, MIT) and its JNI layer
# ---------------------------------------------------------------------------------------------

set(PURISM_CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/purism-core)
set(PURISM_CORE_SOURCES)
foreach(unit core debug arena math2 moc3 verify model update param part deformer artmesh glue
             offscreen blendshape interpolate render)
    list(APPEND PURISM_CORE_SOURCES ${PURISM_CORE_DIR}/src/${unit}.c)
endforeach()
# Static, so libcubism-jni.so is self-contained (BUILD_SHARED_LIBS is ON for llama.cpp above)
add_library(purism-core STATIC ${PURISM_CORE_SOURCES})
set_target_properties(purism-core PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON POSITION_INDEPENDENT_CODE ON
                                             C_VISIBILITY_PRESET hidden)
target_include_directories(purism-core PUBLIC ${PURISM_CORE_DIR}/include PRIVATE ${PURISM_CORE_DIR}/src)
# Upstream generates this header from git (cmake/GitHash.cmake); the vendored copy pins it
set_source_files_properties(${PURISM_CORE_DIR}/src/core.c PROPERTIES
    COMPILE_OPTIONS "-include;${PURISM_CORE_DIR}/purism_core_githash.h")
target_link_libraries(purism-core PUBLIC m)

togai_jni_library(cubism-jni cubism_jni.cpp)
target_link_libraries(cubism-jni PRIVATE purism-core)

message(STATUS "Togai native: llama.cpp ${LLAMA_CPP_GIT_TAG} (${LLAMA_CPP_GIT_COMMIT}), "
               "ABI ${ANDROID_ABI}, build type ${CMAKE_BUILD_TYPE}, backend DL ${GGML_BACKEND_DL}")
