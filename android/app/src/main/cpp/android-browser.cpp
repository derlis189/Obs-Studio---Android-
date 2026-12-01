#include "android-ahb-sink.h"
#include "android-gpu-sync.h"
#include "android-jni-guard.h"
#include "android-session-gate.h"
#include "android-rgba-frame.h"
// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-browser.h"
#include <obs-module.h>
#include <graphics/graphics.h>
#include <jni.h>
#include <android/log.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <atomic>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
struct BrowserHwState : AndroidAhbSink {
    std::mutex mutex;
    AHardwareBuffer *pending_ahb{};
    int pending_w{0}, pending_h{0};
    std::atomic<bool> active{false};
    std::atomic<uint32_t> reported_w{0};
    std::atomic<uint32_t> reported_h{0};

    void clear_pending() {
        AHardwareBuffer *old = nullptr;
        {
            std::lock_guard<std::mutex> lock(mutex);
            old = pending_ahb;
            pending_ahb = nullptr;
            pending_w = pending_h = 0;
        }
        if (old) AHardwareBuffer_release(old);
        active.store(false, std::memory_order_release);
    }
};

void blit_browser_ahb(BrowserHwState &hw, AHardwareBuffer *ahb, int w, int h, int64_t inst_id)
{
    if (!ahb || w <= 0 || h <= 0) return;
    if (hw.blit(ahb, uint32_t(w), uint32_t(h), AndroidOesBlitMode::OpaqueLinear) && !hw.logged_active) {
        hw.logged_active = true;
        blog(LOG_INFO, "[android-browser] Zero-copy HardwareBuffer frame active id=%lld (%dx%d)",
             static_cast<long long>(inst_id), w, h);
    }
}

std::mutex g_browser_mutex;
JavaVM *g_browser_jvm = nullptr;
jclass g_browser_host_class = nullptr;
jmethodID g_mid_create_update = nullptr;
jmethodID g_mid_set_visible = nullptr;
jmethodID g_mid_reload = nullptr;
jmethodID g_mid_interact = nullptr;
jmethodID g_mid_destroy = nullptr;
jmethodID g_mid_destroy_all = nullptr;

std::atomic<int64_t> g_browser_id_seq{0};
bool g_browser_registered = false;

struct BrowserSourceInstance {
    AndroidRgbaFrame frame;
    BrowserHwState hw;
    int64_t id{};
    obs_source_t *source{};
    bool is_local_file{false};
    std::string url;
    std::string local_file;
    std::string css;
    std::atomic<int> width{1280};
    std::atomic<int> height{720};
    int fps{30};
    bool transparent{true};
    std::atomic<bool> capture_audio{false};
    bool shutdown_when_hidden{false};
    std::atomic<bool> showing{true};
};

std::unordered_map<int64_t, std::shared_ptr<BrowserSourceInstance>> g_instances;

std::string build_effective_url(const BrowserSourceInstance *inst)
{
    if (inst->is_local_file) {
        if (inst->local_file.empty()) return "about:blank";
        if (inst->local_file.rfind("file://", 0) == 0 ||
            inst->local_file.rfind("http://", 0) == 0 ||
            inst->local_file.rfind("https://", 0) == 0) {
            return inst->local_file;
        }
        return std::string("file://") + inst->local_file;
    }
    if (inst->url.empty()) return "about:blank";
    if (inst->url.find("://") == std::string::npos && inst->url.rfind("about:", 0) != 0) {
        return std::string("https://") + inst->url;
    }
    return inst->url;
}

void push_config_to_java(const BrowserSourceInstance *inst)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_browser_host_class;
        mid = g_mid_create_update;
    }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;

    std::string effective = build_effective_url(inst);
    bool visible = inst->showing;

    jstring jUrl = guard.env()->NewStringUTF(effective.c_str());
    jstring jCss = guard.env()->NewStringUTF(inst->css.c_str());
    guard.env()->CallStaticVoidMethod(
        cls, mid,
        jlong(inst->id), jUrl,
        jint(inst->width), jint(inst->height), jint(inst->fps),
        jboolean(inst->transparent), jCss, jboolean(visible), jboolean(inst->shutdown_when_hidden), jboolean(inst->capture_audio));
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
    guard.env()->DeleteLocalRef(jUrl);
    guard.env()->DeleteLocalRef(jCss);
}

