#include "android-ahb-sink.h"
#include "android-native-i18n.h"
#include "android-gpu-sync.h"
#include "android-jni-guard.h"
#include "android-session-gate.h"
#include "android-rgba-frame.h"
// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-browser.h"
#include <obs-module.h>
#include <graphics/graphics.h>
#include <graphics/matrix4.h>
#include <util/platform.h>
#include <jni.h>
#include <android/log.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <atomic>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
struct BrowserHwState : AndroidAhbSink {
    std::atomic<bool> active{false};
    std::atomic<uint32_t> reported_w{0};
    std::atomic<uint32_t> reported_h{0};

};

bool blit_browser_ahb(BrowserHwState &hw, AHardwareBuffer *ahb, int w, int h, int64_t inst_id, AndroidOesBlitMode mode)
{
    if (!ahb || w <= 0 || h <= 0) return false;
    const bool copied = hw.blit(ahb, uint32_t(w), uint32_t(h), mode);
    if (copied && !hw.logged_active) {
        hw.logged_active = true;
        blog(LOG_INFO, "[android-browser] Zero-copy HardwareBuffer frame active id=%lld (%dx%d mode=%d)",
             static_cast<long long>(inst_id), w, h, int(mode));
    }
    return copied;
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
jmethodID g_mid_capture_refresh = nullptr;

jclass g_chat_host_class = nullptr;
jmethodID g_mid_chat_create_update = nullptr;
jmethodID g_mid_chat_set_visible = nullptr;
jmethodID g_mid_chat_reload = nullptr;
jmethodID g_mid_chat_interact = nullptr;
jmethodID g_mid_chat_destroy = nullptr;
jmethodID g_mid_chat_destroy_all = nullptr;

std::atomic<int64_t> g_browser_id_seq{0};
bool g_browser_registered = false;

struct BrowserSourceInstance {
    AndroidRgbaFrame frame;
    BrowserHwState hw;
    int64_t id{};
    obs_source_t *source{};
    bool is_local_file{false};
    bool is_native_chat{false};
    std::atomic<bool> is_inline_html{false};
    int chat_style{0};
    int chat_font_px{18};
    int chat_render_scale{2};
    int chat_bg_opacity{70};
    std::string chat_accent{"38BDF8"};
    std::string raw_chat_url;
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
    std::atomic<bool> destroyed{false};
    std::atomic<bool> adaptive_capture{true};
    std::atomic<float> capture_scale{1.0f};
    // Graphics-thread-only accumulation: preserve the largest use of a shared
    // source (Program, Preview, nested scenes, vertical output and filters).
    float scale_peak{};
    uint64_t scale_window_ns{};
};

void call_java_id_only(jmethodID mid, int64_t id);
void call_java_capture_refresh(int64_t id);

void update_capture_scale(BrowserSourceInstance &inst)
{
    if (!inst.adaptive_capture.load() || inst.is_native_chat) return;
    matrix4 m;
    gs_matrix_get(&m);
    // Upper bound of the 2D transform's largest singular value, including shear
    // and rotation. An offscreen filter rendering at identity stays full size.
    const float norm1 = std::max(std::abs(m.x.x) + std::abs(m.x.y), std::abs(m.y.x) + std::abs(m.y.y));
    const float normInf = std::max(std::abs(m.x.x) + std::abs(m.y.x), std::abs(m.x.y) + std::abs(m.y.y));
    float scale = std::sqrt(norm1 * normInf);
    obs_video_info video{};
    if (obs_get_video_info(&video) && video.base_width && video.base_height) {
        scale *= std::max({1.0f, float(video.output_width) / video.base_width,
                          float(video.output_height) / video.base_height});
    }
    if (!std::isfinite(scale)) scale = 1.0f;
    scale = std::max(0.25f, std::min(1.0f, std::ceil(scale * 4.0f) / 4.0f));
    inst.scale_peak = std::max(inst.scale_peak, scale);
    if (scale > inst.capture_scale.load()) {
        inst.capture_scale.store(scale);
        // A static page may never produce another frame after being enlarged.
        call_java_capture_refresh(inst.id);
    }
    const uint64_t now = os_gettime_ns();
    if (!inst.scale_window_ns) inst.scale_window_ns = now;
    if (now - inst.scale_window_ns >= 2000000000ULL) {
        inst.capture_scale.store(inst.scale_peak);
        inst.scale_peak = 0;
        inst.scale_window_ns = now;
    }
}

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
    if (inst->url.rfind("obs-html:", 0) == 0) return inst->url;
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

void call_java_capture_refresh(int64_t id)
{
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        mid = g_mid_capture_refresh;
    }
    call_java_id_only(mid, id);
}

void call_chat_id_bool(jmethodID mid, int64_t id, bool flag)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_chat_host_class;
    }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    guard.env()->CallStaticVoidMethod(cls, mid, jlong(id), jboolean(flag));
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
}

void call_chat_id_only(jmethodID mid, int64_t id)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_chat_host_class;
    }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    guard.env()->CallStaticVoidMethod(cls, mid, jlong(id));
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
}

void push_native_chat_to_java(const BrowserSourceInstance *inst)
{
    if (!inst) return;
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_chat_host_class;
        mid = g_mid_chat_create_update;
    }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    JNIEnv *env = guard.env();
    if (!env) return;

    jstring jUrl = env->NewStringUTF(inst->raw_chat_url.c_str());
    jstring jAcc = env->NewStringUTF(inst->chat_accent.c_str());
    env->CallStaticVoidMethod(
        cls, mid, jlong(inst->id), jUrl,
        jint(inst->chat_style), jint(inst->chat_font_px), jint(inst->chat_bg_opacity),
        jAcc, jint(inst->width.load()), jint(inst->height.load()), jint(inst->chat_render_scale), jboolean(inst->showing.load()));
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (jUrl) env->DeleteLocalRef(jUrl);
    if (jAcc) env->DeleteLocalRef(jAcc);
}

const char *browser_get_name(void *)
{
    return NTR("Navegador", "Navegador", "Browser");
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
    obs_data_set_default_bool(settings, "adaptive_capture", true);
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
    if ((*holder)->is_native_chat)
        call_chat_id_only(g_mid_chat_interact, (*holder)->id);
    else
        call_java_id_only(g_mid_interact, (*holder)->id);
    return false;
}

bool on_refresh_clicked(obs_properties_t *, obs_property_t *, void *data)
{
    auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
    if (!holder || !*holder) return false;
    if ((*holder)->is_native_chat)
        call_chat_id_only(g_mid_chat_reload, (*holder)->id);
    else
        call_java_id_bool(g_mid_reload, (*holder)->id, true);
    return false;
}

