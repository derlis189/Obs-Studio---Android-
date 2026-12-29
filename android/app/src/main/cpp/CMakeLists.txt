cmake_minimum_required(VERSION 3.28...3.30)
project(obs_android_jni LANGUAGES CXX)
get_filename_component(PORT_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../.." ABSOLUTE)
include("${PORT_ROOT}/android/cmake/ObsPgo.cmake")
add_library(obs-gpu-sync SHARED android-gpu-sync.cpp)
target_compile_features(obs-gpu-sync PRIVATE cxx_std_17)
target_compile_options(obs-gpu-sync PRIVATE -O3 -flto=thin -ffunction-sections -fdata-sections)
target_link_libraries(obs-gpu-sync PRIVATE EGL GLESv3)
target_link_options(obs-gpu-sync PRIVATE -flto=thin -Wl,--gc-sections -Wl,--icf=safe -Wl,--no-undefined -Wl,-z,max-page-size=16384)
add_library(obs-graphics-probe SHARED android-graphics-probe.cpp)
target_compile_features(obs-graphics-probe PRIVATE cxx_std_17)
target_compile_options(obs-graphics-probe PRIVATE -ffunction-sections -fdata-sections)
target_include_directories(obs-graphics-probe PRIVATE "${PORT_ROOT}/out/deps/arm64-v8a/include")
target_link_libraries(obs-graphics-probe PRIVATE obs-gpu-sync android log dl EGL GLESv3 mediandk)
target_link_options(obs-graphics-probe PRIVATE -Wl,--gc-sections -Wl,--icf=safe -Wl,--no-undefined -Wl,-z,max-page-size=16384)
add_library(obs SHARED IMPORTED)
set_target_properties(obs PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/libobs-arm64/libobs/libobs.so")
add_library(obs-frontend-api SHARED IMPORTED)
set_target_properties(obs-frontend-api PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/libobs-arm64/frontend/api/libobs-frontend-api.so")
add_library(obs-android-jni SHARED obs-jni.cpp obs-session.cpp obs-flutter-engine.cpp obs-flutter-stream-utils.cpp obs-flutter-studio-ops.cpp obs-flutter-vertical.cpp android-ahb-sink.cpp android-rgba-frame.cpp android-sources.cpp android-encoders.cpp android-hw-video.cpp android-uvc.cpp android-browser.cpp android-browser-docks.cpp android-ndi.cpp android-multistream.cpp android-iso-replay.cpp android-vtuber.cpp android-graphics.cpp android-srt.cpp android-move-transition.cpp android-frame-style-filter.cpp android-bg-removal-filter.cpp android-vmix-color-filter.cpp android-vst2-filter.cpp android-voice-modulator-filter.cpp android-freeze-filter.cpp android-shader-filter.cpp android-audio-monitor.cpp android-vocal-filter.cpp mobile-media-contract.h)
target_compile_features(obs-android-jni PRIVATE cxx_std_17)
target_sources(obs-android-jni PRIVATE android-localvocal.cpp)
target_sources(obs-android-jni PRIVATE android-alpha.cpp android-audio-simd.cpp)
set_source_files_properties(
    android-alpha.cpp
    android-audio-simd.cpp
    android-ahb-sink.cpp
    android-rgba-frame.cpp
    android-encoders.cpp
    android-sources.cpp
    android-multistream.cpp
    android-hw-video.cpp
    android-uvc.cpp
    android-browser.cpp
    android-bg-removal-filter.cpp
    android-move-transition.cpp
    android-ffmpeg-output.cpp
    android-srt.cpp
    android-ndi.cpp
    obs-flutter-engine.cpp
    obs-session.cpp
    PROPERTIES COMPILE_OPTIONS "-O3;-fomit-frame-pointer"
)
option(OBS_RUST_LEVELS "Rust/NEON PCM16 levels on Android ARM64" OFF)
set(OBS_RUST_MEDIA "AUTO" CACHE STRING "Enable ARM64 Rust audio, CPU camera and core kernels (ON/OFF/AUTO)")
find_program(OBS_RUSTC rustc HINTS "${PORT_ROOT}/out/rust-ab/tool/bin" NO_CMAKE_FIND_ROOT_PATH)
set(_obs_rust_media_on OFF)
if(OBS_RUST_MEDIA STREQUAL "AUTO")
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        if(NOT OBS_RUSTC)
            message(FATAL_ERROR "arm64-v8a requires OBS_RUSTC (rustc) for OBS_RUST_CORE; pass -DOBS_RUST_MEDIA=OFF only for explicit A/B testing")
        endif()
        execute_process(
            COMMAND "${OBS_RUSTC}" --print target-libdir --target=aarch64-linux-android
            OUTPUT_VARIABLE _obs_rust_target_libdir
            OUTPUT_STRIP_TRAILING_WHITESPACE
            ERROR_QUIET
            RESULT_VARIABLE _obs_rust_probe_rc
        )
        file(GLOB _obs_rust_core_rlibs "${_obs_rust_target_libdir}/libcore-*.rlib")
        if(_obs_rust_probe_rc EQUAL 0 AND _obs_rust_core_rlibs)
            set(_obs_rust_media_on ON)
        else()
            message(FATAL_ERROR "arm64-v8a requires aarch64-linux-android Rust libcore target (install via rustup target add aarch64-linux-android)")
        endif()
    endif()
elseif(OBS_RUST_MEDIA)
    set(_obs_rust_media_on ON)
endif()
if(_obs_rust_media_on)
    set(rust_flags --cfg media)
    set_property(SOURCE android-audio-simd.cpp APPEND PROPERTY COMPILE_DEFINITIONS OBS_RUST_MEDIA)
endif()
if(OBS_RUST_LEVELS OR _obs_rust_media_on)
    if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
        message(FATAL_ERROR "OBS_RUST_LEVELS/OBS_RUST_MEDIA requires arm64-v8a")
    endif()
    if(NOT OBS_RUSTC)
        message(FATAL_ERROR "OBS_RUSTC (rustc) not found for ARM64 Rust build")
    endif()
    set(levels_obj "${CMAKE_CURRENT_BINARY_DIR}/audio-levels.o")
    add_custom_command(OUTPUT "${levels_obj}"
        COMMAND "${OBS_RUSTC}" --target=aarch64-linux-android --crate-type=lib
            ${rust_flags} --emit=obj -Cpanic=abort -Copt-level=3 -Crelocation-model=pic
            "${CMAKE_CURRENT_SOURCE_DIR}/audio-levels.rs" -o "${levels_obj}"
        DEPENDS audio-levels.rs media.rs "${OBS_RUSTC}" VERBATIM)
    set_source_files_properties("${levels_obj}" PROPERTIES GENERATED TRUE EXTERNAL_OBJECT TRUE)
    target_sources(obs-android-jni PRIVATE "${levels_obj}")
    set_property(SOURCE android-audio-simd.cpp APPEND PROPERTY COMPILE_DEFINITIONS OBS_RUST_LEVELS)

    if(_obs_rust_media_on)
        set(rust_core_lib "${CMAKE_CURRENT_BINARY_DIR}/libobs_rust_core.a")
        add_custom_command(OUTPUT "${rust_core_lib}"
            COMMAND "${OBS_RUSTC}" --target=aarch64-linux-android --crate-type=staticlib
                -Cpanic=abort -Copt-level=3 -Crelocation-model=pic -Clto=fat -Ccodegen-units=1
                "${CMAKE_CURRENT_SOURCE_DIR}/rust/obs_rust_core.rs" -o "${rust_core_lib}"
            DEPENDS
                rust/obs_rust_core.rs
                rust/audio_dsp.rs
                rust/audio_monitor_dsp.rs
                rust/bitrate_ctrl.rs
                rust/bitstream.rs
                rust/chat_proto.rs
                rust/elf_verify.rs
                rust/move_math.rs
                rust/net_proto.rs
                rust/pixel_dsp.rs
                rust/ringbuf.rs
                rust/srtla_native.rs
                rust/url_proto.rs
                rust/usb_proto.rs
                rust/uvc_ts_smoother.rs
                rust/vocal_dsp.rs
                rust/voice_modulator.rs
                rust/ws_codec.rs
                "${OBS_RUSTC}" VERBATIM)
        add_custom_target(obs_rust_core_build DEPENDS "${rust_core_lib}")
        add_dependencies(obs-android-jni obs_rust_core_build)
        target_compile_definitions(obs-android-jni PRIVATE OBS_RUST_CORE=1)
        target_link_libraries(obs-android-jni PRIVATE "${rust_core_lib}")
    endif()
endif()
if(OBS_ALPHA_SCALAR)
    set_property(SOURCE android-alpha.cpp APPEND PROPERTY COMPILE_DEFINITIONS OBS_ALPHA_SCALAR)
endif()
target_sources(obs-android-jni PRIVATE android-ffmpeg-output.cpp android-plugin-loader.cpp android-frontend-api-shim.cpp android-scene-warmup.cpp android-pgo.cpp android-scene-templates.cpp android-ptp.cpp android-rist.cpp)
target_compile_options(obs-android-jni PRIVATE -flto=thin -ffunction-sections -fdata-sections)
target_include_directories(obs-android-jni PRIVATE
    "${PORT_ROOT}/out/src/obs-studio/libobs"
    "${PORT_ROOT}/out/src/obs-studio/frontend/api"
    "${PORT_ROOT}/out/src/obs-studio/plugins/obs-vst/vst_header"
    "${PORT_ROOT}/out/libobs-arm64/config"
    "${PORT_ROOT}/out/deps/arm64-v8a/include")
target_link_options(obs-android-jni PRIVATE -flto=thin -Wl,--gc-sections -Wl,--icf=safe -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
add_library(avutil SHARED IMPORTED)
set_target_properties(avutil PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/deps/arm64-v8a/lib/libavutil.so")
add_library(swresample SHARED IMPORTED)
set_target_properties(swresample PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/deps/arm64-v8a/lib/libswresample.so")
add_library(swscale SHARED IMPORTED)
set_target_properties(swscale PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/deps/arm64-v8a/lib/libswscale.so")
add_library(avcodec SHARED IMPORTED)
set_target_properties(avcodec PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/deps/arm64-v8a/lib/libavcodec.so")
add_library(avformat SHARED IMPORTED)
set_target_properties(avformat PROPERTIES IMPORTED_LOCATION "${PORT_ROOT}/out/deps/arm64-v8a/lib/libavformat.so")

target_link_libraries(obs-android-jni PRIVATE
    obs-gpu-sync
    obs
    obs-frontend-api
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/libsrt.a"
    "${PORT_ROOT}/out/deps/arm64-v8a/lib/librist.a"
    avformat
    avcodec
    swresample
    swscale
    avutil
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
    target_sources(obs-android-jni PRIVATE ../../debug/cpp/visual-source-plugin-test.cpp)
    target_sources(obs-android-jni PRIVATE ../../debug/cpp/performance-probe.cpp ../../debug/cpp/egm-regression.cpp)
    target_compile_definitions(obs-android-jni PRIVATE OBS_ANDROID_EGM_TEST=1)
    target_include_directories(obs-android-jni PRIVATE "${CMAKE_CURRENT_LIST_DIR}")
endif()