void call_java_id_bool(jmethodID mid, int64_t id, bool flag)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_browser_host_class;
    }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    guard.env()->CallStaticVoidMethod(cls, mid, jlong(id), jboolean(flag));
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
}

void call_java_id_only(jmethodID mid, int64_t id)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_browser_host_class;
    }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    guard.env()->CallStaticVoidMethod(cls, mid, jlong(id));
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
}

const char *browser_get_name(void *)
{
    return "Navegador";
}

void browser_get_defaults(obs_data_t *settings)
{
    obs_data_set_default_bool(settings, "is_local_file", false);
    obs_data_set_default_string(settings, "local_file", "");
    obs_data_set_default_string(settings, "url", "https://obsproject.com/browser-source");
    obs_data_set_default_int(settings, "width", 1280);
    obs_data_set_default_int(settings, "height", 720);
    obs_data_set_default_int(settings, "fps", 30);
    obs_data_set_default_bool(settings, "transparent", true);
    obs_data_set_default_bool(settings, "capture_audio", false);
    obs_data_set_default_string(
        settings, "css",
        "body { background-color: rgba(0, 0, 0, 0); margin: 0px auto; overflow: hidden; }");
    obs_data_set_default_bool(settings, "shutdown", false);
}

bool on_is_local_file_modified(obs_properties_t *props, obs_property_t *, obs_data_t *settings)
{
    bool is_local = obs_data_get_bool(settings, "is_local_file");
    obs_property_t *local_prop = obs_properties_get(props, "local_file");
    obs_property_t *url_prop = obs_properties_get(props, "url");
    if (local_prop) obs_property_set_visible(local_prop, is_local);
    if (url_prop) obs_property_set_visible(url_prop, !is_local);
    return true;
}

bool on_interact_clicked(obs_properties_t *, obs_property_t *, void *data)
{
    auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
    if (!holder || !*holder) return false;
    call_java_id_only(g_mid_interact, (*holder)->id);
    return false;
}

bool on_refresh_clicked(obs_properties_t *, obs_property_t *, void *data)
{
    auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
    if (!holder || !*holder) return false;
    call_java_id_bool(g_mid_reload, (*holder)->id, true);
    return false;
}

obs_properties_t *browser_get_properties(void *data)
{
    obs_properties_t *props = obs_properties_create();
    obs_properties_add_text(props, "browser_help",
        "Video HTML5/WebRTC y WebGL se capturan por GPU. Para VDO.Ninja usa el enlace de visualización (?view=...). "
        "El emisor debe mantener el envío activo.", OBS_TEXT_INFO);
    obs_property_t *local_chk = obs_properties_add_bool(props, "is_local_file", "Archivo local");
    obs_property_set_modified_callback(local_chk, on_is_local_file_modified);

    obs_properties_add_path(
        props, "local_file", "Archivo local", OBS_PATH_FILE,
        "Archivos HTML (*.html *.htm);;Todos los archivos (*.*)", nullptr);
    obs_properties_add_text(props, "url", "URL", OBS_TEXT_DEFAULT);
    obs_properties_add_int(props, "width", "Ancho", 64, 3840, 1);
    obs_properties_add_int(props, "height", "Alto", 64, 2160, 1);
    obs_properties_add_int(props, "fps", "FPS", 1, 60, 1);
    obs_properties_add_bool(props, "transparent", "Fondo transparente (RGBA)");
    obs_properties_add_bool(props, "capture_audio", "Capturar audio de esta página (Web Audio)");
    obs_properties_add_text(props, "audio_help", "Audio HTML5 y WebRTC accesible a la página. Los medios de otro origen necesitan permiso CORS. Evita duplicarlo con Audio interno.", OBS_TEXT_INFO);
    obs_properties_add_text(props, "css", "CSS personalizado", OBS_TEXT_MULTILINE);
    obs_properties_add_bool(props, "shutdown", "Pausar también la página cuando no esté visible");
    obs_properties_add_text(props, "capture_savings",
        "Las capturas se pausan automáticamente al ocultar la fuente. Si no pausas también la página, "
        "se conserva la sesión para volver más rápido. El límite térmico puede reducir los FPS de esta fuente.", OBS_TEXT_INFO);
    obs_properties_add_button(props, "interact", "Interactuar con la página", on_interact_clicked);
    obs_properties_add_button(
        props, "refreshnocache", "Actualizar caché de la página actual", on_refresh_clicked);

    auto *inst = static_cast<BrowserSourceInstance *>(data);
    if (inst) {
        obs_property_set_visible(obs_properties_get(props, "local_file"), inst->is_local_file);
        obs_property_set_visible(obs_properties_get(props, "url"), !inst->is_local_file);
    }
    return props;
}

