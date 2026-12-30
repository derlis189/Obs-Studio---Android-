// SPDX-License-Identifier: GPL-2.0-or-later
#include <stddef.h>

// Exercise the production pool helpers with deterministic texture and queue doubles.
using uint32_t = unsigned;
constexpr int NUM_ENCODE_TEXTURE_FRAMES_TO_WAIT = 1, NUM_ENCODE_TEXTURES = 10;
constexpr int GS_RENDER_TARGET = 1;
struct video_output_info { int width, height; };
struct gs_texture_t { int format, pixels, width, height; };
struct obs_tex_frame { gs_texture_t *tex; uint32_t handle; };
struct Queue { unsigned size; obs_tex_frame last; };
struct obs_core_video_mix {
    video_output_info *video;
    gs_texture_t *render_texture, *output_texture, *display_texture;
    unsigned android_rgba_pool_size;
    Queue gpu_encoder_avail_queue, gpu_encoder_queue;
};

static gs_texture_t textures[NUM_ENCODE_TEXTURES];
static int allocated, copies, attempts;
static bool fail;
static video_output_info *video_output_get_info(video_output_info *info) { return info; }
static int gs_texture_get_color_format(gs_texture_t *texture) { return texture->format; }
static int gs_texture_get_width(gs_texture_t *texture) { return texture->width; }
static int gs_texture_get_height(gs_texture_t *texture) { return texture->height; }
static gs_texture_t *gs_texture_create(int w, int h, int fmt, int levels, void *, int flags)
{
    ++attempts;
    if (fail || allocated == NUM_ENCODE_TEXTURES || w != 1280 || h != 720 || fmt != 7 ||
        levels != 1 || flags != GS_RENDER_TARGET) return nullptr;
    textures[allocated] = gs_texture_t{fmt, 0, w, h};
    return &textures[allocated++];
}
static void deque_push_back(Queue *queue, obs_tex_frame *frame, unsigned size)
{
    queue->last = *frame;
    queue->size += size;
}
static void gs_copy_texture(gs_texture_t *dst, gs_texture_t *src)
{
    ++copies;
    dst->pixels = src->pixels;
}
#include "../../out/src/obs-studio/libobs/util/android-encoder-pool.h"

#define CHECK(condition) do { if (!(condition)) return __LINE__; } while (0)
int main()
{
    video_output_info info{1280, 720};
    gs_texture_t scene{7, 42, 1280, 720}, scaled{7, 35, 1280, 720}, mismatched{7, 99, 640, 360};
    obs_core_video_mix mix{&info, &scene, &scaled, nullptr};
    auto &available = mix.gpu_encoder_avail_queue;
    android_grow_rgba_pool(&mix, 1); // Disabled before initialization and for P010.
    CHECK(!attempts);
    for (int i = 0; i < ANDROID_RGBA_INITIAL_TEXTURES; ++i)
        CHECK(android_add_rgba_texture(&mix));
    CHECK(allocated == 4 && mix.android_rgba_pool_size == 4);
    android_grow_rgba_pool(&mix, 1);
    CHECK(attempts == 4); // Free frames already available.
    available.size = 0;
    mix.gpu_encoder_queue.size = sizeof(obs_tex_frame);
    android_grow_rgba_pool(&mix, 2);
    CHECK(attempts == 4); // A duplicate must reuse the queued frame.
    for (int i = 4; i < NUM_ENCODE_TEXTURES; ++i) {
        android_grow_rgba_pool(&mix, 1);
        CHECK(allocated == i + 1 && available.last.tex == &textures[i]);
        available.size = 0;
    }
    android_grow_rgba_pool(&mix, 1);
    CHECK(attempts == NUM_ENCODE_TEXTURES);
    mix.android_rgba_pool_size = 4;
    fail = true;
    android_grow_rgba_pool(&mix, 1);
    android_grow_rgba_pool(&mix, 1);
    CHECK(attempts == NUM_ENCODE_TEXTURES + 1 && !available.size && !mix.android_rgba_pool_size);

    obs_tex_frame frame{&textures[0]};
    android_queue_rgba_texture(&mix, &frame, &scaled, true, 1);
    android_queue_rgba_texture(&mix, &frame, &scaled, false, 2);
    CHECK(copies == 2 && frame.tex->pixels == 35 && mix.output_texture == &scaled);
    android_queue_rgba_texture(&mix, &frame, &scaled, false, 1);
    CHECK(copies == 2 && frame.tex == &scaled && mix.output_texture == &textures[0]);
    mix.output_texture = nullptr;
    frame.tex = &textures[1];
    android_queue_rgba_texture(&mix, &frame, &scene, false, 1);
    CHECK(copies == 2 && frame.tex == &scene && mix.display_texture == &scene &&
          mix.render_texture == &textures[1] && !mix.output_texture);
    mix.render_texture = &mismatched;
    frame.tex = &textures[2];
    android_queue_rgba_texture(&mix, &frame, &mismatched, false, 1);
    CHECK(copies == 3 && frame.tex == &textures[2] && frame.tex->pixels == 99 &&
          mix.render_texture == &mismatched && !mix.output_texture);
    return 0;
}
