cmake_minimum_required(VERSION 3.22)
project(telesip LANGUAGES C)

# Native dependencies are built from the pinned, patched sources by Gradle.
# No paths to the developer's SDK or to the reference applications are needed.
set(TELESIP_PREFIX "${CMAKE_CURRENT_SOURCE_DIR}/../../../../build/native/prefix/${ANDROID_ABI}"
    CACHE PATH "Native dependency prefix for one Android ABI")

add_library(telesip SHARED jni.c engine.c calls.c pcm.c android_video.c)
target_compile_features(telesip PRIVATE c_std_11)
target_compile_definitions(telesip PRIVATE RELEASE STATIC USE_TLS USE_OPENSSL
    USE_DTLS HAVE_PTHREAD HAVE_THREADS HAVE_INTTYPES_H HAVE_ATOMIC
    $<$<CONFIG:Debug>:TS_TEST_PCM>)
target_compile_options(telesip PRIVATE -Wall -Wextra -Werror -fvisibility=hidden
    "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=.")
target_include_directories(telesip SYSTEM PRIVATE
    "${TELESIP_PREFIX}/include" "${TELESIP_PREFIX}/include/re")
target_link_options(telesip PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 -pthread)
foreach(lib IN ITEMS baresip re ssl crypto opus g722 avcodec avutil vpx x264)
    add_library(native_${lib} STATIC IMPORTED)
    set_target_properties(native_${lib} PROPERTIES
        IMPORTED_LOCATION "${TELESIP_PREFIX}/lib/lib${lib}.a")
endforeach()
target_link_libraries(telesip PRIVATE
    native_baresip native_re
    native_avcodec native_x264 native_vpx native_avutil
    native_opus native_g722 native_ssl native_crypto
    aaudio camera2ndk mediandk EGL GLESv2 log android z m dl)
