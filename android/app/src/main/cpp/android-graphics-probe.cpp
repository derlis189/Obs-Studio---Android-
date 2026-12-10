// SPDX-License-Identifier: GPL-2.0-or-later
// Standalone probe: no libobs, Qt, capture hosts, game code or user media.
#include <jni.h>
#include "android-gpu-sync.h"
#include <android/hardware_buffer_jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#include <nlohmann/json.hpp>
#include <chrono>
#include <cmath>
#include <cstring>
#include <dlfcn.h>
#include <string>
#include <vector>

namespace {
using json = nlohmann::json;
using Clock = std::chrono::steady_clock;
bool extension(const char *list, const char *name) {
    if (!list) return false;
    std::string text = std::string(" ") + list + " ";
    return text.find(std::string(" ") + name + " ") != std::string::npos;
}
const char *gl_string(GLenum name) {
    auto *value = glGetString(name);
    return value ? reinterpret_cast<const char *>(value) : "";
}

struct Resources {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface pbuffer = EGL_NO_SURFACE, encoder_surface = EGL_NO_SURFACE;
    EGLImageKHR image = EGL_NO_IMAGE_KHR;
    PFNEGLDESTROYIMAGEKHRPROC destroy_image = nullptr;
    AHardwareBuffer *buffer = nullptr;
    GLuint program = 0, texture = 0, vao = 0;
    GLsync fence = nullptr;
    GLuint timer_query = 0;
    PFNGLDELETEQUERIESEXTPROC delete_query = nullptr;
    AMediaCodec *codec = nullptr;
    ANativeWindow *input = nullptr;
    bool started = false;
    ~Resources() {
        if (display != EGL_NO_DISPLAY) {
            if (context != EGL_NO_CONTEXT && pbuffer != EGL_NO_SURFACE &&
                eglMakeCurrent(display, pbuffer, pbuffer, context)) {
                if (fence) glDeleteSync(fence);
                if (timer_query && delete_query) delete_query(1, &timer_query);
                if (texture) glDeleteTextures(1, &texture);
                if (vao) glDeleteVertexArrays(1, &vao);
                if (program) glDeleteProgram(program);
            }
            if (image != EGL_NO_IMAGE_KHR && destroy_image) destroy_image(display, image);
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (encoder_surface != EGL_NO_SURFACE) eglDestroySurface(display, encoder_surface);
            if (pbuffer != EGL_NO_SURFACE) eglDestroySurface(display, pbuffer);
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        }
        if (started) AMediaCodec_stop(codec);
        if (codec) AMediaCodec_delete(codec);
        if (input) ANativeWindow_release(input);
        if (buffer) AHardwareBuffer_release(buffer);
        if (display != EGL_NO_DISPLAY) eglTerminate(display);
        eglReleaseThread();
    }
};

GLuint shader(GLenum type, const char *source) {
    GLuint id = glCreateShader(type);
    glShaderSource(id, 1, &source, nullptr); glCompileShader(id);
    GLint ok = 0; glGetShaderiv(id, GL_COMPILE_STATUS, &ok);
    if (!ok) { glDeleteShader(id); return 0; }
    return id;
}

json vulkan_info() {
    json result = {{"available", false}};
    void *library = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) return result;
    auto get = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(library, "vkGetInstanceProcAddr"));
    auto create = get ? reinterpret_cast<PFN_vkCreateInstance>(get(nullptr, "vkCreateInstance")) : nullptr;
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "OBS graphics diagnostic"; app.apiVersion = VK_API_VERSION_1_0;
    VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO}; info.pApplicationInfo = &app;
    VkInstance instance{};
    if (create && create(&info, nullptr, &instance) == VK_SUCCESS) {
        auto destroy = reinterpret_cast<PFN_vkDestroyInstance>(get(instance, "vkDestroyInstance"));
        auto enumerate = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(get(instance, "vkEnumeratePhysicalDevices"));
        auto properties = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(get(instance, "vkGetPhysicalDeviceProperties"));
        uint32_t count = 0;
        if (enumerate && properties && enumerate(instance, &count, nullptr) == VK_SUCCESS && count > 0 && count < 32) {
            std::vector<VkPhysicalDevice> devices(count);
            if (enumerate(instance, &count, devices.data()) == VK_SUCCESS) {
                VkPhysicalDeviceProperties props{}; properties(devices[0], &props);
                result = {{"available", true}, {"gpu", props.deviceName}, {"vendorId", props.vendorID},
                    {"apiVersion", props.apiVersion}, {"driverVersion", props.driverVersion}};
            }
        }
        if (destroy) destroy(instance, nullptr);
    }
    dlclose(library);
    return result;
}


