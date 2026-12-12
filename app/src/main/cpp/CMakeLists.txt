cmake_minimum_required(VERSION 3.22.1)
project(memcrife)

# ncnn (Tencent) prebuilt for Android with Vulkan; downloaded by the Gradle build (see app/build.gradle.kts).
set(ncnn_DIR ${NCNN_ROOT}/${ANDROID_ABI}/lib/cmake/ncnn)
find_package(ncnn REQUIRED)

add_library(memcrife SHARED rife_jni.cpp)
target_compile_options(memcrife PRIVATE -O2 -fvisibility=hidden)
target_link_libraries(memcrife ncnn android log)
# 16 KB page alignment (required for new Play Store apps on Android 15+).
target_link_options(memcrife PRIVATE "-Wl,-z,max-page-size=16384")
