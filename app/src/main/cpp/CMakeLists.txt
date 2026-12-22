cmake_minimum_required(VERSION 3.22...3.31)
project(cinemaengine LANGUAGES C CXX)

if(NOT DEFINED FFMPEG_ROOT)
    message(FATAL_ERROR "FFMPEG_ROOT not set; run native/ffmpeg/build_ffmpeg.sh")
endif()
set(FFMPEG_PREFIX ${FFMPEG_ROOT}/${ANDROID_ABI})

set(FFMPEG_LIBDIR ${FFMPEG_PREFIX}/jniLibs/${ANDROID_ABI})
foreach(lib avutil swresample avcodec avformat)
    add_library(${lib} SHARED IMPORTED)
    set_target_properties(${lib} PROPERTIES IMPORTED_LOCATION ${FFMPEG_LIBDIR}/lib${lib}.so)
endforeach()

add_library(cinemaengine SHARED
    jni_bridge.cpp
    native_log.cpp
    java_media_io.cpp
    demux_engine.cpp
    audio_packetizers.cpp
    audio_session.cpp
    packet_reader.cpp
    json_writer.cpp
    dovi_rpu.cpp
    hdr_sei.cpp
    subtitle_decoder.cpp
)

target_include_directories(cinemaengine PRIVATE ${FFMPEG_PREFIX}/include)
target_compile_definitions(cinemaengine PRIVATE __STDC_CONSTANT_MACROS)
target_link_libraries(cinemaengine
    avformat avcodec swresample avutil
    android log z
)
