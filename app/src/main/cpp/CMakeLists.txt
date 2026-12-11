cmake_minimum_required(VERSION 3.22.1)
project(vuya CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT EXISTS "${FFMPEG_DIR}/${ANDROID_ABI}/lib/libavcodec.so")
    message(FATAL_ERROR "FFmpeg for ${ANDROID_ABI} missing. Run scripts/build-ffmpeg.sh first.")
endif()
if(NOT EXISTS "${OVR_SDK_DIR}/VrApi/Include/VrApi.h")
    message(FATAL_ERROR "Oculus Mobile SDK not found at '${OVR_SDK_DIR}'. Set ovr.sdk.dir in local.properties.")
endif()

add_library(vrapi SHARED IMPORTED)
set_target_properties(vrapi PROPERTIES
    IMPORTED_LOCATION "${OVR_SDK_DIR}/VrApi/Libs/Android/${ANDROID_ABI}/Release/libvrapi.so"
    INTERFACE_INCLUDE_DIRECTORIES "${OVR_SDK_DIR}/VrApi/Include")

foreach(lib avutil swresample swscale avcodec avformat)
    add_library(${lib} SHARED IMPORTED)
    set_target_properties(${lib} PROPERTIES
        IMPORTED_LOCATION "${FFMPEG_DIR}/${ANDROID_ABI}/lib/lib${lib}.so"
        INTERFACE_INCLUDE_DIRECTORIES "${FFMPEG_DIR}/${ANDROID_ABI}/include")
endforeach()

add_library(native_app_glue STATIC
    ${ANDROID_NDK}/sources/android/native_app_glue/android_native_app_glue.c)
target_include_directories(native_app_glue PUBLIC ${ANDROID_NDK}/sources/android/native_app_glue)

add_library(vuya SHARED
    main.cpp
    renderer.cpp
    player.cpp
    smb_io.cpp
    thumbnail.cpp
    audio_out.cpp
    time_stretch.cpp)

target_compile_options(vuya PRIVATE -Wall -Wno-unused-function)
# Keep the NativeActivity entry point that android_native_app_glue provides.
target_link_options(vuya PRIVATE -u ANativeActivity_onCreate)
target_link_libraries(vuya
    native_app_glue vrapi
    avformat avcodec swscale swresample avutil
    android jnigraphics log EGL GLESv3 OpenSLES)
