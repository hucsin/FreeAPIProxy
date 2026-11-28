cmake_minimum_required(VERSION 3.22.1)
project("gutsy-native")

# ============================================================
# llama.cpp 配置
# ============================================================
set(LLAMA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

# 只构建核心库，不构建 server/bench 等工具
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_BENCH OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_CLI OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)

# 优化选项
set(LLAMA_NATIVE OFF CACHE BOOL "" FORCE)
set(LLAMA_LTO ON CACHE BOOL "" FORCE)

# 禁用 OpenMP（避免依赖 libomp.so，减少 APK 体积和兼容性问题）
set(LLAMA_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)

# 禁用不需要的后端
set(LLAMA_CUDA OFF CACHE BOOL "" FORCE)
set(LLAMA_METAL OFF CACHE BOOL "" FORCE)
set(LLAMA_VULKAN OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENCL OFF CACHE BOOL "" FORCE)
set(LLAMA_BLAS OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENBLAS OFF CACHE BOOL "" FORCE)

# ARM 优化：armv8.2-a + dotprod + i8mm（骁龙8 Gen3/至尊版支持）
set(GGML_CPU_ARM_ARCH "armv8.6-a+dotprod+i8mm" CACHE STRING "" FORCE)

# 添加 llama.cpp 子目录
add_subdirectory(${LLAMA_DIR} ${CMAKE_BINARY_DIR}/llama-build)

# ============================================================
# JNI 绑定库
# ============================================================
add_library(
    gutsy-native
    SHARED
    gutsy_native.cpp
)

target_include_directories(
    gutsy-native
    PRIVATE
    ${LLAMA_DIR}/include
    ${LLAMA_DIR}/src
    ${LLAMA_DIR}/vendor/nlohmann
)

target_link_libraries(
    gutsy-native
    PRIVATE
    llama
    log
    android
)

target_compile_options(
    gutsy-native
    PRIVATE
    -O3
    -fvisibility=hidden
)