json image_lease_test(JNIEnv *env, EGLDisplay display, GLuint original_texture) {
    json result = {{"pass", false}, {"frames", 0}};
    jclass fixture_class = env->FindClass("org/obsandroid/port/GraphicsProbeFrames");
    if (!fixture_class) { env->ExceptionClear(); return result; }
    jmethodID ctor = env->GetMethodID(fixture_class, "<init>", "()V");
    jmethodID next = env->GetMethodID(fixture_class, "next", "(I)Lorg/obsandroid/port/GpuImageLease;");
    jmethodID stop = env->GetMethodID(fixture_class, "close", "()V");
    jobject fixture = env->NewObject(fixture_class, ctor);
    if (env->ExceptionCheck() || !fixture) { env->ExceptionClear(); env->DeleteLocalRef(fixture_class); return result; }
    auto client = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    auto create = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
    auto destroy = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
    auto bind = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    uint64_t sync_ns = 0, async_ns = 0; int sync_count = 0, async_count = 0, frames = 0;
    for (int i = 0; i < 24; ++i) {
        int red = (i * 17 + 31) % 256, green = (i * 29 + 67) % 256, blue = (i * 7 + 109) % 256;
        jint color = jint(0xff000000u | (uint32_t(red) << 16) | (uint32_t(green) << 8) | uint32_t(blue));
        jobject lease = env->CallObjectMethod(fixture, next, color);
        if (env->ExceptionCheck() || !lease) { env->ExceptionClear(); break; }
        jclass lease_class = env->GetObjectClass(lease);
        jfieldID image_field = env->GetFieldID(lease_class, "image", "Landroid/media/Image;");
        jmethodID allow = env->GetMethodID(lease_class, "allowAsync", "()Z");
        jmethodID submitted = env->GetMethodID(lease_class, "submitted", "(I)Z");
        jmethodID close_lease = env->GetMethodID(lease_class, "close", "()V");
        jobject image = env->GetObjectField(lease, image_field);
        jclass image_class = env->GetObjectClass(image);
        jobject java_buffer = env->CallObjectMethod(image, env->GetMethodID(image_class, "getHardwareBuffer", "()Landroid/hardware/HardwareBuffer;"));
        AHardwareBuffer *buffer = java_buffer ? AHardwareBuffer_fromHardwareBuffer(env, java_buffer) : nullptr;
        EGLImageKHR egl_image = EGL_NO_IMAGE_KHR; GLuint texture = 0;
        if (buffer && client && create && destroy && bind) {
            const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
            egl_image = create(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client(buffer), attrs);
        }
        bool ok = egl_image != EGL_NO_IMAGE_KHR;
        if (ok) {
            glGenTextures(1, &texture); glBindTexture(GL_TEXTURE_2D, texture); bind(GL_TEXTURE_2D, egl_image);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            uint8_t pixel[4]{}; glReadPixels(32, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
            ok = std::abs(int(pixel[0]) - red) <= 2 && std::abs(int(pixel[1]) - green) <= 2 && std::abs(int(pixel[2]) - blue) <= 2;
            // Queue more reads after verification, so image retirement must honor GPU completion.
            for (int draw = 0; draw < 16; ++draw) glDrawArrays(GL_TRIANGLES, 0, 3);
        }
        const bool asynchronous = (i % 2) != 0 && env->CallBooleanMethod(lease, allow);
        const auto start = Clock::now();
        int fd = android_gpu_release_fence(asynchronous);
        auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - start).count();
        if (fd >= 0) { async_ns += elapsed; ++async_count; }
        else { sync_ns += elapsed; ++sync_count; }
        env->CallBooleanMethod(lease, submitted, fd);
        if (texture) glDeleteTextures(1, &texture);
        if (egl_image != EGL_NO_IMAGE_KHR) destroy(display, egl_image);
        if (java_buffer) {
            jclass buffer_class = env->GetObjectClass(java_buffer);
            env->CallVoidMethod(java_buffer, env->GetMethodID(buffer_class, "close", "()V"));
            env->DeleteLocalRef(buffer_class); env->DeleteLocalRef(java_buffer);
        }
        env->CallVoidMethod(lease, close_lease);
        env->DeleteLocalRef(image_class); env->DeleteLocalRef(image);
        env->DeleteLocalRef(lease_class); env->DeleteLocalRef(lease);
        if (env->ExceptionCheck()) { env->ExceptionClear(); break; }
        if (!ok || glGetError() != GL_NO_ERROR) break;
        ++frames;
    }
    env->CallVoidMethod(fixture, stop);
    bool retired = !env->ExceptionCheck(); if (!retired) env->ExceptionClear();
    env->DeleteLocalRef(fixture); env->DeleteLocalRef(fixture_class);
    glBindTexture(GL_TEXTURE_2D, original_texture);
    result["frames"] = frames; result["pass"] = frames == 24 && retired;
    result["asyncFrames"] = async_count; result["syncFrames"] = sync_count;
    result["asyncReleaseCpuMs"] = async_count ? double(async_ns) / async_count / 1e6 : 0.0;
    result["syncReleaseCpuMs"] = sync_count ? double(sync_ns) / sync_count / 1e6 : 0.0;
    return result;
}