obs_properties_t *browser_get_properties(void *data)
{
    obs_properties_t *props = obs_properties_create();
    obs_properties_add_text(props, "browser_help",
        NTR("Video HTML5/WebRTC y WebGL se capturan por GPU. Para VDO.Ninja usa el enlace de visualización (?view=...). "
            "El emisor debe mantener el envío activo.",
            "Vídeo HTML5/WebRTC e WebGL são capturados via GPU. Para VDO.Ninja use o link de visualização (?view=...). "
            "O transmissor deve manter o envio ativo.",
            "HTML5/WebRTC video and WebGL are GPU-captured. For VDO.Ninja use the view link (?view=...). "
            "The sender must keep transmitting."),
        OBS_TEXT_INFO);
    obs_property_t *local_chk = obs_properties_add_bool(props, "is_local_file",
        NTR("Archivo local", "Arquivo local", "Local file"));
    obs_property_set_modified_callback(local_chk, on_is_local_file_modified);

    obs_properties_add_path(
        props, "local_file", NTR("Archivo local", "Arquivo local", "Local file"), OBS_PATH_FILE,
        NTR("Archivos HTML (*.html *.htm);;Todos los archivos (*.*)",
            "Arquivos HTML (*.html *.htm);;Todos os arquivos (*.*)",
            "HTML Files (*.html *.htm);;All Files (*.*)"),
        nullptr);
    obs_properties_add_text(props, "url", "URL", OBS_TEXT_DEFAULT);
    obs_properties_add_int(props, "width", NTR("Ancho", "Largura", "Width"), 64, 3840, 1);
    obs_properties_add_int(props, "height", NTR("Alto", "Altura", "Height"), 64, 2160, 1);
    obs_properties_add_int(props, "fps", "FPS", 1, 60, 1);
    obs_properties_add_bool(props, "transparent",
        NTR("Fondo transparente (RGBA)", "Fundo transparente (RGBA)", "Transparent background (RGBA)"));
    obs_properties_add_bool(props, "adaptive_capture",
        NTR("Optimizar captura según tamaño y carga",
            "Otimizar captura conforme tamanho e carga",
            "Optimize capture by size and load"));
    obs_properties_add_bool(props, "capture_audio",
        NTR("Capturar audio de esta página (Web Audio)",
            "Capturar áudio desta página (Web Audio)",
            "Capture audio from this page (Web Audio)"));
    obs_properties_add_text(props, "audio_help",
        NTR("Audio HTML5 y WebRTC accesible a la página. Los medios de otro origen necesitan permiso CORS. Evita duplicarlo con Audio interno.",
            "Áudio HTML5 e WebRTC acessível à página. Mídias de outra origem exigem CORS. Evite duplicar com Áudio interno.",
            "HTML5 and WebRTC audio accessible to the page. Cross-origin media requires CORS. Avoid duplicating with Internal Audio."),
        OBS_TEXT_INFO);
    obs_properties_add_text(props, "css",
        NTR("CSS personalizado", "CSS personalizado", "Custom CSS"), OBS_TEXT_MULTILINE);
    obs_properties_add_bool(props, "shutdown",
        NTR("Pausar también la página cuando no esté visible",
            "Pausar também a página quando não estiver visível",
            "Also pause page when not visible"));
    obs_properties_add_text(props, "capture_savings",
        NTR("Las capturas se pausan automáticamente al ocultar la fuente. Si no pausas también la página, "
            "se conserva la sesión para volver más rápido. El límite térmico puede reducir los FPS de esta fuente.",
            "As capturas são pausadas automaticamente ao ocultar a fonte. Se não pausar a página, "
            "a sessão é mantida para retornar mais rápido. O limite térmico pode reduzir os FPS desta fonte.",
            "Capture pauses automatically when hidden. Leaving the page running preserves its session for faster resume. "
            "Thermal limits may reduce this source's FPS."),
        OBS_TEXT_INFO);
    obs_properties_add_button(props, "interact",
        NTR("Interactuar con la página", "Interagir com a página", "Interact with page"),
        on_interact_clicked);
    obs_properties_add_button(
        props, "refreshnocache",
        NTR("Actualizar caché de la página actual",
            "Atualizar cache da página atual",
            "Refresh cache of current page"),
        on_refresh_clicked);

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
    inst->is_inline_html.store(inst->url.rfind("obs-html:", 0) == 0);
    inst->css = c ? c : "";
    inst->width = static_cast<int>(obs_data_get_int(settings, "width"));
    inst->height = static_cast<int>(obs_data_get_int(settings, "height"));
    inst->fps = static_cast<int>(obs_data_get_int(settings, "fps"));
    if (inst->width < 64) inst->width = 1280;
    if (inst->height < 64) inst->height = 720;
    if (inst->width > 3840) inst->width = 3840;
    if (inst->height > 2160) inst->height = 2160;
    if (inst->fps < 1) inst->fps = 30;
    inst->transparent = obs_data_get_bool(settings, "transparent");
    inst->adaptive_capture = obs_data_get_bool(settings, "adaptive_capture");
    inst->capture_scale.store(1.0f);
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
    (*holder)->destroyed.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        g_instances.erase(id);
    }
    if ((*holder)->is_native_chat)
        call_chat_id_only(g_mid_chat_destroy, id);
    else
        call_java_id_only(g_mid_destroy, id);
    (*holder)->hw.active.store(false, std::memory_order_release);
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
    (*holder)->capture_scale.store(1.0f);
    if ((*holder)->is_native_chat)
        call_chat_id_bool(g_mid_chat_set_visible, (*holder)->id, true);
    else
        call_java_id_bool(g_mid_set_visible, (*holder)->id, true);
}

void browser_hide(void *data)
{
    auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
    if (!holder || !*holder) return;
    (*holder)->showing = false;
    if ((*holder)->is_native_chat)
        call_chat_id_bool(g_mid_chat_set_visible, (*holder)->id, false);
    else
        call_java_id_bool(g_mid_set_visible, (*holder)->id, false);
}

