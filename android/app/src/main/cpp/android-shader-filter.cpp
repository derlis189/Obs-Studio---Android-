// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-shader-filter.h"
#include "android-native-i18n.h"
#include <obs-module.h>
#include <graphics/vec2.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>

namespace {

constexpr const char *kShaderFilterEffectSrc = R"EFFECT(
uniform float4x4 ViewProj;
uniform texture2d image;

uniform float2 uv_size;
uniform int preset;
uniform float intensity;
uniform float elapsed_time;
uniform float param_scale;
uniform float pixel_size;

sampler_state linearSampler {
	Filter   = Linear;
	AddressU = Clamp;
	AddressV = Clamp;
};

struct VertData {
	float4 pos : POSITION;
	float2 uv  : TEXCOORD0;
};

VertData VSDefault(VertData v_in)
{
	VertData v_out;
	v_out.pos = mul(float4(v_in.pos.xyz, 1.0), ViewProj);
	v_out.uv  = v_in.uv;
	return v_out;
}

float hash11(float p)
{
	p = frac(p * 0.1031);
	p *= p + 33.33;
	p *= p + p;
	return frac(p);
}

float4 PSMain(VertData v_in) : TARGET
{
	float2 uv = v_in.uv;
	float2 texel = 1.0 / max(uv_size, float2(1.0, 1.0));

	// Sample the center of each square block, including partial blocks at the edges.
	if (preset == 8) {
		float2 start = floor(uv * uv_size / pixel_size) * pixel_size;
		float2 end = min(start + pixel_size, uv_size);
		return image.Sample(linearSampler, (start + end) * 0.5 * texel);
	}
	if (preset == 9) {
		return image.Sample(linearSampler, float2(1.0 - uv.x, uv.y));
	}
	if (preset == 10) {
		return image.Sample(linearSampler, float2(uv.x, 1.0 - uv.y));
	}
	if (preset == 11) {
		return image.Sample(linearSampler, 1.0 - uv);
	}
	float4 src = image.Sample(linearSampler, uv);
	float k = clamp(intensity, 0.0, 1.0);

	// 0 = Viñeta cinematográfica
	if (preset == 0) {
		float2 d = (uv - 0.5) * 2.0;
		float dist = length(d) * max(0.35, param_scale);
		float vig = smoothstep(1.35, 0.35, dist);
		return float4(src.rgb * lerp(1.0, vig, k), src.a);
	}

	// 1 = CRT Retro / Scanlines
	if (preset == 1) {
		float2 c = uv - 0.5;
		float r2 = dot(c, c);
		float2 warped = 0.5 + c * (1.0 + r2 * 0.18 * k);
		if (warped.x < 0.0 || warped.x > 1.0 || warped.y < 0.0 || warped.y > 1.0)
			return float4(0.0, 0.0, 0.0, src.a);
		float4 col = image.Sample(linearSampler, warped);
		float scan = 0.5 + 0.5 * sin(warped.y * uv_size.y * 3.14159 * max(0.5, param_scale) + elapsed_time * 4.0);
		col.rgb *= lerp(1.0, 0.72 + 0.28 * scan, k);
		return col;
	}

	// 2 = Aberración Cromática (RGB Split)
	if (preset == 2) {
		float2 shift = (uv - 0.5) * 0.025 * k * max(0.25, param_scale);
		float r = image.Sample(linearSampler, clamp(uv + shift, 0.0, 1.0)).r;
		float g = src.g;
		float b = image.Sample(linearSampler, clamp(uv - shift, 0.0, 1.0)).b;
		return float4(r, g, b, src.a);
	}

	// 3 = Resplandor / Bloom suave
	if (preset == 3) {
		float rad = max(1.0, 4.0 * param_scale);
		float3 acc = float3(0.0, 0.0, 0.0);
		acc += image.Sample(linearSampler, uv + float2( rad,  0.0) * texel).rgb;
		acc += image.Sample(linearSampler, uv + float2(-rad,  0.0) * texel).rgb;
		acc += image.Sample(linearSampler, uv + float2( 0.0,  rad) * texel).rgb;
		acc += image.Sample(linearSampler, uv + float2( 0.0, -rad) * texel).rgb;
		acc += image.Sample(linearSampler, uv + float2( rad,  rad) * texel).rgb;
		acc += image.Sample(linearSampler, uv + float2(-rad, -rad) * texel).rgb;
		acc += image.Sample(linearSampler, uv + float2( rad, -rad) * texel).rgb;
		acc += image.Sample(linearSampler, uv + float2(-rad,  rad) * texel).rgb;
		acc *= 0.125;
		float3 bright = max(acc - 0.55, float3(0.0, 0.0, 0.0));
		return float4(saturate(src.rgb + bright * (1.8 * k)), src.a);
	}

	// 4 = B&N / Sepia cinemático
	if (preset == 4) {
		float luma = dot(src.rgb, float3(0.2126, 0.7152, 0.0722));
		float3 sepia = float3(luma * 1.07, luma * 0.94, luma * 0.76);
		float3 mono = lerp(float3(luma, luma, luma), sepia, clamp((param_scale - 0.5), 0.0, 1.0));
		return float4(lerp(src.rgb, saturate(mono), k), src.a);
	}

	// 5 = Nitidez (Sharpen)
	if (preset == 5) {
		float rad = max(1.0, param_scale);
		float3 n = image.Sample(linearSampler, uv + float2(0.0, -rad) * texel).rgb;
		float3 s = image.Sample(linearSampler, uv + float2(0.0,  rad) * texel).rgb;
		float3 e = image.Sample(linearSampler, uv + float2( rad, 0.0) * texel).rgb;
		float3 w = image.Sample(linearSampler, uv + float2(-rad, 0.0) * texel).rgb;
		float3 sharp = src.rgb * 5.0 - (n + s + e + w);
		return float4(saturate(lerp(src.rgb, sharp, k * 0.85)), src.a);
	}

	// 6 = Glitch Digital Animado
	if (preset == 6) {
		float band = floor(uv.y * 28.0 * max(0.5, param_scale));
		float t = floor(elapsed_time * 12.0);
		float rnd = hash11(band + t * 17.3);
		float glitch_active = step(1.0 - 0.35 * k, rnd);
		float offset = (hash11(band * 3.1 + t) - 0.5) * 0.08 * k * glitch_active;
		float2 guv = float2(frac(uv.x + offset), uv.y);
		float r = image.Sample(linearSampler, float2(clamp(guv.x + 0.008 * k * glitch_active, 0.0, 1.0), guv.y)).r;
		float g = image.Sample(linearSampler, guv).g;
		float b = image.Sample(linearSampler, float2(clamp(guv.x - 0.008 * k * glitch_active, 0.0, 1.0), guv.y)).b;
		return float4(r, g, b, src.a);
	}

	// 7 = Espejo / Caleidoscopio
	float2 muv = uv;
	if (muv.x > 0.5) muv.x = 1.0 - muv.x;
	if (param_scale > 1.1 && muv.y > 0.5) muv.y = 1.0 - muv.y;
	float4 mirrored = image.Sample(linearSampler, muv);
	return lerp(src, mirrored, k);
}

technique Draw
{
	pass
	{
		vertex_shader = VSDefault(v_in);
		pixel_shader  = PSMain(v_in);
	}
}
)EFFECT";

