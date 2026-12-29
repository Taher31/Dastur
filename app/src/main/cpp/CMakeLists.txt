# Builds libdastur_llm.so (arm64-v8a) from the vendored llama.cpp b13805 source tree.
# Usage: see scripts/build-llm-android.ps1 / .sh ; the output goes to app/src/main/jniLibs/arm64-v8a/.
cmake_minimum_required(VERSION 3.22)
project(dastur_llm C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Third-party source: vendored llama.cpp (pinned tag b13805). Override with -DLLAMA_DIR=... if needed.
if (NOT DEFINED LLAMA_DIR)
    set(LLAMA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp")
endif()

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)

# Phones we target (Snapdragon 8-series, recent Exynos/Dimensity/Apple-class cores) are ARMv8.2
# with dot-product and FP16 arithmetic. Without this ggml compiles plain baseline NEON, which is
# several times slower for quantized matmuls. i8mm/SVE are left out because they are not
# universal on ARMv8.2 devices.
if (ANDROID AND CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a" AND "${GGML_CPU_ARM_ARCH}" STREQUAL "")
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif ()

add_subdirectory("${LLAMA_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)

add_library(dastur_llm SHARED dastur_llm.cpp)
find_library(log-lib log)
target_link_libraries(dastur_llm PRIVATE llama ggml ${log-lib})
set_target_properties(dastur_llm PROPERTIES LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/out")

# 16 KB page size devices (Android 15+): align ELF segments to 16 KB.
target_link_options(dastur_llm PRIVATE "-Wl,-z,max-page-size=16384")

# Keep the library small: strip symbols in the final shared object.
# Exceptions stay enabled (and are caught in dastur_llm.cpp) because llama.cpp signals sampler
# errors with std::runtime_error; letting one escape would abort the whole app.
target_compile_options(dastur_llm PRIVATE -O2 -fvisibility=hidden -fexceptions -fno-rtti)
target_link_options(dastur_llm PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