void apply_settings(BrowserSourceInstance *inst, obs_data_t *settings)
{
    inst->is_local_file = obs_data_get_bool(settings, "is_local_file");
    const char *lf = obs_data_get_string(settings, "local_file");
    const char *u = obs_data_get_string(settings, "url");
    const char *c = obs_data_get_string(settings, "css");
    inst->local_file = lf ? lf : "";
    inst->url = u ? u : "";
    inst->css = c ? c : "";
    inst->width = static_cast<int>(obs_data_get_int(settings, "width"));
    inst->height = static_cast<int>(obs_data_get_int(settings, "height"));
    inst->fps = static_cast<int>(obs_data_get_int(settings, "fps"));
    if (inst->width < 64) inst->width = 1280;
    if (inst->height < 64) inst->height = 720;
    if (inst->fps < 1) inst->fps = 30;
    inst->transparent = obs_data_get_bool(settings, "transparent");
    inst->capture_audio = obs_data_get_bool(settings, "capture_audio");
    inst->shutdown_when_hidden = obs_data_get_bool(settings, "shutdown");
}

void browser_update(void *data, obs_data_t *settings)
{
    auto *inst = static_cast<BrowserSourceInstance *>(data);
    if (!inst) return;
    apply_settings(inst, settings);
    push_config_to_java(inst);
}

void *browser_create(obs_data_t *settings, obs_source_t *source)
{
    auto inst = std::make_shared<BrowserSourceInstance>();
    inst->id = ++g_browser_id_seq;
    inst->source = source;
    inst->showing = obs_source_showing(source);
    apply_settings(inst.get(), settings);
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        g_instances[inst->id] = inst;
    }
    push_config_to_java(inst.get());
    return new std::shared_ptr<BrowserSourceInstance>(std::move(inst));
}

void browser_destroy(void *data)
{
    auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
    if (!holder || !*holder) {
        delete holder;
        return;
    }
    int64_t id = (*holder)->id;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        g_instances.erase(id);
    }
    call_java_id_only(g_mid_destroy, id);
    (*holder)->hw.clear_pending();
    if (obs_initialized()) {
        obs_enter_graphics();
        (*holder)->hw.destroy_gl_resources();
        obs_leave_graphics();
    }
    delete holder;
}

void browser_show(void *data)
{
    auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
    if (!holder || !*holder) return;
    (*holder)->showing = true;
    call_java_id_bool(g_mid_set_visible, (*holder)->id, true);
}

void browser_hide(void *data)
{
    auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
    if (!holder || !*holder) return;
    (*holder)->showing = false;
    call_java_id_bool(g_mid_set_visible, (*holder)->id, false);
}
} // namespace