struct ShaderFilter {
    obs_source_t *context{nullptr};
    gs_effect_t *effect{nullptr};
    gs_eparam_t *ep_uv_size{nullptr};
    gs_eparam_t *ep_preset{nullptr};
    gs_eparam_t *ep_intensity{nullptr};
    gs_eparam_t *ep_time{nullptr};
    gs_eparam_t *ep_scale{nullptr};
    gs_eparam_t *ep_pixel_size{nullptr};

    int preset{0};
    float intensity{0.75f};
    float speed{1.0f};
    float param_scale{1.0f};
    float elapsed_time{0.0f};
    int pixel_size{16};
    std::string compiled;
};

const char *shader_name(void *) {
    return NTR("Filtro Shader GPU (Efectos)", "Filtro Shader GPU (Efeitos)", "GPU Shader Filter (Effects)");
}

void shader_defaults(obs_data_t *settings) {
    obs_data_set_default_int(settings, "preset", 0);
    obs_data_set_default_double(settings, "intensity", 0.75);
    obs_data_set_default_double(settings, "speed", 1.0);
    obs_data_set_default_double(settings, "param_scale", 1.0);
    obs_data_set_default_int(settings, "pixel_size", 16);
    obs_data_set_default_string(settings, "expression", "float4(1.0 - src.rgb, src.a)");
}

