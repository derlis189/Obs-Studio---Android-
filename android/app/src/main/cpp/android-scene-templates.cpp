// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-scene-templates.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdlib>
#include <utility>

#include <nlohmann/json.hpp>

namespace {
using json = nlohmann::json;

enum class Format { Gaming, Event, Worship, Sports, Interview, Irl };

struct Template {
    const char *id, *label, *description;
    Format format;
    const char *badge, *accent, *background, *panel;
};

constexpr std::array catalog{
    Template{"gaming", "Gaming", "Pantalla del juego, cámara frontal en esquina y escena solo cámara.",
             Format::Gaming, "GAMING", "#53E5E0", "#081223", "#132342"},
    Template{"event", "Eventos", "Escenario, segunda cámara y rótulo para el presentador.",
             Format::Event, "EVENTO EN VIVO", "#F9BC68", "#161018", "#302038"},
    Template{"worship", "Cultos", "Alabanza, predicación, segunda toma y lectura bíblica.",
             Format::Worship, "CULTO EN VIVO", "#F2CD86", "#102421", "#1E3732"},
    Template{"sports", "Deportes", "Cámara de cancha, marcador editable, entretiempo y cierre.",
             Format::Sports, "DEPORTES", "#9DE66D", "#101C20", "#20341F"},
    Template{"interview", "Entrevistas", "Presentador e invitado lado a lado, más una toma del presentador.",
             Format::Interview, "ENTREVISTA", "#D1AAFF", "#18122B", "#2B2149"},
    Template{"irl", "IRL", "Cámara trasera para recorrer y frontal para hablar a la audiencia.",
             Format::Irl, "EN DIRECTO", "#FF986B", "#231620", "#3D2632"},
};

struct Rect { double x, y, w, h; };
constexpr Rect full{0, 0, 1, 1};

uint32_t obs_color(const char *hex)
{
    const auto rgb = uint32_t(std::strtoul(hex + 1, nullptr, 16));
    return 0xff000000u | (rgb >> 16) | (rgb & 0xff00u) | ((rgb & 0xffu) << 16);
}

class Collection {
    const Template &style;
    uint32_t width, height;
    json sources = json::array();
    json order = json::array();

    int x(double value) const { return int(std::lround(value * width)); }
    int y(double value) const { return int(std::lround(value * height)); }

    void source(const char *kind, const std::string &name, json config)
    {
        sources.push_back({{"id", kind}, {"name", name}, {"settings", std::move(config)}});
    }

    static void layer(json &items, const std::string &name, int x, int y, int w, int h,
                      obs_bounds_type bounds, bool locked)
    {
        items.push_back({{"id", items.size() + 1}, {"name", name}, {"visible", true},
                         {"locked", locked}, {"align", OBS_ALIGN_TOP | OBS_ALIGN_LEFT},
                         {"pos", {{"x", x}, {"y", y}}}, {"scale", {{"x", 1.0}, {"y", 1.0}}},
                         {"bounds_type", bounds}, {"bounds_align", OBS_ALIGN_CENTER},
                         {"bounds", {{"x", w}, {"y", h}}}});
    }

    void layer(json &items, const std::string &name, Rect r,
               obs_bounds_type bounds = OBS_BOUNDS_SCALE_INNER, bool locked = false) const
    {
        layer(items, name, x(r.x), y(r.y), x(r.w), y(r.h), bounds, locked);
    }

    void color(const std::string &name, const char *hex)
    {
        source("color_source_v3", name, {{"color", obs_color(hex)}, {"width", 160}, {"height", 90}});
    }

    void make_title(json &items, const std::string &sourceName, const std::string &title,
                    const char *subtitle, Rect r, int design)
    {
        const int rw = std::max(2, x(r.w));
        const int rh = std::max(2, y(r.h));
        const double scale = std::min({1.0, 1280.0 / rw, 720.0 / rh});
        source("android_advanced_title_source", sourceName, {
            {"at_local_mode", true}, {"at_template", design}, {"at_badge", style.badge},
            {"at_title", title}, {"at_subtitle", subtitle}, {"at_ticker", ""},
            {"at_accent_color", style.accent}, {"at_bg_color", style.background}, {"at_text_color", "#FFFFFF"},
            {"at_align", 1}, {"at_anim_in", 5}, {"at_in_ms", 250}, {"at_shimmer", false},
            {"width", std::max(2, int(rw * scale))}, {"height", std::max(2, int(rh * scale))}
        });
        layer(items, sourceName, r);
    }

    void scene(const std::string &name, json items)
    {
        const auto count = items.size();
        source("scene", name, {{"items", std::move(items)}, {"id_counter", count}});
        order.push_back({{"name", name}});
    }

    json frame() const
    {
        json items = json::array();
        layer(items, "Fondo", full, OBS_BOUNDS_STRETCH, true);
        layer(items, "Acento", {0, 0, 1, .013}, OBS_BOUNDS_STRETCH, true);
        return items;
    }

    void slate(const char *name, const std::string &title, const char *subtitle)
    {
        auto items = frame();
        layer(items, "Panel", {.055, .12, .89, .76}, OBS_BOUNDS_STRETCH, true);
        make_title(items, std::string("Título · ") + name, title, subtitle, {.085, .15, .83, .70}, 5);
        scene(name, std::move(items));
    }

    void camera(const std::string &name, const char *device)
    {
        source("android_camera", name, {{"device_id", device}, {"enabled", true}, {"auto_fit", false}});
    }

    void video_layer(json &items, const std::string &name, Rect r) const
    {
        layer(items, "Panel", r, OBS_BOUNDS_STRETCH, true);
        layer(items, name, {r.x + .004, r.y + .005, r.w - .008, r.h - .010});
    }