void android_browser_register()
{
    std::lock_guard<std::mutex> lock(g_browser_mutex);
    if (g_browser_registered) return;

    obs_source_info info{};
    info.id = "browser_source";
    info.type = OBS_SOURCE_TYPE_INPUT;
    info.output_flags = OBS_SOURCE_AUDIO | OBS_SOURCE_VIDEO | OBS_SOURCE_CUSTOM_DRAW | OBS_SOURCE_SRGB | OBS_SOURCE_DO_NOT_DUPLICATE;
    info.get_name = browser_get_name;
    info.create = browser_create;
    info.destroy = browser_destroy;
    info.update = [](void *data, obs_data_t *settings) {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        if (holder && *holder) browser_update(holder->get(), settings);
    };
    info.get_defaults = browser_get_defaults;
    info.get_properties = [](void *data) {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        return browser_get_properties((holder && *holder) ? holder->get() : nullptr);
    };
    info.show = browser_show;
    info.hide = browser_hide;
    info.get_width = [](void *data) -> uint32_t {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        if (!holder || !*holder) return 1280;
        auto *inst = holder->get();
        if (inst->hw.active.load(std::memory_order_relaxed)) {
            uint32_t hwW = inst->hw.reported_w.load(std::memory_order_relaxed);
            if (hwW > 0) return hwW;
        }
        return inst->frame.width() ? inst->frame.width() : uint32_t(inst->width);
    };
    info.get_height = [](void *data) -> uint32_t {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        if (!holder || !*holder) return 720;
        auto *inst = holder->get();
        if (inst->hw.active.load(std::memory_order_relaxed)) {
            uint32_t hwH = inst->hw.reported_h.load(std::memory_order_relaxed);
            if (hwH > 0) return hwH;
        }
        return inst->frame.height() ? inst->frame.height() : uint32_t(inst->height);
    };
    info.video_render = [](void *data, gs_effect_t *effect) {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        if (!holder || !*holder) return;
        auto *inst = holder->get();
        if (inst->hw.active.load(std::memory_order_acquire)) {
            AHardwareBuffer *ahb = nullptr;
            int w = 0, h = 0;
            {
                std::lock_guard<std::mutex> lock(inst->hw.mutex);
                if (inst->hw.pending_ahb) {
                    ahb = inst->hw.pending_ahb;
                    w = inst->hw.pending_w;
                    h = inst->hw.pending_h;
                    inst->hw.pending_ahb = nullptr;
                }
            }
            if (ahb) {
                blit_browser_ahb(inst->hw, ahb, w, h, inst->id);
                AHardwareBuffer_release(ahb);
            }
            if (inst->hw.obs_tex && inst->hw.tex_w > 0 && inst->hw.tex_h > 0) {
                gs_effect_t *eff = effect ? effect : obs_get_base_effect(OBS_EFFECT_DEFAULT);
                const bool linear_srgb = gs_get_linear_srgb();
                const bool previous_srgb = gs_framebuffer_srgb_enabled();
                gs_enable_framebuffer_srgb(linear_srgb);
                gs_eparam_t *param = gs_effect_get_param_by_name(eff, "image");
                if (linear_srgb)
                    gs_effect_set_texture_srgb(param, inst->hw.obs_tex);
                else
                    gs_effect_set_texture(param, inst->hw.obs_tex);
                while (gs_effect_loop(eff, "Draw")) {
                    gs_draw_sprite(inst->hw.obs_tex, 0, inst->hw.tex_w, inst->hw.tex_h);
                }
                gs_enable_framebuffer_srgb(previous_srgb);
                return;
            }
        }
        inst->frame.render();
    };
    info.icon_type = OBS_ICON_TYPE_BROWSER;
    obs_register_source(&info);
    g_browser_registered = true;
}