// ---------- Chat en Vivo (Diseños) OBS Source ----------
std::string build_chat_theme_css(int style, int font_px, int opacity_pct, const std::string &accent_hex, bool hide_chrome)
{
    const double op = std::max(0, std::min(100, opacity_pct)) / 100.0;
    const std::string hex = (accent_hex.size() == 6) ? accent_hex : "38BDF8";
    const std::string ac = std::string("#") + hex;
    unsigned int ar = 56, ag = 189, ab = 248;
    std::sscanf(hex.c_str(), "%02x%02x%02x", &ar, &ag, &ab);
    auto acRgba = [&](double a) {
        char buf[48];
        std::snprintf(buf, sizeof(buf), "rgba(%u,%u,%u,%.2f)", ar, ag, ab, a);
        return std::string(buf);
    };
    char opBuf[16], opGlass1[16], opGlass2[16], opHi[16];
    const double opHiVal = (op <= 0.001) ? 0.0 : std::min(0.95, op + 0.14);
    std::snprintf(opBuf, sizeof(opBuf), "%.2f", op);
    std::snprintf(opGlass1, sizeof(opGlass1), "%.2f", op * 0.22);
    std::snprintf(opGlass2, sizeof(opGlass2), "%.2f", op * 0.10);
    std::snprintf(opHi, sizeof(opHi), "%.2f", opHiVal);
    const int clampedFont = std::max(12, std::min(72, font_px));
    const std::string fpx = std::to_string(clampedFont);
    const std::string avPx = std::to_string(std::max(20, static_cast<int>(clampedFont * 1.45)));
    const std::string emPx = std::to_string(std::max(18, static_cast<int>(clampedFont * 1.35)));
    const std::string bdPx = std::to_string(std::max(14, static_cast<int>(clampedFont * 0.95)));

    std::string css =
        ":root,html,body,yt-live-chat-app,yt-live-chat-renderer{"
        "--yt-live-chat-background-color:transparent!important;"
        "--yt-live-chat-action-panel-background-color:transparent!important;"
        "--yt-live-chat-header-background-color:transparent!important;"
        "--yt-live-chat-primary-text-color:#f8fafc!important;"
        "--yt-live-chat-secondary-text-color:#cbd5e1!important;"
        "--yt-live-chat-tertiary-text-color:#94a3b8!important;}"
        "html,body,yt-live-chat-app,yt-live-chat-renderer,yt-live-chat-item-list-renderer,#chat,#items,#item-scroller,#contents,"
        ".chat-room,.chat-list--default,.chat-scrollable-area__message-container,#chatroom,.chatroom-container,"
        "[class*='chat-scrollable'],[class*='chatroom']"
        "{background:transparent!important;background-color:transparent!important;"
        "max-width:100%!important;overflow-x:hidden!important;box-sizing:border-box!important;}"
        "yt-live-chat-item-list-renderer #items{padding:8px!important;}"
        "yt-live-chat-text-message-renderer{display:flex!important;align-items:flex-start!important;gap:0.45em!important;}"
        "yt-live-chat-text-message-renderer #author-photo,yt-live-chat-text-message-renderer #author-photo img,"
        "yt-img-shadow#author-photo,yt-img-shadow#author-photo img,.chat-entry-avatar,.avatar"
        "{width:" + avPx + "px!important;height:" + avPx + "px!important;min-width:" + avPx + "px!important;"
        "border-radius:50%!important;margin:0.1em 0.35em 0 0!important;flex:0 0 auto!important;object-fit:cover!important;}"
        "#message img.emoji,img.emoji,.chat-line__message--emote,.chat-image,img[class*='emote'],img[class*='emoji'],.emote"
        "{width:auto!important;height:" + emPx + "px!important;max-height:" + emPx + "px!important;vertical-align:middle!important;}"
        "yt-live-chat-author-badge-renderer,yt-live-chat-author-badge-renderer img,yt-live-chat-author-badge-renderer yt-icon,"
        ".chat-badge,img.chat-badge"
        "{width:" + bdPx + "px!important;height:" + bdPx + "px!important;vertical-align:middle!important;}"
        "yt-live-chat-text-message-renderer #content{flex:1 1 auto!important;min-width:0!important;}"
        "yt-live-chat-author-chip{margin-right:6px!important;}"
        "yt-live-chat-text-message-renderer,yt-live-chat-text-message-renderer #content,"
        "#message,#author-name,yt-formatted-string,.chat-line__message,.text-fragment,.chat-entry,.message-row,.chat-message"
        "{font-family:'Inter',-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif!important;"
        "font-size:" + fpx + "px!important;line-height:1.38!important;"
        "max-width:100%!important;box-sizing:border-box!important;white-space:normal!important;"
        "word-break:break-word!important;overflow-wrap:anywhere!important;}";

    if (hide_chrome) {
        css += "yt-live-chat-header-renderer,yt-live-chat-message-input-renderer,yt-live-chat-ticker-renderer,"
               "yt-live-chat-banner-manager,yt-live-chat-viewer-engagement-message-renderer,"
               "#timestamp,#menu,#ticker,#action-panel,#input-panel,#show-more,"
               ".stream-chat-header,.chat-input,.channel-leaderboard,.community-highlight-header,"
               ".chat-line__timestamp,[data-a-target='chat-welcome-message'],"
               "#chatroom-header,#chatroom-footer,.chatroom-banner,[data-testid='chat-input']"
               "{display:none!important;}";
    }

    const std::string msgSel = "yt-live-chat-text-message-renderer,.chat-line__message,.chat-entry,.message-row,.chat-message";
    const std::string authSel = "#author-name,.chat-author__display-name,.chat-entry-username,.username,.author";
    const std::string txtSel = "#message,.text-fragment,.chat-entry-content,.message";

    if (style == 0) {
        // 0: Aurora Neon (Gaming Pro)
        css += msgSel + "{background:linear-gradient(135deg,rgba(12,17,32," + std::string(opHi) + "),rgba(18,24,44," + std::string(opBuf) + "))!important;"
               "border:1px solid " + acRgba(0.35) + "!important;border-left:4px solid " + ac + "!important;"
               "border-radius:12px!important;margin:7px 6px!important;padding:9px 13px!important;"
               "box-shadow:0 6px 18px rgba(0,0,0,.38),inset 0 1px 0 rgba(255,255,255,.10)!important;color:#f1f5f9!important;}"
               + authSel + "{color:" + ac + "!important;font-weight:800!important;text-shadow:0 0 10px " + acRgba(0.45) + "!important;}"
               + txtSel + "{color:#f1f5f9!important;}";
    } else if (style == 1) {
        // 1: Nombre Flotante (Streamer Top)
        css += msgSel + "{background:rgba(13,16,26," + std::string(opHi) + ")!important;"
               "border:1px solid rgba(255,255,255,.12)!important;border-radius:4px 16px 16px 16px!important;"
               "margin:10px 6px!important;padding:10px 14px!important;box-shadow:0 6px 16px rgba(0,0,0,.36)!important;color:#fff!important;}"
               + authSel + "{display:inline-block!important;background:linear-gradient(135deg," + ac + "," + acRgba(0.82) + ")!important;"
               "color:#090d16!important;padding:2px 10px!important;border-radius:999px!important;font-weight:900!important;"
               "margin-right:8px!important;box-shadow:0 3px 10px " + acRgba(0.45) + "!important;}"
               + txtSel + "{color:#fff!important;}";
    } else if (style == 2) {
        // 2: Cristal Frosted (Glassmorphism)
        css += msgSel + "{background:linear-gradient(135deg,rgba(255,255,255," + std::string(opGlass1) + "),rgba(255,255,255," + std::string(opGlass2) + "))!important;"
               "border:1px solid rgba(255,255,255,.35)!important;border-radius:16px!important;"
               "margin:7px 6px!important;padding:9px 14px!important;color:#fff!important;"
               "box-shadow:0 8px 22px rgba(0,0,0,.28),inset 0 1px 0 rgba(255,255,255,.32)!important;"
               "text-shadow:0 1px 3px rgba(0,0,0,.85)!important;}"
               + authSel + "{color:" + ac + "!important;font-weight:800!important;}"
               + txtSel + "{color:#fff!important;}";
    } else if (style == 3) {
        // 3: Minimal Flotante (Sin cajas)
        css += msgSel + "{background:transparent!important;margin:3px 4px!important;padding:2px 4px!important;"
               "color:#fff!important;text-shadow:0 2px 6px rgba(0,0,0,.95),0 1px 2px #000!important;}"
               + authSel + "{color:" + ac + "!important;font-weight:800!important;}"
               + txtSel + "{color:#fff!important;font-weight:600!important;}";
    } else if (style == 4) {
        // 4: Esports HUD (Cyber Clean)
        css += msgSel + "{background:linear-gradient(90deg,rgba(14,18,30," + std::string(opHi) + "),rgba(10,13,22," + std::string(opBuf) + "))!important;"
               "border:1px solid " + acRgba(0.45) + "!important;border-left:4px solid " + ac + "!important;"
               "clip-path:polygon(0 0,calc(100% - 14px) 0,100% 14px,100% 100%,0 100%)!important;"
               "margin:7px 6px!important;padding:8px 14px!important;box-shadow:0 6px 16px rgba(0,0,0,.42)!important;color:#f8fafc!important;}"
               + authSel + "{color:" + ac + "!important;text-transform:uppercase!important;letter-spacing:.05em!important;font-weight:800!important;}"
               + txtSel + "{color:#f8fafc!important;}";
    } else if (style == 5) {
        // 5: Kawaii / VTuber Soft
        css += msgSel + "{background:rgba(255,248,253," + std::string(opHi) + ")!important;"
               "color:#3b234a!important;border:2px solid " + acRgba(0.65) + "!important;border-radius:20px!important;"
               "margin:7px 6px!important;padding:9px 14px!important;"
               "box-shadow:0 6px 16px rgba(59,35,74,.20),inset 0 2px 0 rgba(255,255,255,.9)!important;}"
               + authSel + "{color:#be185d!important;font-weight:800!important;}"
               + txtSel + "{color:#3b234a!important;font-weight:600!important;}";
    } else if (style == 6) {
        // 6: YouTube / Twitch Limpio
        css += "body{background:rgba(15,17,24," + std::string(opBuf) + ")!important;border-radius:14px!important;}"
               + msgSel + "{background:rgba(255,255,255,.03)!important;border-radius:8px!important;"
               "margin:4px 8px!important;padding:6px 8px!important;color:#e2e8f0!important;}"
               + authSel + "{color:" + ac + "!important;font-weight:800!important;}"
               + txtSel + "{color:#e2e8f0!important;}";
    } else if (style == 7) {
        // 7: Degradado Neón (RGB Glow)
        css += msgSel + "{background:linear-gradient(rgba(13,14,26," + std::string(opHi) + "),rgba(13,14,26," + std::string(opHi) + ")) padding-box,"
               "linear-gradient(135deg," + ac + ",#A855F7,#EC4899) border-box!important;"
               "border:2px solid transparent!important;border-radius:14px!important;"
               "margin:7px 6px!important;padding:9px 13px!important;box-shadow:0 6px 20px " + acRgba(0.28) + "!important;color:#fff!important;}"
               + authSel + "{color:" + ac + "!important;font-weight:800!important;}"
               + txtSel + "{color:#fff!important;}";
    } else if (style == 8) {
        // 8: Podcast / Estudio Pro
        css += msgSel + "{background:rgba(15,23,42," + std::string(opHi) + ")!important;"
               "border-left:3px solid " + ac + "!important;border-radius:6px!important;"
               "margin:7px 6px!important;padding:9px 13px!important;box-shadow:0 6px 18px rgba(0,0,0,.35)!important;color:#f8fafc!important;}"
               + authSel + "{color:" + ac + "!important;text-transform:uppercase!important;letter-spacing:.05em!important;font-weight:800!important;}"
               + txtSel + "{color:#f8fafc!important;}";
    } else {
        // 9: Burbujas Chat (Estilo App)
        css += msgSel + "{background:linear-gradient(135deg,rgba(24,30,48," + std::string(opHi) + "),rgba(17,22,36," + std::string(opBuf) + "))!important;"
               "border:1px solid rgba(255,255,255,.12)!important;border-radius:18px 18px 18px 4px!important;"
               "margin:7px 6px!important;padding:8px 14px!important;box-shadow:0 5px 14px rgba(0,0,0,.30)!important;color:#f8fafc!important;}"
               + authSel + "{color:" + ac + "!important;font-weight:800!important;}"
               + txtSel + "{color:#f8fafc!important;}";
    }
    if (op <= 0.001) {
        // At 0% background opacity, strip every card box, border and shadow so only crisp text remains
        css += "body," + msgSel + "{background:transparent!important;background-color:transparent!important;"
               "border:none!important;box-shadow:none!important;"
               "text-shadow:0 2px 5px rgba(0,0,0,.95),0 1px 2px #000!important;}"
               + txtSel + "{color:#fff!important;}";
    }
    return css;
}

