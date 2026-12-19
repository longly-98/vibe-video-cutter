cmake_minimum_required(VERSION 3.22.1)
project(cutter C)

# FFmpeg build sẵn (tĩnh) bằng scripts/build_ffmpeg_android.sh
if(NOT FFMPEG_DIR)
    set(FFMPEG_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../ffmpeg-android/${ANDROID_ABI}")
endif()
if(NOT EXISTS "${FFMPEG_DIR}/lib/libavformat.a")
    message(FATAL_ERROR "Chưa có FFmpeg tại ${FFMPEG_DIR}. Chạy scripts/build_ffmpeg_android.sh trước.")
endif()

add_library(cutter SHARED cutter_core.c cutter_jni.c)
target_include_directories(cutter PRIVATE ${FFMPEG_DIR}/include)
target_compile_options(cutter PRIVATE -O2 -Wall)
target_link_libraries(cutter
    ${FFMPEG_DIR}/lib/libavformat.a
    ${FFMPEG_DIR}/lib/libavcodec.a
    ${FFMPEG_DIR}/lib/libavutil.a
    log m)
target_link_options(cutter PRIVATE "-Wl,-Bsymbolic" "-Wl,-z,max-page-size=16384")
