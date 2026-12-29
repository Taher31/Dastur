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

add_subdirectory("${LLAMA_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)

add_library(dastur_llm SHARED dastur_llm.cpp)
target_link_libraries(dastur_llm PRIVATE llama ggml)
set_target_properties(dastur_llm PROPERTIES LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/out")

# 16 KB page size devices (Android 15+): align ELF segments to 16 KB.
target_link_options(dastur_llm PRIVATE "-Wl,-z,max-page-size=16384")

# Keep the library small: strip symbols in the final shared object.
target_compile_options(dastur_llm PRIVATE -O2 -fvisibility=hidden -fno-exceptions -fno-rtti)
target_link_options(dastur_llm PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