std::string trim_copy(const char *s)
{
    if (!s) return "";
    std::string out(s);
    const auto first = out.find_first_not_of(" \t\r\n");
    if (first == std::string::npos) return "";
    const auto last = out.find_last_not_of(" \t\r\n");
    return out.substr(first, last - first + 1);
}

std::string normalize_chat_url(std::string url)
{
    if (url.find("://") == std::string::npos) {
        url = std::string("https://") + url;
    }
    // Auto-convert standard YouTube watch/live/live_chat links to clean popout live chat
    if (url.find("youtube.com/watch") != std::string::npos || url.find("youtu.be/") != std::string::npos ||
        url.find("youtube.com/live/") != std::string::npos || url.find("youtube.com/live_chat") != std::string::npos) {
        std::string vid;
        auto pos = url.find("?v=");
        if (pos == std::string::npos) pos = url.find("&v=");
        if (pos != std::string::npos) {
            vid = url.substr(pos + 3);
        } else if ((pos = url.find("youtu.be/")) != std::string::npos) {
            vid = url.substr(pos + 9);
        } else if ((pos = url.find("youtube.com/live/")) != std::string::npos) {
            vid = url.substr(pos + 17);
        }
        auto amp = vid.find_first_of("&?#/");
        if (amp != std::string::npos) vid = vid.substr(0, amp);
        if (!vid.empty()) {
            return "https://www.youtube.com/live_chat?is_popout=1&v=" + vid;
        }
    }
    // Auto-convert standard Twitch channel link (https://www.twitch.tv/channel) to popout chat
    auto twPos = url.find("twitch.tv/");
    if (twPos != std::string::npos && url.find("/popout/") == std::string::npos && url.find("/embed/") == std::string::npos) {
        std::string rest = url.substr(twPos + 10);
        auto end = rest.find_first_of("/?#");
        std::string ch = (end == std::string::npos) ? rest : rest.substr(0, end);
        if (!ch.empty() && ch != "videos" && ch != "directory" && ch != "moderator") {
            return "https://www.twitch.tv/popout/" + ch + "/chat?popout=";
        }
    }
    // Auto-convert standard Kick channel link (https://kick.com/channel) to popout chat
    auto kkPos = url.find("kick.com/");
    if (kkPos != std::string::npos && url.find("/popout/") == std::string::npos) {
        std::string rest = url.substr(kkPos + 9);
        auto end = rest.find_first_of("/?#");
        std::string ch = (end == std::string::npos) ? rest : rest.substr(0, end);
        if (!ch.empty() && ch != "categories" && ch != "browse") {
            return "https://kick.com/popout/" + ch + "/chat";
        }
    }
    return url;
}

