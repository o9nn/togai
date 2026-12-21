# Run with: cmake -DGGML_SRC_CMAKELISTS=<llama.cpp>/ggml/src/CMakeLists.txt -P skip_android_sve_variants.cmake
#
# Makes ggml's Android SVE/SVE2/SME CPU variants (android_armv9.*) optional: they are only added
# when GGML_CPU_ANDROID_SVE is ON. The clang 14 of NDK r25 crashes (SIGFPE) compiling ggml's SVE
# kernels, so app/src/main/cpp/CMakeLists.txt turns them off for compilers older than clang 17;
# devices with SVE then use the armv8.6 (dotprod + fp16 + i8mm) variant. Idempotent.

file(READ "${GGML_SRC_CMAKELISTS}" content)
if(content MATCHES "GGML_CPU_ANDROID_SVE")
    return()
endif()
string(REGEX REPLACE
    "(\n[ \t]*ggml_add_cpu_backend_variant\\(android_armv9[^\n]*)+"
    "\n            if (GGML_CPU_ANDROID_SVE)\\0\n            endif()"
    patched "${content}")
if(patched STREQUAL content)
    message(FATAL_ERROR "android_armv9 CPU variants not found in ${GGML_SRC_CMAKELISTS}")
endif()
file(WRITE "${GGML_SRC_CMAKELISTS}" "${patched}")
message(STATUS "ggml: Android SVE/SME CPU variants made optional (GGML_CPU_ANDROID_SVE)")