    void microphone(json &items) const
    {
        layer(items, "Micrófono", 0, 0, 0, 0, OBS_BOUNDS_NONE, false);
    }

    void live(const char *name, const std::string &primary, const char *subtitle,
              const std::string &secondary = {}, bool sideBySide = false,
              const std::string &overlay = {})
    {
        auto items = frame();
        if (sideBySide) {
            video_layer(items, primary, {.035, .11, .455, .70});
            video_layer(items, secondary, {.51, .11, .455, .70});
        } else {
            video_layer(items, primary, {.028, .047, .944, .80});
            if (!secondary.empty())
                video_layer(items, secondary, {.71, .545, .222, .265});
        }
        make_title(items, std::string("Rótulo · ") + name, name, subtitle, {.05, .85, .90, .13},
                   style.format == Format::Sports ? 1 : style.format == Format::Interview ? 3 : 2);
        if (!overlay.empty()) {
            const Rect position = style.format == Format::Sports ? Rect{.06, .065, .52, .17}
                                                                : Rect{.09, .56, .82, .27};
            layer(items, overlay, position);
        }
        microphone(items);
        scene(name, std::move(items));
    }

public:
    Collection(const Template &style, uint32_t width, uint32_t height)
        : style(style), width(width), height(height) {}

    json build(const std::string &name)
    {
        color("Fondo", style.background);
        color("Panel", style.panel);
        color("Acento", style.accent);
        // Do not start the microphone as a side effect of creating a collection.
        source("android_microphone", "Micrófono", {{"enabled", false}});
        slate("Inicio", name, "Comenzamos en breve");

        switch (style.format) {
        case Format::Gaming:
            camera("Cámara frontal", "front");
            source("android_screen", "Pantalla del juego", {
                {"enabled", true}, {"auto_fit", false}, {"capture_audio", true}
            });
            live("Partida", "Pantalla del juego", "Gaming en directo", "Cámara frontal");
            live("Solo cámara", "Cámara frontal", "Charlando con el chat");
            slate("Pausa", "Volvemos en breve", "Gracias por esperar");
            break;
        case Format::Event:
            camera("Cámara del escenario", "back");
            camera("Cámara del presentador", "front");
            live("Escenario", "Cámara del escenario", "Programa principal");
            live("Dos tomas", "Cámara del escenario", "Escenario y presentador",
                 "Cámara del presentador", true);
            slate("Pausa", "Intermedio", "El evento continúa en breve");
            break;
        case Format::Worship:
            camera("Cámara del púlpito", "back");
            camera("Cámara de apoyo", "front");
            source("android_bible_source", "Texto bíblico", {{"bible_style", 0}});
            live("Alabanza", "Cámara del púlpito", "Tiempo de alabanza", "Cámara de apoyo");
            live("Predicación", "Cámara del púlpito", "Mensaje");
            live("Lectura bíblica", "Cámara del púlpito", "Lectura en directo", {}, false, "Texto bíblico");
            slate("Pausa", "Intermedio", "Continuamos en breve");
            break;
        case Format::Sports:
            camera("Cámara de cancha", "back");
            source("android_scoreboard_source", "Marcador", {{"sb_style", 1}, {"show_clock", true}});
            live("Partido", "Cámara de cancha", "Cobertura en directo", {}, false, "Marcador");
            slate("Entretiempo", "Entretiempo", "Volvemos con el partido en breve");
            break;
        case Format::Interview:
            camera("Cámara del invitado", "back");
            camera("Cámara del presentador", "front");
            live("Entrevista", "Cámara del presentador", "Presentador e invitado", "Cámara del invitado", true);
            live("Presentador", "Cámara del presentador", "Conversación");
            slate("Pausa", "Volvemos en breve", "Gracias por acompañarnos");
            break;
        case Format::Irl:
            camera("Vista del recorrido", "back");
            camera("Cámara frontal", "front");
            live("Recorrido", "Vista del recorrido", "En ruta");
            live("Presentador", "Cámara frontal", "Desde el lugar");
            slate("Pausa", "Volvemos en breve", "Continuamos el recorrido en un momento");
            break;
        }

        slate("Cierre", "Gracias por acompañarnos", name.c_str());
        return {{"name", name}, {"current_scene", "Inicio"}, {"current_program_scene", "Inicio"},
                {"sources", std::move(sources)}, {"scene_order", std::move(order)}};
    }
};
} // namespace

obs_data_array_t *android_scene_template_catalog()
{
    auto *array = obs_data_array_create();
    for (const auto &entry : catalog) {
        auto *data = obs_data_create();
        obs_data_set_string(data, "id", entry.id);
        obs_data_set_string(data, "name", entry.label);
        obs_data_set_string(data, "description", entry.description);
        obs_data_array_push_back(array, data);
        obs_data_release(data);
    }
    return array;
}

obs_data_t *android_scene_template_create(const std::string &id, const std::string &name,
                                         uint32_t width, uint32_t height)
{
    if (!width || !height) return nullptr;
    for (const auto &entry : catalog) {
        if (id == entry.id) {
            const auto doc = Collection(entry, width, height).build(name).dump();
            return obs_data_create_from_json(doc.c_str());
        }
    }
    return nullptr;
}

extern "C" __attribute__((visibility("default"))) obs_data_array_t *obs_android_get_scene_templates()
{
    return android_scene_template_catalog();
}

extern "C" __attribute__((visibility("default"))) obs_data_t *obs_android_build_scene_template(
    const char *id, const char *name)
{
    obs_video_info video{};
    if (!id || !name || !obs_get_video_info(&video)) return nullptr;
    return android_scene_template_create(id, name, video.base_width, video.base_height);
}