void android_browser_shutdown()
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    std::vector<std::shared_ptr<BrowserSourceInstance>> remaining;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_browser_host_class;
        mid = g_mid_destroy_all;
        remaining.reserve(g_instances.size());
        for (auto &kv : g_instances) {
            if (kv.second) remaining.push_back(kv.second);
        }
        g_instances.clear();
    }
    for (auto &inst : remaining) {
        inst->hw.clear_pending();
    }
    if (obs_initialized()) {
        obs_enter_graphics();
        for (auto &inst : remaining) {
            inst->hw.destroy_gl_resources();
        }
        android_oes_shutdown();
        obs_leave_graphics();
    }
    remaining.clear();
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    guard.env()->CallStaticVoidMethod(cls, mid);
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_registerBrowserHost(JNIEnv *env, jclass, jclass hostClass)
{
    std::lock_guard<std::mutex> lock(g_browser_mutex);
    if (g_browser_host_class) return;
    env->GetJavaVM(&g_browser_jvm);
    g_browser_host_class = static_cast<jclass>(env->NewGlobalRef(hostClass));
    if (!g_browser_host_class) return;
    auto get_mid = [&](const char *name, const char *sig) -> jmethodID {
        jmethodID m = env->GetStaticMethodID(g_browser_host_class, name, sig);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "ObsBrowserSource", "Missing JNI method %s%s", name, sig);
            return nullptr;
        }
        return m;
    };
    g_mid_create_update = get_mid("createOrUpdate", "(JLjava/lang/String;IIIZLjava/lang/String;ZZZ)V");
    g_mid_set_visible = get_mid("setVisible", "(JZ)V");
    g_mid_reload = get_mid("reload", "(JZ)V");
    g_mid_interact = get_mid("interact", "(J)V");
    g_mid_destroy = get_mid("destroy", "(J)V");
    g_mid_destroy_all = get_mid("destroyAll", "()V");
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_pushBrowserFrame(
    JNIEnv *env, jclass, jlong instanceId, jobject rgbaBuf, jint width, jint height, jlong timestampNs)
{
    AndroidCallbackScope callback;
    if (!callback) return ;
    if (!rgbaBuf || width <= 0 || height <= 0) return;
    auto *ptr = static_cast<uint8_t *>(env->GetDirectBufferAddress(rgbaBuf));
    jlong cap = env->GetDirectBufferCapacity(rgbaBuf);
    if (!ptr || cap < jlong(width) * jlong(height) * 4) return;

    std::shared_ptr<BrowserSourceInstance> inst;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        auto it = g_instances.find(int64_t(instanceId));
        if (it != g_instances.end()) inst = it->second;
    }
    if (inst) {
        inst->hw.active.store(false, std::memory_order_release);
        inst->frame.submit(ptr, uint32_t(width), uint32_t(height), uint32_t(width) * 4, true);
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_pushBrowserBitmap(JNIEnv *env, jclass, jlong id, jobject bitmap)
{
    AndroidCallbackScope callback;
    if (!callback) return false;
    std::shared_ptr<BrowserSourceInstance> inst;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        auto it = g_instances.find(int64_t(id));
        if (it != g_instances.end()) inst = it->second;
    }
    if (!inst) return false;
    inst->hw.active.store(false, std::memory_order_release);
    return inst->frame.submitBitmap(env, bitmap);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_pushBrowserHardwareBuffer(
    JNIEnv *env, jclass, jlong id, jobject hwBuf, jint width, jint height, jboolean allowAsync)
{
    AndroidCallbackScope callback;
    if (!callback || !hwBuf || width <= 0 || height <= 0 || width > 4096 || height > 4096) return -2;
    std::shared_ptr<BrowserSourceInstance> inst;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        auto it = g_instances.find(int64_t(id));
        if (it != g_instances.end()) inst = it->second;
    }
    if (!inst) return -2;
    AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, hwBuf);
    if (!ahb) return -2;
    obs_enter_graphics();
    blit_browser_ahb(inst->hw, ahb, int(width), int(height), inst->id);
    int release_fd = android_gpu_release_fence(allowAsync == JNI_TRUE);
    obs_leave_graphics();
    inst->hw.reported_w.store(uint32_t(width), std::memory_order_relaxed);
    inst->hw.reported_h.store(uint32_t(height), std::memory_order_relaxed);
    inst->hw.active.store(true, std::memory_order_release);
    return release_fd;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_pushBrowserAudio(JNIEnv *env, jclass, jlong id, jbyteArray pcm,
    jint channels, jint rate, jlong timestamp)
{
    AndroidCallbackScope callback;
    if (!callback || !pcm || channels < 1 || channels > 2 || rate < 8000 || rate > 96000) return;
    jsize bytes = env->GetArrayLength(pcm);
    if (bytes <= 0 || bytes > 8192 || bytes % (channels * 2)) return;
    obs_source_t *source = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        auto it = g_instances.find(int64_t(id));
        if (it != g_instances.end() && it->second->capture_audio && it->second->showing)
            source = obs_source_get_ref(it->second->source);
    }
    if (!source) return;
    jbyte *data = env->GetByteArrayElements(pcm, nullptr);
    if (data) {
        obs_source_audio audio{};
        audio.data[0] = reinterpret_cast<const uint8_t *>(data);
        audio.frames = uint32_t(bytes / (channels * 2));
        audio.samples_per_sec = uint32_t(rate);
        audio.format = AUDIO_FORMAT_16BIT;
        audio.speakers = channels == 1 ? SPEAKERS_MONO : SPEAKERS_STEREO;
        audio.timestamp = uint64_t(timestamp);
        obs_source_output_audio(source, &audio);
        env->ReleaseByteArrayElements(pcm, data, JNI_ABORT);
    }
    obs_source_release(source);
}