void apply_chat_settings(BrowserSourceInstance *inst, obs_data_t *settings)
{
    std::string rawUrl = trim_copy(obs_data_get_string(settings, "url"));
    if (!rawUrl.empty() && !obs_data_has_user_value(settings, "multichat_url_1"))
        obs_data_set_string(settings, "multichat_url_1", rawUrl.c_str());
    const bool multichat = obs_data_get_bool(settings, "multichat_enabled");
    if (multichat) {
        obs_data_t *config = obs_data_create();
        obs_data_set_bool(config, "show_platform", obs_data_get_bool(settings, "multichat_show_platform"));
        obs_data_set_bool(config, "show_channel", obs_data_get_bool(settings, "multichat_show_channel"));
        obs_data_array_t *channels = obs_data_array_create();
        const int count = std::clamp(int(obs_data_get_int(settings, "multichat_count")), 1, 6);
        for (int index = 1; index <= count; ++index) {
            const std::string suffix = std::to_string(index);
            obs_data_t *channel = obs_data_create();
            obs_data_set_string(channel, "key", suffix.c_str());
            obs_data_set_string(channel, "url", obs_data_get_string(settings, ("multichat_url_" + suffix).c_str()));
            obs_data_set_bool(channel, "enabled", obs_data_get_bool(settings, ("multichat_channel_" + suffix).c_str()));
            obs_data_array_push_back(channels, channel);
            obs_data_release(channel);
        }
        obs_data_set_array(config, "channels", channels);
        obs_data_array_release(channels);
        const char *cfgJson = obs_data_get_json(config);
        rawUrl = std::string("obs-multichat:") + (cfgJson ? cfgJson : "{}");
        obs_data_release(config);
    }
    int style = static_cast<int>(obs_data_get_int(settings, "chat_style"));
    int fontPx = static_cast<int>(obs_data_get_int(settings, "font_size"));
    int bgOp = static_cast<int>(obs_data_get_int(settings, "bg_opacity"));
    bool useNative = obs_data_get_bool(settings, "use_native_engine");
    bool applyCss = obs_data_get_bool(settings, "apply_css");
    bool hideChrome = obs_data_get_bool(settings, "hide_chrome");
    const char *ac = obs_data_get_string(settings, "accent_color");
    std::string accent = (ac && *ac) ? ac : "38BDF8";
    if (fontPx < 12) fontPx = 18;
    if (fontPx > 72) fontPx = 72;
    if (bgOp < 0) bgOp = 0;
    if (bgOp > 100) bgOp = 100;

    inst->width = static_cast<int>(obs_data_get_int(settings, "width"));
    inst->height = static_cast<int>(obs_data_get_int(settings, "height"));
    if (inst->width < 120) inst->width = 460;
    if (inst->height < 120) inst->height = 720;
    inst->fps = 20;
    inst->transparent = true;
    inst->capture_audio = false;
    inst->shutdown_when_hidden = false;

    inst->chat_style = style;
    inst->chat_font_px = fontPx;
    inst->chat_render_scale = std::clamp(int(obs_data_get_int(settings, "chat_render_scale")), 1, 3);
    inst->chat_bg_opacity = bgOp;
    inst->chat_accent = accent;
    inst->raw_chat_url = rawUrl;

    bool hasNativeHost = false;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        hasNativeHost = (g_chat_host_class != nullptr && g_mid_chat_create_update != nullptr);
    }
    const bool wantNative = (multichat || useNative) && hasNativeHost;
    inst->is_native_chat = wantNative;

    if (!wantNative) {
        if (rawUrl.empty()) {
            inst->is_local_file = false;
            inst->url = "file:///android_asset/chat/preview.html?style=" + std::to_string(style)
                + "&font=" + std::to_string(fontPx)
                + "&opacity=" + std::to_string(bgOp)
                + "&accent=" + accent;
            inst->css.clear();
        } else {
            inst->is_local_file = false;
            inst->url = normalize_chat_url(rawUrl);
            inst->css = applyCss ? build_chat_theme_css(style, fontPx, bgOp, accent, hideChrome) : "";
        }
    }
}

void push_chat_instance(BrowserSourceInstance *inst, bool was_native)
{
    if (!inst) return;
    if (was_native && !inst->is_native_chat) {
        call_chat_id_only(g_mid_chat_destroy, inst->id);
    } else if (!was_native && inst->is_native_chat) {
        call_java_id_only(g_mid_destroy, inst->id);
    }
    if (inst->is_native_chat) {
        push_native_chat_to_java(inst);
    } else {
        push_config_to_java(inst);
    }
}

void chat_get_defaults(obs_data_t *settings)
{
    obs_data_set_default_bool(settings, "multichat_enabled", false);
    obs_data_set_default_int(settings, "multichat_count", 3);
    obs_data_set_default_bool(settings, "multichat_show_platform", true);
    obs_data_set_default_bool(settings, "multichat_show_channel", true);
    for (int index = 1; index <= 6; ++index) {
        const auto suffix = std::to_string(index);
        obs_data_set_default_bool(settings, ("multichat_channel_" + suffix).c_str(), true);
        obs_data_set_default_string(settings, ("multichat_url_" + suffix).c_str(), "");
    }
    obs_data_set_default_string(settings, "url", "");
    obs_data_set_default_bool(settings, "use_native_engine", true);
    obs_data_set_default_int(settings, "chat_style", 0);
    obs_data_set_default_int(settings, "font_size", 18);
    obs_data_set_default_int(settings, "chat_render_scale", 2);
    obs_data_set_default_int(settings, "bg_opacity", 70);
    obs_data_set_default_bool(settings, "apply_css", true);
    obs_data_set_default_bool(settings, "hide_chrome", true);
    obs_data_set_default_string(settings, "accent_color", "38BDF8");
    obs_data_set_default_int(settings, "width", 460);
    obs_data_set_default_int(settings, "height", 720);
}

