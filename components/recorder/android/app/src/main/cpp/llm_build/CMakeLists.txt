cmake_minimum_required(VERSION 3.22)
project(llm CXX C)

set(CMAKE_CXX_STANDARD 17)

# Build llama + ggml statically into a single, self-contained libllm.so so it does not
# collide with whisper's separately-built shared libggml*.so (hidden symbols below).
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)   # pthreads, avoids a libomp dependency
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

add_subdirectory(${CMAKE_CURRENT_LIST_DIR}/../llama.cpp llama-build)

add_library(llm SHARED ${CMAKE_CURRENT_LIST_DIR}/../llm_jni.cpp)
target_include_directories(llm PRIVATE
    ${CMAKE_CURRENT_LIST_DIR}/../llama.cpp/include
    ${CMAKE_CURRENT_LIST_DIR}/../llama.cpp/ggml/include)
target_link_libraries(llm llama ggml android log)

# Keep the statically-linked llama/ggml symbols internal to libllm.so.
set_target_properties(llm PROPERTIES CXX_VISIBILITY_PRESET hidden C_VISIBILITY_PRESET hidden)
target_link_options(llm PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
target_compile_options(llm PRIVATE -O3)