void shader_update(void *data, obs_data_t *settings) {
    auto *f = static_cast<ShaderFilter *>(data);
    const int preset = int(std::clamp<int64_t>(obs_data_get_int(settings, "preset"), 0, 12));
    std::string expr;
    if (preset == 12) {
        expr = obs_data_get_string(settings, "expression");
        if (expr.empty() || expr.size() > 768 ||
            expr.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789()_., +-*/") != std::string::npos ||
            expr.find("//") != expr.npos || expr.find("/*") != expr.npos) return;
    }
    if (!f->effect || expr != f->compiled) {
        std::string effect = kShaderFilterEffectSrc;
        if (preset == 12) {
            auto start = effect.find("// Sample the center");
            auto end = effect.find("technique Draw", start);
            effect.replace(start, end-start, "float4 src = image.Sample(linearSampler, uv);\n"
                "return lerp(src, " + expr + ", intensity);\n}\n");
        }
        obs_enter_graphics();
        char *err = nullptr;
        auto *next = gs_effect_create(effect.c_str(), "android_shader_filter", &err);
        if (err) { blog(LOG_WARNING,"[ShaderFilter] %s",err); bfree(err); }
        if (next) {
            if (f->effect) gs_effect_destroy(f->effect);
            f->effect = next;
            f->compiled = expr;
            f->ep_uv_size = gs_effect_get_param_by_name(next, "uv_size");
            f->ep_preset = gs_effect_get_param_by_name(next, "preset");
            f->ep_intensity = gs_effect_get_param_by_name(next, "intensity");
            f->ep_time = gs_effect_get_param_by_name(next, "elapsed_time");
            f->ep_scale = gs_effect_get_param_by_name(next, "param_scale");
            f->ep_pixel_size = gs_effect_get_param_by_name(next, "pixel_size");
        }
        obs_leave_graphics();
        if (!next) return;
    }
    f->preset = preset;
    f->pixel_size = int(std::clamp<int64_t>(obs_data_get_int(settings, "pixel_size"), 2, 128));
    f->intensity = std::clamp(float(obs_data_get_double(settings, "intensity")), 0.0f, 1.0f);
    f->speed = std::clamp(float(obs_data_get_double(settings, "speed")), 0.0f, 5.0f);
    f->param_scale = std::clamp(float(obs_data_get_double(settings, "param_scale")), 0.2f, 3.0f);
}

bool shader_preset_changed(obs_properties_t *props, obs_property_t *, obs_data_t *settings) {
    const auto preset = obs_data_get_int(settings, "preset");
    obs_property_set_visible(obs_properties_get(props, "pixel_size"), preset == 8);
    for (const char *name : {"intensity", "param_scale", "speed"})
        obs_property_set_visible(obs_properties_get(props, name), preset < 8 || preset == 12);
    obs_property_set_visible(obs_properties_get(props, "expression"), preset == 12);
    return true;
}