json run(JNIEnv *env, const std::string &codec_name, const json &request) {
    const auto start = Clock::now();
    Resources r;
    const int width = request.value("width", 320), height = request.value("height", 240);
    const int fps = request.value("fps", 30), bitrate = request.value("bitrate", 1000000);
    const std::string mime = request.value("mime", std::string("video/avc"));
    if (width < 16 || height < 16 || width > 4096 || height > 4096 || fps < 1 || fps > 120)
        return json{{"compatible", false}, {"failedStage", "invalidCodecRequest"}};
    json report = {{"compatible", false}, {"schema", 1}, {"scope", "EGL/GLES + RGBA AHB + H264 Surface"}};
    auto fail = [&](const char *stage) {
        report["failedStage"] = stage;
        report["eglError"] = eglGetError();
        report["glError"] = glGetError();
        return report;
    };
    r.display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (r.display == EGL_NO_DISPLAY || !eglInitialize(r.display, nullptr, nullptr)) return fail("eglInitialize");
    const char *extensions = eglQueryString(r.display, EGL_EXTENSIONS);
    report["eglVendor"] = eglQueryString(r.display, EGL_VENDOR);
    report["windowSrgbColorspace"] = extension(extensions, "EGL_KHR_gl_colorspace");
    report["imageColorspace"] = extension(extensions, "EGL_EXT_image_gl_colorspace");
    report["nativeFence"] = extension(extensions, "EGL_ANDROID_native_fence_sync");
    EGLConfig config{}; EGLint count = 0;
    const EGLint config_attrs[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT | EGL_WINDOW_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_RECORDABLE_ANDROID, EGL_TRUE, EGL_NONE};
    if (!eglChooseConfig(r.display, config_attrs, &config, 1, &count) || !count) return fail("recordableEglConfig");
    const EGLint context_attrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    r.context = eglCreateContext(r.display, config, EGL_NO_CONTEXT, context_attrs);
    const EGLint surface_attrs[] = {EGL_WIDTH, 64, EGL_HEIGHT, 64, EGL_NONE};
    r.pbuffer = eglCreatePbufferSurface(r.display, config, surface_attrs);
    if (r.context == EGL_NO_CONTEXT || r.pbuffer == EGL_NO_SURFACE ||
        !eglMakeCurrent(r.display, r.pbuffer, r.pbuffer, r.context)) return fail("glesContext");
    GLint major = 0, minor = 0; glGetIntegerv(GL_MAJOR_VERSION, &major); glGetIntegerv(GL_MINOR_VERSION, &minor);
    report["renderer"] = gl_string(GL_RENDERER); report["glVersion"] = gl_string(GL_VERSION);
    report["glVendor"] = gl_string(GL_VENDOR);
    if (major < 3 || (major == 3 && minor < 2)) return fail("GLES32");
    auto gl_has_ext = [](const char *target) {
        GLint n = 0;
        glGetIntegerv(GL_NUM_EXTENSIONS, &n);
        for (GLint i = 0; i < n; ++i) {
            const char *ext = reinterpret_cast<const char *>(glGetStringi(GL_EXTENSIONS, GLuint(i)));
            if (ext && std::strcmp(ext, target) == 0) return true;
        }
        return false;
    };
    const bool has_srgb_decode = gl_has_ext("GL_EXT_texture_sRGB_decode");
    const bool has_srgb_write = gl_has_ext("GL_EXT_sRGB_write_control");
    report["textureSrgbDecode"] = has_srgb_decode;
    report["srgbWriteControl"] = has_srgb_write;
    if (!has_srgb_decode || !has_srgb_write) return fail("sRgbExtensions");
    const char *vs = "#version 300 es\nout vec2 uv;void main(){vec2 p=vec2(gl_VertexID==1?3.:-1.,gl_VertexID==2?3.:-1.);gl_Position=vec4(p,0,1);uv=p*.5+.5;}";
    const char *fs = "#version 300 es\nprecision highp float;in vec2 uv;uniform sampler2D image;uniform vec4 multiplier;out vec4 color;void main(){color=texture(image,uv)*multiplier;}";
    GLuint vertex = shader(GL_VERTEX_SHADER, vs), fragment = shader(GL_FRAGMENT_SHADER, fs);
    if (!vertex || !fragment) { if (vertex) glDeleteShader(vertex); if (fragment) glDeleteShader(fragment); return fail("shaderCompile"); }
    r.program = glCreateProgram(); glAttachShader(r.program, vertex); glAttachShader(r.program, fragment);
    glLinkProgram(r.program); glDeleteShader(vertex); glDeleteShader(fragment);
    GLint linked = 0; glGetProgramiv(r.program, GL_LINK_STATUS, &linked);
    if (!linked) return fail("shaderLink");
    glGenVertexArrays(1, &r.vao); glBindVertexArray(r.vao); glUseProgram(r.program);
    glUniform1i(glGetUniformLocation(r.program, "image"), 0);
    const GLint multiplier = glGetUniformLocation(r.program, "multiplier");
    glUniform4f(multiplier, 1, 1, 1, 1);
    AHardwareBuffer_Desc desc{}; desc.width = 64; desc.height = 64; desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    if (AHardwareBuffer_allocate(&desc, &r.buffer) != 0) return fail("ahbAllocate");
    void *pixels = nullptr;
    if (AHardwareBuffer_lock(r.buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &pixels) != 0) return fail("ahbLock");
    AHardwareBuffer_describe(r.buffer, &desc);
    for (uint32_t y = 0; y < 64; ++y) for (uint32_t x = 0; x < 64; ++x) {
        auto *pixel = static_cast<uint8_t *>(pixels) + (y * desc.stride + x) * 4;
        pixel[0] = 51; pixel[1] = 102; pixel[2] = 153; pixel[3] = 255;
    }
    AHardwareBuffer_unlock(r.buffer, nullptr);
    auto client = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    auto create = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
    r.destroy_image = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
    auto bind = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    if (!client || !create || !r.destroy_image || !bind) return fail("ahbExtensions");
    const EGLint image_attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    r.image = create(r.display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client(r.buffer), image_attrs);
    if (r.image == EGL_NO_IMAGE_KHR) return fail("ahbImport");
    glGenTextures(1, &r.texture); glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, r.texture);
    bind(GL_TEXTURE_2D, r.image);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glViewport(0, 0, 64, 64); glDrawArrays(GL_TRIANGLES, 0, 3);
    r.fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0); glFlush();
    if (!r.fence) return fail("gpuFenceCreate");
    GLenum waited = glClientWaitSync(r.fence, GL_SYNC_FLUSH_COMMANDS_BIT, 2000000000ULL);
    if (waited != GL_ALREADY_SIGNALED && waited != GL_CONDITION_SATISFIED) return fail("gpuFenceWait");
    uint8_t readback[4]{}; glReadPixels(32, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, readback);
    if (glGetError() != GL_NO_ERROR || std::abs(int(readback[0]) - 51) > 2 ||
        std::abs(int(readback[1]) - 102) > 2 || std::abs(int(readback[2]) - 153) > 2) return fail("ahbPixels");
    report["ahbPixels"] = {readback[0], readback[1], readback[2], readback[3]};
    report["ahbRgbaImport"] = true; report["gpuFence"] = true;
    // Test source-alpha compositing and sRGB sampling, rather than trusting extension strings.
    glClearColor(0, 0, 1, 1); glClear(GL_COLOR_BUFFER_BIT);
    glUniform4f(multiplier, 5, 0, 0, 0.5f);
    glEnable(GL_BLEND); glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    glDrawArrays(GL_TRIANGLES, 0, 3); glReadPixels(32, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, readback);
    glDisable(GL_BLEND); glUniform4f(multiplier, 1, 1, 1, 1);
    if (std::abs(int(readback[0]) - 128) > 3 || readback[1] > 2 || std::abs(int(readback[2]) - 127) > 3) return fail("alphaBlendPixels");
    report["alphaBlend"] = true;
    GLuint srgb_texture = 0; glGenTextures(1, &srgb_texture); glBindTexture(GL_TEXTURE_2D, srgb_texture);
    const uint8_t grey[] = {128,128,128,255};
    glTexImage2D(GL_TEXTURE_2D, 0, GL_SRGB8_ALPHA8, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, grey);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glDrawArrays(GL_TRIANGLES, 0, 3); glReadPixels(32, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, readback);
    glDeleteTextures(1, &srgb_texture); glBindTexture(GL_TEXTURE_2D, r.texture);
    if (std::abs(int(readback[0]) - 55) > 3 || std::abs(int(readback[1]) - 55) > 3 || std::abs(int(readback[2]) - 55) > 3) return fail("sRgbSamplePixels");
    report["sRgbSampling"] = true;
    report["imageRetirement"] = image_lease_test(env, r.display, r.texture);
    if (!report["imageRetirement"].value("pass", false)) return fail("imageRetirement");
    report["nativeFenceUsable"] = report["imageRetirement"].value("asyncFrames", 0) > 0;
    if (codec_name.empty()) return fail("hardwareVideoUnavailable");
    r.codec = AMediaCodec_createCodecByName(codec_name.c_str());
    if (!r.codec) return fail("codecCreate");
    AMediaFormat *format = AMediaFormat_new();
    AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime.c_str());
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, width); AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, height);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_FORMAT, 0x7F000789);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BIT_RATE, bitrate);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_FRAME_RATE, fps); AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
    media_status_t configured = AMediaCodec_configure(r.codec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
    AMediaFormat_delete(format);
    if (configured != AMEDIA_OK || AMediaCodec_createInputSurface(r.codec, &r.input) != AMEDIA_OK) return fail("codecConfigureSurface");
    if (AMediaCodec_start(r.codec) != AMEDIA_OK) return fail("codecStart");
    r.started = true;
    r.encoder_surface = eglCreateWindowSurface(r.display, config, r.input, nullptr);
    if (r.encoder_surface == EGL_NO_SURFACE || !eglMakeCurrent(r.display, r.encoder_surface, r.encoder_surface, r.context)) return fail("codecEglSurface");
    auto timestamp = reinterpret_cast<PFNEGLPRESENTATIONTIMEANDROIDPROC>(eglGetProcAddress("eglPresentationTimeANDROID"));
    if (!timestamp) return fail("codecPresentationTime");
    auto begin_query = reinterpret_cast<PFNGLBEGINQUERYEXTPROC>(eglGetProcAddress("glBeginQueryEXT"));
    auto end_query = reinterpret_cast<PFNGLENDQUERYEXTPROC>(eglGetProcAddress("glEndQueryEXT"));
    auto get_query = reinterpret_cast<PFNGLGETQUERYOBJECTUIVEXTPROC>(eglGetProcAddress("glGetQueryObjectuivEXT"));
    auto get_time = reinterpret_cast<PFNGLGETQUERYOBJECTUI64VEXTPROC>(eglGetProcAddress("glGetQueryObjectui64vEXT"));
    auto gen_query = reinterpret_cast<PFNGLGENQUERIESEXTPROC>(eglGetProcAddress("glGenQueriesEXT"));
    auto query_bits = reinterpret_cast<PFNGLGETQUERYIVEXTPROC>(eglGetProcAddress("glGetQueryivEXT"));
    r.delete_query = reinterpret_cast<PFNGLDELETEQUERIESEXTPROC>(eglGetProcAddress("glDeleteQueriesEXT"));
    if (extension(gl_string(GL_EXTENSIONS), "GL_EXT_disjoint_timer_query") && begin_query && end_query &&
        get_query && get_time && gen_query && query_bits && r.delete_query) {
        GLint bits = 0; query_bits(GL_TIME_ELAPSED_EXT, GL_QUERY_COUNTER_BITS_EXT, &bits);
        if (bits > 0) gen_query(1, &r.timer_query);
    }
    for (int frame = 0; frame < 3; ++frame) {
        if (frame == 0 && r.timer_query) begin_query(GL_TIME_ELAPSED_EXT, r.timer_query);
        glViewport(0, 0, width, height); glDrawArrays(GL_TRIANGLES, 0, 3);
        if (frame == 0 && r.timer_query) end_query(GL_TIME_ELAPSED_EXT);
        timestamp(r.display, r.encoder_surface, 1000000000LL + frame * (1000000000LL / fps));
        if (!eglSwapBuffers(r.display, r.encoder_surface)) return fail("codecSwap");
    }
    if (AMediaCodec_signalEndOfInputStream(r.codec) != AMEDIA_OK) return fail("codecEos");
    int packets = 0; size_t bytes = 0; bool eos = false;
    const auto deadline = Clock::now() + std::chrono::seconds(3);
    while (!eos && Clock::now() < deadline) {
        AMediaCodecBufferInfo info{};
        ssize_t index = AMediaCodec_dequeueOutputBuffer(r.codec, &info, 10000);
        if (index >= 0) {
            if (info.size > 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) { ++packets; bytes += size_t(info.size); }
            eos = (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0;
            AMediaCodec_releaseOutputBuffer(r.codec, size_t(index), false);
        } else if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat *output = AMediaCodec_getOutputFormat(r.codec);
            if (output) AMediaFormat_delete(output);
        }
    }
    if (!packets || !eos) return fail("codecOutput");
    report["codec"] = codec_name; report["encodedPackets"] = packets; report["encodedBytes"] = bytes;
    report["h264Surface"] = mime == "video/avc"; report["hevcSurface"] = mime == "video/hevc";
    report["width"] = width; report["height"] = height; report["fps"] = fps; report["mime"] = mime;
    report["compatible"] = true;
    report["gpuTimingAvailable"] = false;
    if (r.timer_query) {
        GLuint ready = 0; GLint disjoint = 0;
        get_query(r.timer_query, GL_QUERY_RESULT_AVAILABLE_EXT, &ready);
        glGetIntegerv(GL_GPU_DISJOINT_EXT, &disjoint);
        if (ready && !disjoint) {
            GLuint64 elapsed = 0; get_time(r.timer_query, GL_QUERY_RESULT_EXT, &elapsed);
            report["gpuDrawMs"] = double(elapsed) / 1e6;
            report["gpuTimingAvailable"] = true;
        }
    }
    report["vulkan"] = vulkan_info();
    report["elapsedMs"] = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start).count();
    return report;
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_GraphicsProbeService_nativeProbe(JNIEnv *env, jclass, jstring name, jstring config)
{
    const char *text = name ? env->GetStringUTFChars(name, nullptr) : nullptr;
    std::string codec = text ? text : "";
    if (text) env->ReleaseStringUTFChars(name, text);
    std::string result;
    const char *settings = config ? env->GetStringUTFChars(config, nullptr) : nullptr;
    std::string request = settings ? settings : "{}";
    if (settings) env->ReleaseStringUTFChars(config, settings);
    try { result = run(env, codec, json::parse(request)).dump(); }
    catch (const std::exception &error) { result = json{{"compatible", false}, {"failedStage", "nativeException"}}.dump(); }
    return env->NewStringUTF(result.c_str());
}
