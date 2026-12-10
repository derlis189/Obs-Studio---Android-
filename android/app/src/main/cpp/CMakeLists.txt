cmake_minimum_required(VERSION 3.28...3.30)
project(obs_android_jni LANGUAGES CXX)
get_filename_component(PORT_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../.." ABSOLUTE)
include("${PORT_ROOT}/android/cmake/ObsPgo.cmake")
add_library(obs-gpu-sync SHARED android-gpu-sync.cpp)
target_compile_features(obs-gpu-sync PRIVATE cxx_std_17)
target_link_libraries(obs-gpu-sync PRIVATE EGL GLESv3)
target_link_options(obs-gpu-sync PRIVATE -Wl,--no-undefined -Wl,-z,max-page-size=16384)
add_library(obs-graphics-probe SHARED android-graphics-probe.cpp)
target_compile_features(obs-graphics-probe PRIVATE cxx_std_17)
target_include_directories(obs-graphics-probe PRIVATE "${PORT_ROOT}/out/deps/arm64-v8a/include")
target_link_libraries(obs-graphics-probe PRIVATE obs-gpu-sync android log dl EGL GLESv3 mediandk)
target_link_options(obs-graphics-probe PRIVATE -Wl,--no-undefined -Wl,-z,max-page-size=16384)
add_library(obs SHARED IMPORTED)
set_target_properties(obs PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/libobs-arm64/libobs/libobs.so")
add_library(obs-frontend-api SHARED IMPORTED)
set_target_properties(obs-frontend-api PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/libobs-arm64/frontend/api/libobs-frontend-api.so")
add_library(obs-android-jni SHARED obs-jni.cpp obs-session.cpp obs-flutter-engine.cpp obs-flutter-studio-ops.cpp android-ahb-sink.cpp android-rgba-frame.cpp android-sources.cpp android-encoders.cpp android-hw-video.cpp android-uvc.cpp android-browser.cpp android-browser-docks.cpp android-ndi.cpp android-multistream.cpp android-iso-replay.cpp android-vtuber.cpp android-graphics.cpp android-srt.cpp android-move-transition.cpp android-frame-style-filter.cpp android-bg-removal-filter.cpp android-vmix-color-filter.cpp android-vst2-filter.cpp android-voice-modulator-filter.cpp android-freeze-filter.cpp android-shader-filter.cpp android-audio-monitor.cpp mobile-media-contract.h)
target_compile_features(obs-android-jni PRIVATE cxx_std_17)
target_sources(obs-android-jni PRIVATE android-ffmpeg-output.cpp android-plugin-loader.cpp android-frontend-api-shim.cpp android-scene-warmup.cpp android-pgo.cpp android-scene-templates.cpp)
target_compile_options(obs-android-jni PRIVATE -flto=thin)
target_include_directories(obs-android-jni PRIVATE
    "${PORT_ROOT}/out/src/obs-studio/libobs"
    "${PORT_ROOT}/out/src/obs-studio/frontend/api"
    "${PORT_ROOT}/out/src/obs-studio/plugins/obs-vst/vst_header"
    "${PORT_ROOT}/out/libobs-arm64/config"
    "${PORT_ROOT}/out/deps/arm64-v8a/include")
target_link_options(obs-android-jni PRIVATE -flto=thin -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
target_link_libraries(obs-android-jni PRIVATE
    obs-gpu-sync
    obs
    obs-frontend-api
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libsrt.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libavformat.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libavcodec.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libswresample.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libswscale.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libavutil.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libmbedtls.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libmbedx509.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libmbedcrypto.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libeverest.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libp256m.a"
    z
    android
    jnigraphics
    EGL
    GLESv3
    log
    mediandk
    aaudio)

if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_sources(obs-android-jni PRIVATE ../../debug/cpp/performance-probe.cpp ../../debug/cpp/egm-regression.cpp)
    target_compile_definitions(obs-android-jni PRIVATE OBS_ANDROID_EGM_TEST=1)
    target_include_directories(obs-android-jni PRIVATE "${CMAKE_CURRENT_LIST_DIR}")
endif()