bool on_multichat_modified(obs_properties_t *props, obs_property_t *, obs_data_t *settings)
{
    const bool enabled = obs_data_get_bool(settings, "multichat_enabled");
    const bool nativeMode = enabled || obs_data_get_bool(settings, "use_native_engine");
    const int count = std::clamp(int(obs_data_get_int(settings, "multichat_count")), 1, 6);
    if (auto *p = obs_properties_get(props, "url")) obs_property_set_visible(p, !enabled);
    if (auto *p = obs_properties_get(props, "use_native_engine")) obs_property_set_visible(p, !enabled);
    if (auto *p = obs_properties_get(props, "multichat_count")) obs_property_set_visible(p, enabled);
    if (auto *p = obs_properties_get(props, "multichat_show_platform")) obs_property_set_visible(p, enabled);
    if (auto *p = obs_properties_get(props, "multichat_show_channel")) obs_property_set_visible(p, enabled);
    for (int index = 1; index <= 6; ++index) {
        if (auto *p = obs_properties_get(props, ("multichat_channel_" + std::to_string(index)).c_str()))
            obs_property_set_visible(p, enabled && index <= count);
    }
    if (auto *p = obs_properties_get(props, "chat_render_scale")) obs_property_set_visible(p, nativeMode);
    if (auto *p = obs_properties_get(props, "apply_css")) obs_property_set_visible(p, !nativeMode);
    if (auto *p = obs_properties_get(props, "hide_chrome")) obs_property_set_visible(p, !nativeMode);
    return true;
}

obs_properties_t *chat_get_properties(void *)
{
    obs_properties_t *p = obs_properties_create();
    auto *multi = obs_properties_add_bool(p, "multichat_enabled",
        NTR("Multichat · combinar varios canales",
            "Multichat · combinar vários canais",
            "Multichat · combine multiple channels"));
    obs_property_set_modified_callback(multi, on_multichat_modified);
    auto *count = obs_properties_add_int(p, "multichat_count",
        NTR("Cantidad de canales", "Quantidade de canais", "Number of channels"), 1, 6, 1);
    obs_property_set_modified_callback(count, on_multichat_modified);
    obs_properties_add_bool(p, "multichat_show_platform",
        NTR("Mostrar icono de la plataforma", "Mostrar ícone da plataforma", "Show platform icon"));
    obs_properties_add_bool(p, "multichat_show_channel",
        NTR("Mostrar nombre del canal", "Mostrar nome do canal", "Show channel name"));
    for (int index = 1; index <= 6; ++index) {
        auto suffix = std::to_string(index);
        obs_properties_t *channel = obs_properties_create();
        obs_properties_add_text(channel, ("multichat_url_" + suffix).c_str(),
            NTR("URL de YouTube, Twitch o Kick",
                "URL do YouTube, Twitch ou Kick",
                "YouTube, Twitch, or Kick URL"),
            OBS_TEXT_DEFAULT);
        const std::string chTitle = std::string(NTR("Canal ", "Canal ", "Channel ")) + suffix;
        obs_properties_add_group(p, ("multichat_channel_" + suffix).c_str(), chTitle.c_str(), OBS_GROUP_CHECKABLE, channel);
    }
    obs_properties_add_text(p, "url",
        NTR("URL del chat (Twitch, YouTube, Kick — vacío = vista previa)",
            "URL do chat (Twitch, YouTube, Kick — vazio = prévia)",
            "Chat URL (Twitch, YouTube, Kick — empty = preview)"),
        OBS_TEXT_DEFAULT);
    auto *nativeChk = obs_properties_add_bool(p, "use_native_engine",
        NTR("Motor nativo (10 diseños idénticos, WebSocket/extractor)",
            "Motor nativo (10 layouts idênticos, WebSocket/extrator)",
            "Native engine (10 identical layouts, WebSocket/extractor)"));
    obs_property_set_modified_callback(nativeChk, on_multichat_modified);
    obs_property_t *st = obs_properties_add_list(p, "chat_style",
        NTR("Diseño del chat", "Layout do chat", "Chat layout"),
        OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(st, NTR("Aurora Neon (Gaming Pro)", "Aurora Neon (Gaming Pro)", "Aurora Neon (Gaming Pro)"), 0);
    obs_property_list_add_int(st, NTR("Nombre Flotante (Streamer Top)", "Nome Flutuante (Streamer Top)", "Floating Name (Top Streamer)"), 1);
    obs_property_list_add_int(st, NTR("Cristal Frosted (Glassmorphism)", "Vidro Fosco (Glassmorphism)", "Frosted Glass (Glassmorphism)"), 2);
    obs_property_list_add_int(st, NTR("Minimal Flotante (Sin cajas)", "Minimal Flutuante (Sem caixas)", "Minimal Floating (No boxes)"), 3);
    obs_property_list_add_int(st, NTR("Esports HUD (Cyber Clean)", "Esports HUD (Cyber Clean)", "Esports HUD (Cyber Clean)"), 4);
    obs_property_list_add_int(st, NTR("Kawaii / VTuber Soft", "Kawaii / VTuber Soft", "Kawaii / VTuber Soft"), 5);
    obs_property_list_add_int(st, NTR("YouTube / Twitch Limpio", "YouTube / Twitch Limpo", "Clean YouTube / Twitch"), 6);
    obs_property_list_add_int(st, NTR("Degradado Neón (RGB Glow)", "Degradê Neon (RGB Glow)", "Neon Gradient (RGB Glow)"), 7);
    obs_property_list_add_int(st, NTR("Podcast / Estudio Pro", "Podcast / Estúdio Pro", "Podcast / Pro Studio"), 8);
    obs_property_list_add_int(st, NTR("Burbujas Chat (Estilo App)", "Bolhas de Chat (Estilo App)", "Chat Bubbles (App Style)"), 9);

    obs_properties_add_int_slider(p, "font_size",
        NTR("Tamaño del texto (px)", "Tamanho do texto (px)", "Text size (px)"), 12, 72, 1);
    auto *quality = obs_properties_add_list(p, "chat_render_scale",
        NTR("Resolución del chat (motor nativo)",
            "Resolução do chat (motor nativo)",
            "Chat resolution (native engine)"),
        OBS_COMBO_TYPE_RADIO, OBS_COMBO_FORMAT_INT);
    obs_property_set_long_description(quality,
        NTR("Aumenta la nitidez. Para cambiar el tamaño en la escena, ajusta Ancho y Alto.",
            "Aumenta a nitidez. Para mudar o tamanho na cena, ajuste Largura e Altura.",
            "Increases sharpness. To change size in the scene, adjust Width and Height."));
    obs_property_list_add_int(quality, NTR("Normal (1×)", "Normal (1×)", "Normal (1×)"), 1);
    obs_property_list_add_int(quality, NTR("Alta (2×)", "Alta (2×)", "High (2×)"), 2);
    obs_property_list_add_int(quality, NTR("Ultra (3×)", "Ultra (3×)", "Ultra (3×)"), 3);
    obs_properties_add_int_slider(p, "bg_opacity",
        NTR("Opacidad del fondo (%)", "Opacidade do fundo (%)", "Background opacity (%)"), 0, 100, 5);

    obs_property_t *ac = obs_properties_add_list(p, "accent_color",
        NTR("Color de acento", "Cor de destaque", "Accent color"),
        OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
    obs_property_list_add_string(ac, NTR("Cian Neón", "Ciano Neon", "Neon Cyan"), "38BDF8");
    obs_property_list_add_string(ac, NTR("Morado Twitch", "Roxo Twitch", "Twitch Purple"), "A855F7");
    obs_property_list_add_string(ac, NTR("Rojo YouTube", "Vermelho YouTube", "YouTube Red"), "F43F5E");
    obs_property_list_add_string(ac, NTR("Verde Kick", "Verde Kick", "Kick Green"), "22C55E");
    obs_property_list_add_string(ac, NTR("Dorado", "Dourado", "Gold"), "F59E0B");
    obs_property_list_add_string(ac, NTR("Rosa Neón", "Rosa Neon", "Neon Pink"), "EC4899");
    obs_property_list_add_string(ac, NTR("Blanco", "Branco", "White"), "FFFFFF");

    obs_properties_add_int(p, "width", NTR("Ancho", "Largura", "Width"), 160, 1920, 10);
    obs_properties_add_int(p, "height", NTR("Alto", "Altura", "Height"), 160, 1920, 10);
    obs_properties_add_bool(p, "apply_css",
        NTR("[Modo WebView] Aplicar CSS sobre la URL",
            "[Modo WebView] Aplicar CSS sobre a URL",
            "[WebView Mode] Apply CSS over URL"));
    obs_properties_add_bool(p, "hide_chrome",
        NTR("[Modo WebView] Ocultar barra superior y caja de escribir",
            "[Modo WebView] Ocultar barra superior e campo de texto",
            "[WebView Mode] Hide top bar and input box"));
    obs_properties_add_button(p, "interact",
        NTR("Interactuar / Iniciar sesión en el chat",
            "Interagir / Entrar no chat",
            "Interact / Sign in to chat"),
        on_interact_clicked);
    obs_properties_add_button(p, "refreshnocache",
        NTR("Recargar chat", "Recarregar chat", "Reload chat"),
        on_refresh_clicked);
    return p;
}

void *chat_create(obs_data_t *settings, obs_source_t *source)
{
    auto inst = std::make_shared<BrowserSourceInstance>();
    inst->id = ++g_browser_id_seq;
    inst->source = source;
    inst->showing = obs_source_showing(source);
    apply_chat_settings(inst.get(), settings);
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        g_instances[inst->id] = inst;
    }
    push_chat_instance(inst.get(), inst->is_native_chat);
    return new std::shared_ptr<BrowserSourceInstance>(std::move(inst));
}
} // namespace

