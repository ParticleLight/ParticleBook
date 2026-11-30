cmake_minimum_required(VERSION 3.22)
# libmobi 是 C99，桥接层是 C++17：两种语言都要在本工程里启用。
project(pbcore C CXX)

# ---------------------------------------------------------------------------
# libmobi 0.12（vendored，LGPL-3.0，见 third_party/libmobi/COPYING 与 README.md）
#
# 下面这些开关必须在 add_subdirectory 之前以 CACHE FORCE 写入：libmobi 顶层用
# option() 定义它们，普通 set() 会被 option() 的缓存默认值顶掉，编出来的库行为就和
# P0 spike 验证过的配置不一致。
#
# USE_LIBXML2=OFF：NDK 里没有 libxml2，OPF 走 libmobi 自带的 xmlwriter。
# USE_ZLIB=OFF + USE_MINIZ=ON：libmobi 用 find_package(ZLIB) 探测系统 zlib，
#   NDK 的 zlib 只以 sysroot 形式存在、没有 CMake 包配置，所以改用内置 miniz。
# USE_ENCRYPTION=ON：加密书要能被识别并明确拒绝，而不是解出一堆乱码正文。
# TOOLS_STATIC=OFF：命令行工具不进 APK（见下面的 EXCLUDE_FROM_ALL）。
# ---------------------------------------------------------------------------
set(LIBMOBI_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/libmobi")
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(USE_ENCRYPTION ON CACHE BOOL "" FORCE)
set(USE_LIBXML2 OFF CACHE BOOL "" FORCE)
set(USE_ZLIB OFF CACHE BOOL "" FORCE)
set(USE_MINIZ ON CACHE BOOL "" FORCE)
set(USE_XMLWRITER ON CACHE BOOL "" FORCE)
set(MOBI_DEBUG OFF CACHE BOOL "" FORCE)
set(TOOLS_STATIC OFF CACHE BOOL "" FORCE)

# EXCLUDE_FROM_ALL 只挡 mobitool / mobimeta / mobidrm 三个可执行文件；
# mobi 这个库目标仍然会因为下面 target_link_libraries 的依赖关系被构建出来。
add_subdirectory("${LIBMOBI_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/libmobi" EXCLUDE_FROM_ALL)

# libmobi 编出来是独立的 libmobi.so。AGP 只打包「落在 ABI 输出目录里」的共享库，
# 所以把它的输出目录对齐到 pbcore 的目录，避免运行时 System.loadLibrary("pbcore")
# 因为找不到 libmobi.so 而失败。
if(CMAKE_LIBRARY_OUTPUT_DIRECTORY)
    set_target_properties(mobi PROPERTIES
            LIBRARY_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
endif()

add_library(pbcore SHARED
        jni_stub.cpp
        mobi_document.cpp
        mobi_bridge.cpp)
target_compile_features(pbcore PRIVATE cxx_std_17)
target_compile_options(pbcore PRIVATE -Wall)
# mobi.h 只依赖标准头，但 libmobi 的 src/ 目录里放着它的全部头文件，统一加进来。
target_include_directories(pbcore PRIVATE "${LIBMOBI_DIR}/src")
target_link_libraries(pbcore PRIVATE mobi log)