obs_properties_t *shader_properties(void *) {
    obs_properties_t *props = obs_properties_create();
    obs_property_t *list = obs_properties_add_list(
        props, "preset", "Efecto GPU", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(list, "Viñeta cinematográfica", 0);
    obs_property_list_add_int(list, "CRT Retro / Scanlines", 1);
    obs_property_list_add_int(list, "Aberración cromática (RGB Split)", 2);
    obs_property_list_add_int(list, "Resplandor / Bloom", 3);
    obs_property_list_add_int(list, "Blanco y Negro / Sepia", 4);
    obs_property_list_add_int(list, "Nitidez (Sharpen)", 5);
    obs_property_list_add_int(list, "Glitch digital animado", 6);
    obs_property_list_add_int(list, "Espejo / Caleidoscopio", 7);
    obs_property_list_add_int(list, "Pixelado", 8);
    obs_property_list_add_int(list, "Espejo horizontal", 9);
    obs_property_list_add_int(list, "Espejo vertical", 10);
    obs_property_list_add_int(list, "Espejo horizontal y vertical", 11);
    obs_property_list_add_int(list, "Shader personalizado · expresión float4", 12);
    obs_property_set_visible(obs_properties_add_text(props, "expression",
        "Código (src, uv, elapsed_time, param_scale)", OBS_TEXT_DEFAULT), false);

    obs_properties_add_float_slider(props, "intensity", "Intensidad", 0.0, 1.0, 0.01);
    obs_properties_add_float_slider(props, "param_scale", "Escala / Radio / Tono", 0.2, 3.0, 0.05);
    obs_properties_add_float_slider(props, "speed", "Velocidad animación", 0.0, 5.0, 0.1);
    obs_property_set_visible(obs_properties_add_int_slider(props, "pixel_size", "Tamaño de bloque (px)", 2, 128, 1), false);
    obs_property_set_modified_callback(list, shader_preset_changed);
    return props;
}

void *shader_create(obs_data_t *settings, obs_source_t *source) {
    auto *f = new ShaderFilter();
    f->context = source;
    shader_update(f, settings);
    return f;
}

void shader_destroy(void *data) {
    auto *f = static_cast<ShaderFilter *>(data);
    if (!f) return;
    if (f->effect) {
        obs_enter_graphics();
        gs_effect_destroy(f->effect);
        obs_leave_graphics();
        f->effect = nullptr;
    }
    delete f;
}

void shader_tick(void *data, float seconds) {
    auto *f = static_cast<ShaderFilter *>(data);
    if (!f || f->speed == 0 || (f->preset >= 8 && f->preset < 12)) return;
    f->elapsed_time += seconds * f->speed;
    if (f->elapsed_time > 10000.0f) f->elapsed_time -= 10000.0f;
}

void shader_render(void *data, gs_effect_t *) {
    auto *f = static_cast<ShaderFilter *>(data);
    if (!f || !f->context || !f->effect || ((f->preset < 8 || f->preset == 12) && f->intensity <= 0.001f)) {
        if (f && f->context) obs_source_skip_video_filter(f->context);
        return;
    }
    obs_source_t *target = obs_filter_get_target(f->context);
    if (!target) {
        obs_source_skip_video_filter(f->context);
        return;
    }
    const uint32_t w = obs_source_get_base_width(target);
    const uint32_t h = obs_source_get_base_height(target);
    if (w == 0 || h == 0) {
        obs_source_skip_video_filter(f->context);
        return;
    }

    if (!obs_source_process_filter_begin(f->context, GS_RGBA, OBS_ALLOW_DIRECT_RENDERING)) {
        return;
    }
    struct vec2 uv_sz;
    vec2_set(&uv_sz, float(w), float(h));
    if (f->ep_uv_size) gs_effect_set_vec2(f->ep_uv_size, &uv_sz);
    if (f->ep_preset) gs_effect_set_int(f->ep_preset, f->preset);
    if (f->ep_intensity) gs_effect_set_float(f->ep_intensity, f->intensity);
    if (f->ep_time) gs_effect_set_float(f->ep_time, f->elapsed_time);
    if (f->ep_scale) gs_effect_set_float(f->ep_scale, f->param_scale);
    if (f->ep_pixel_size) gs_effect_set_float(f->ep_pixel_size, float(f->pixel_size));
    obs_source_process_filter_end(f->context, f->effect, w, h);
}

} // namespace

void android_shader_filter_register() {
    obs_source_info info{};
    info.id = "android_shader_filter";
    info.type = OBS_SOURCE_TYPE_FILTER;
    info.output_flags = OBS_SOURCE_VIDEO;
    info.get_name = shader_name;
    info.create = shader_create;
    info.destroy = shader_destroy;
    info.update = shader_update;
    info.get_defaults = shader_defaults;
    info.get_properties = shader_properties;
    info.video_tick = shader_tick;
    info.video_render = shader_render;
    obs_register_source(&info);
}

#ifdef OBS_ANDROID_EGM_TEST
bool android_test_shader_expression() {
    auto *s = obs_data_create();
    shader_defaults(s);
    obs_data_set_int(s, "preset", 12);
    auto *f = static_cast<ShaderFilter *>(shader_create(s,nullptr));
    bool compiled = f && f->effect && f->preset == 12;
    shader_destroy(f);
    obs_data_release(s);
    return compiled;
}
#endif