extern "C" JNIEXPORT jfloat JNICALL
Java_org_obsandroid_port_NativeBridge_getBrowserCaptureScale(JNIEnv *, jclass, jlong id)
{
    AndroidCallbackScope callback;
    if (!callback) return 1.0f;
    std::lock_guard<std::mutex> lock(g_browser_mutex);
    auto found = g_instances.find(id);
    if (found == g_instances.end()) return 1.0f;
    return found->second->adaptive_capture.load() ? found->second->capture_scale.load() : -1.0f;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setBrowserContentSize(JNIEnv *, jclass, jlong id, jint width, jint height)
{
    AndroidCallbackScope callback;
    if (!callback || width < 64 || height < 64 || width > 3840 || height > 2160) return;
    std::lock_guard<std::mutex> lock(g_browser_mutex);
    auto found = g_instances.find(id);
    if (found == g_instances.end() || !found->second->is_inline_html.load()) return;
    found->second->width.store(width);
    found->second->height.store(height);
}

#ifdef OBS_ANDROID_EGM_TEST
extern "C" JNIEXPORT jlong JNICALL
Java_org_obsandroid_port_MultichatRegressionActivity_configureSource(JNIEnv *env, jclass, jstring name, jstring youtube, jstring kick)
{
    if (!name || !youtube || !kick || !obs_initialized()) return 0;
    bool outputs = false;
    obs_enum_outputs([](void *state, obs_output_t *output) {
        *static_cast<bool *>(state) |= obs_output_active(output);
        return true;
    }, &outputs);
    if (outputs) return 0;
    const char *sourceName = env->GetStringUTFChars(name, nullptr);
    obs_source_t *source = sourceName ? obs_get_source_by_name(sourceName) : nullptr;
    if (sourceName) env->ReleaseStringUTFChars(name, sourceName);
    if (!source) return 0;
    jlong id = 0;
    if (std::strcmp(obs_source_get_id(source), "android_chat_source") == 0) {
        const char *first = env->GetStringUTFChars(youtube, nullptr);
        const char *second = env->GetStringUTFChars(kick, nullptr);
        if (first && second) {
            obs_data_t *settings = obs_data_create();
            obs_data_set_bool(settings, "multichat_enabled", true);
            obs_data_set_int(settings, "multichat_count", 2);
            obs_data_set_bool(settings, "multichat_channel_1", true);
            obs_data_set_bool(settings, "multichat_channel_2", true);
            obs_data_set_string(settings, "multichat_url_1", first);
            obs_data_set_string(settings, "multichat_url_2", second);
            obs_source_update(source, settings);
            obs_data_release(settings);
            std::lock_guard<std::mutex> lock(g_browser_mutex);
            for (const auto &entry : g_instances) if (entry.second->source == source) { id = entry.first; break; }
        }
        if (first) env->ReleaseStringUTFChars(youtube, first);
        if (second) env->ReleaseStringUTFChars(kick, second);
    }
    obs_source_release(source);
    return id;
}
#endif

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
        const int w = holder->get()->width.load(std::memory_order_relaxed);
        return w > 0 ? uint32_t(w) : 1280u;
    };
    info.get_height = [](void *data) -> uint32_t {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        if (!holder || !*holder) return 720;
        const int h = holder->get()->height.load(std::memory_order_relaxed);
        return h > 0 ? uint32_t(h) : 720u;
    };
    info.video_render = [](void *data, gs_effect_t *effect) {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        if (!holder || !*holder) return;
        auto *inst = holder->get();
        update_capture_scale(*inst);
        const uint32_t draw_w = uint32_t(std::max(1, inst->width.load(std::memory_order_relaxed)));
        const uint32_t draw_h = uint32_t(std::max(1, inst->height.load(std::memory_order_relaxed)));
        if (inst->hw.active.load(std::memory_order_acquire)) {
            // The upload already ran under OBS's graphics lock in
            // push_browser_hw_impl. Only sample the retained output here.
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
                    gs_draw_sprite(inst->hw.obs_tex, 0, draw_w, draw_h);
                }
                gs_enable_framebuffer_srgb(previous_srgb);
                return;
            }
        }
        inst->frame.render(draw_w, draw_h);
    };
    info.icon_type = OBS_ICON_TYPE_BROWSER;
    obs_register_source(&info);

    obs_source_info chat_info = info;
    chat_info.id = "android_chat_source";
    chat_info.output_flags = OBS_SOURCE_VIDEO | OBS_SOURCE_CUSTOM_DRAW | OBS_SOURCE_SRGB | OBS_SOURCE_DO_NOT_DUPLICATE;
    chat_info.get_name = [](void *) { return NTR("Chat en Vivo (Diseños)", "Chat ao Vivo (Layouts)", "Live Chat (Layouts)"); };
    chat_info.create = chat_create;
    chat_info.update = [](void *data, obs_data_t *settings) {
        auto *holder = static_cast<std::shared_ptr<BrowserSourceInstance> *>(data);
        if (holder && *holder) {
            bool was_native = (*holder)->is_native_chat;
            apply_chat_settings(holder->get(), settings);
            push_chat_instance(holder->get(), was_native);
        }
    };
    chat_info.get_defaults = chat_get_defaults;
    chat_info.get_properties = chat_get_properties;
    obs_register_source(&chat_info);

    g_browser_registered = true;
}

