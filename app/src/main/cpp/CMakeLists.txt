cmake_minimum_required(VERSION 3.22.1)
project(memcrife)

# ncnn (Tencent) prebuilt for Android with Vulkan; downloaded by the Gradle build (see app/build.gradle.kts).
set(ncnn_DIR ${NCNN_ROOT}/${ANDROID_ABI}/lib/cmake/ncnn)
find_package(ncnn REQUIRED)

# GridSample on the GPU (ncnn only has it on the CPU): shader turned into a C header at build time.
set(SHADER_COMP_HEADER ${CMAKE_CURRENT_BINARY_DIR}/gridsample.comp.hex.h)
add_custom_command(
    OUTPUT ${SHADER_COMP_HEADER}
    COMMAND ${CMAKE_COMMAND} -DSHADER_SRC=${CMAKE_CURRENT_SOURCE_DIR}/gridsample.comp -DSHADER_COMP_HEADER=${SHADER_COMP_HEADER}
            -P ${CMAKE_CURRENT_SOURCE_DIR}/generate_shader_comp_header.cmake
    DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/gridsample.comp
    COMMENT "Preprocessing shader gridsample.comp"
    VERBATIM)
add_custom_target(memcrife_shaders DEPENDS ${SHADER_COMP_HEADER})

add_library(memcrife SHARED rife_jni.cpp gridsample_vk.cpp)
add_dependencies(memcrife memcrife_shaders)
target_include_directories(memcrife PRIVATE ${CMAKE_CURRENT_BINARY_DIR} ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(memcrife PRIVATE -O2 -fvisibility=hidden -fopenmp)
target_link_libraries(memcrife ncnn android log)
# 16 KB page alignment (required for new Play Store apps on Android 15+).
target_link_options(memcrife PRIVATE "-Wl,-z,max-page-size=16384")