void android_browser_shutdown()
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    jclass chatCls = nullptr;
    jmethodID chatMid = nullptr;
    std::vector<std::shared_ptr<BrowserSourceInstance>> remaining;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        jvm = g_browser_jvm;
        cls = g_browser_host_class;
        mid = g_mid_destroy_all;
        chatCls = g_chat_host_class;
        chatMid = g_mid_chat_destroy_all;
        remaining.reserve(g_instances.size());
        for (auto &kv : g_instances) {
            if (kv.second) remaining.push_back(kv.second);
        }
        g_instances.clear();
    }
    for (auto &inst : remaining) {
        inst->hw.active.store(false, std::memory_order_release);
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
    if (!jvm) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    if (cls && mid) {
        guard.env()->CallStaticVoidMethod(cls, mid);
        if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
    }
    if (chatCls && chatMid) {
        guard.env()->CallStaticVoidMethod(chatCls, chatMid);
        if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_registerChatHost(JNIEnv *env, jclass, jclass hostClass)
{
    std::lock_guard<std::mutex> lock(g_browser_mutex);
    if (g_chat_host_class) return;
    if (!g_browser_jvm) env->GetJavaVM(&g_browser_jvm);
    g_chat_host_class = static_cast<jclass>(env->NewGlobalRef(hostClass));
    if (!g_chat_host_class) return;
    auto get_mid = [&](const char *name, const char *sig) -> jmethodID {
        jmethodID m = env->GetStaticMethodID(g_chat_host_class, name, sig);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "ObsNativeChat", "Missing JNI method %s%s", name, sig);
            return nullptr;
        }
        return m;
    };
    g_mid_chat_create_update = get_mid("createOrUpdate", "(JLjava/lang/String;IIILjava/lang/String;IIIZ)V");
    g_mid_chat_set_visible = get_mid("setVisible", "(JZ)V");
    g_mid_chat_reload = get_mid("reload", "(J)V");
    g_mid_chat_interact = get_mid("interact", "(J)V");
    g_mid_chat_destroy = get_mid("destroy", "(J)V");
    g_mid_chat_destroy_all = get_mid("destroyAll", "()V");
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
    g_mid_capture_refresh = get_mid("requestCaptureRefresh", "(J)V");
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
Java_org_obsandroid_port_NativeBridge_pushBrowserBitmap(JNIEnv *env, jclass, jlong id, jobject bitmap, jboolean paired, jboolean transparent)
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
    return inst->frame.submitBitmap(env, bitmap, paired, transparent);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_releaseBrowserImports(JNIEnv *, jclass, jlong id)
{
    AndroidCallbackScope callback;
    if (!callback || !obs_initialized()) return;
    std::shared_ptr<BrowserSourceInstance> inst;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        auto it = g_instances.find(int64_t(id));
        if (it != g_instances.end()) inst = it->second;
    }
    if (!inst) return;
    obs_enter_graphics();
    if (!inst->destroyed.load(std::memory_order_acquire))
        inst->hw.release_imports();
    obs_leave_graphics();
}

static jint push_browser_hw_impl(JNIEnv *env, jlong id, jobject hwBuf, jint width, jint height,
                                 AndroidOesBlitMode mode, jboolean allowAsync)
{
    AndroidCallbackScope callback;
    if (!callback || !hwBuf || width <= 0 || height <= 0 || width > 4096 || height > 4096) return -2;
    std::shared_ptr<BrowserSourceInstance> inst;
    {
        std::lock_guard<std::mutex> lock(g_browser_mutex);
        auto it = g_instances.find(int64_t(id));
        if (it != g_instances.end()) inst = it->second;
    }
    if (!inst || inst->destroyed.load(std::memory_order_acquire)) return -2;
    AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, hwBuf);
    if (!ahb) return -2;
    obs_enter_graphics();
    if (inst->destroyed.load(std::memory_order_acquire)) {
        obs_leave_graphics();
        return -2;
    }
    if (!blit_browser_ahb(inst->hw, ahb, int(width), int(height), inst->id, mode)) {
        inst->hw.active.store(false, std::memory_order_release);
        // Do not release the Java-owned buffer while a failed blit may still be queued.
        android_gpu_release_fence(false);
        obs_leave_graphics();
        return -2;
    }
    int release_fd = android_gpu_release_fence(allowAsync == JNI_TRUE);
    obs_leave_graphics();
    inst->hw.reported_w.store(uint32_t(width), std::memory_order_relaxed);
    inst->hw.reported_h.store(uint32_t(height), std::memory_order_relaxed);
    inst->hw.active.store(true, std::memory_order_release);
    return release_fd;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_pushBrowserHardwareBuffer(
    JNIEnv *env, jclass, jlong id, jobject hwBuf, jint width, jint height, jboolean allowAsync)
{
    return push_browser_hw_impl(env, id, hwBuf, width, height, AndroidOesBlitMode::OpaqueLinear, allowAsync);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_pushBrowserHardwareBufferMode(
    JNIEnv *env, jclass, jlong id, jobject hwBuf, jint width, jint height, jint blitMode, jboolean allowAsync)
{
    AndroidOesBlitMode mode = AndroidOesBlitMode::OpaqueLinear;
    if (blitMode == 1) mode = AndroidOesBlitMode::PreserveAlphaLinear;
    else if (blitMode == 3) mode = AndroidOesBlitMode::VerticalDualBgAlpha;
    else if (blitMode == 4) mode = AndroidOesBlitMode::ChromaKeyAlpha;
    return push_browser_hw_impl(env, id, hwBuf, width, height, mode, allowAsync);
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
