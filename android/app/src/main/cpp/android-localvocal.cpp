// SPDX-License-Identifier: GPL-2.0-or-later
// Mobile adaptation of LocalVocal's transcription filter and send_caption_to_source.
// royshil/obs-localvocal 4905261e1d10f689c7d7cf26a46dab980ef7579d
#include "android-audio-monitor.h"
#include "android-native-i18n.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs-module.h>
#include <dlfcn.h>
#include <unistd.h>
#include <sys/resource.h>
#include <atomic>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <vector>
#include <string>
#include <cstring>

namespace {
std::string model;
constexpr unsigned window = 48000; // three seconds at 16 kHz
bool text_source(obs_source_t *s) {
    if (!s) return false;
    auto id = obs_source_get_id(s);
    return id && (!strcmp(id,"text_ft2_source") || !strcmp(id,"text_ft2_source_v2"));
}
void send_caption_to_source(const std::string &name, const char *line) {
    auto target = obs_get_source_by_name(name.c_str());
    if (text_source(target)) {
        auto settings = obs_data_create();
        obs_data_set_string(settings, "text", line);
        obs_source_update(target, settings);
        obs_data_release(settings);
    }
    obs_source_release(target);
}

struct Caption {
    std::mutex mutex;
    std::condition_variable ready;
    std::atomic<bool> cancel{false}, armed{false};
    std::thread thread;
    std::string target, language;
    unsigned pos = 0, phase = 0, count = 0, revision = 0;
    float sum = 0, energy = 0;
    bool pending = false, silent = false;
    bool hasSpeech = false;
    std::vector<float> input, queued;
    ~Caption() {
        { std::lock_guard<std::mutex> guard(mutex); cancel = true; }
        ready.notify_one();
        if (thread.joinable()) thread.join();
    }
    void run() {
        setpriority(PRIO_PROCESS, 0, 10);
        void *lib = nullptr, *ctx = nullptr;
        using Decode = bool (*)(void *, const float *, int, const char *, char *, size_t, std::atomic<bool> *);
        Decode decode = nullptr;
        void (*close_model)(void *) = nullptr;
        std::vector<float> pcm(window);
        bool showing = false;
        unsigned lastRev = 0;
        for (;;) {
            std::unique_lock<std::mutex> lock(mutex);
            if (!ctx) ready.wait(lock,[&]{return cancel || pending;});
            else if (!ready.wait_for(lock, std::chrono::seconds(20), [&]{return cancel || pending || !armed;})) {
                if (ctx) { lock.unlock(); close_model(ctx); ctx = nullptr; }
                continue;
            }
            if (cancel) break;
            if (!armed) {
                lock.unlock();
                if (ctx) close_model(ctx);
                ctx = nullptr;
                continue;
            }
            pcm.swap(queued);
            pending = false;
            const auto name = target, lang = language;
            unsigned rev = revision;
            bool quiet = silent;
            lock.unlock();
            if (lastRev != rev) showing = false;
            lastRev = rev;
            if (quiet && !showing) continue;
            char line[1024]{};
            if (!quiet) {
                if (!lib) {
                    lib = dlopen("libobs-voice.so", RTLD_NOW | RTLD_LOCAL);
                    if (lib) {
                        decode = (Decode)dlsym(lib, "voice_decode");
                        close_model = (void (*)(void *))dlsym(lib, "voice_close");
                    }
                }
                auto open_model = lib ? (void *(*)(const char *))dlsym(lib,"voice_open") : nullptr;
                if (!ctx && open_model && close_model && decode) ctx = open_model(model.c_str());
                if (!ctx) {
                    blog(LOG_ERROR, "LocalVocal: no se pudo abrir Whisper Tiny");
                    break;
                }
                if (!decode(ctx, pcm.data(), window, lang.c_str(), line, sizeof(line), &cancel)) line[0] = 0;
            }
            lock.lock();
            if (cancel || rev != revision) continue;
            lock.unlock();
            if (line[0] || showing) send_caption_to_source(name, line);
            showing = line[0];
        }
        if (ctx) close_model(ctx);
        if (lib) dlclose(lib);
    }
};
void update(void *data, obs_data_t *s) {
    auto &f = *static_cast<Caption *>(data);
    std::lock_guard<std::mutex> lock(f.mutex);
    f.target = obs_data_get_string(s,"subtitle_sources");
    f.language = obs_data_get_string(s,"whisper_language_select");
    ++f.revision;
    f.armed = !f.target.empty();
    f.hasSpeech = false;
    if (!f.armed) f.ready.notify_one();
    f.pending = false;
    f.pos = f.count = f.phase = 0;
    f.energy = f.sum = 0;
    if (f.armed && !f.thread.joinable()) {
        f.input.resize(window);
        f.queued.resize(window);
        f.thread = std::thread([&f]{f.run();});
    }
}
obs_audio_data *audio(void *data, obs_audio_data *in) {
    auto &f = *static_cast<Caption *>(data);
    if (!in || !in->data[0] || !f.armed) return in;
    auto out = obs_get_audio();
    if (!out) return in;
    const unsigned rate = audio_output_get_sample_rate(out);
    if (rate < 16000) return in;
    std::unique_lock<std::mutex> lock(f.mutex, std::try_to_lock);
    if (!lock || !f.armed) return in; // never wait in the mixer
    auto *a = reinterpret_cast<float *>(in->data[0]);
    auto *b = in->data[1] ? reinterpret_cast<float *>(in->data[1]) : a;
#ifdef OBS_RUST_CORE
    ObsRustLocalVocalState st{f.pos, f.phase, f.count, f.sum, f.energy};
    uint32_t offset = 0;
    while (offset < in->frames) {
        bool ready = false, silent_win = false;
        const uint32_t consumed = obs_rust_localvocal_downsample(
            a + offset, b + offset, in->frames - offset, rate,
            &st, f.input.data(), window, &ready, &silent_win);
        offset += consumed > 0 ? consumed : (in->frames - offset);
        if (ready) {
            f.silent = silent_win;
            if (!f.silent || f.hasSpeech) {
                f.input.swap(f.queued); // latest window replaces backlog
                f.pending = true;
                f.ready.notify_one();
            }
            f.hasSpeech = !f.silent;
        }
    }
    f.pos = st.pos;
    f.phase = st.phase;
    f.count = st.count;
    f.sum = st.sum;
    f.energy = st.energy;
#else
    for (unsigned i=0; i<in->frames; ++i) {
        f.sum += (a[i]+b[i])*.5f;
        ++f.count;
        f.phase += 16000;
        if (f.phase < rate) continue;
        f.phase -= rate;
        float v = f.sum / f.count;
        f.count = 0;
        f.sum = 0;
        f.input[f.pos++] = v;
        f.energy += v*v;
        if (f.pos == window) {
            f.silent = f.energy < window * 0.00001f;
            if (!f.silent || f.hasSpeech) {
                f.input.swap(f.queued); // latest window replaces backlog
                f.pending = true;
                f.ready.notify_one();
            }
            f.hasSpeech = !f.silent;
            f.pos = 0;
            f.energy = 0;
        }
    }
#endif
    return in;
}
}
void android_localvocal_register() {
    auto base = getenv("OBS_ANDROID_DATA_PATH");
    if (!base) return;
    model = std::string(base)+"/voice/tiny.bin";
    if (access(model.c_str(), R_OK)) return;
    obs_source_info i{};
    i.id = "transcription_filter_audio_filter";
    i.type = OBS_SOURCE_TYPE_FILTER;
    i.output_flags = OBS_SOURCE_AUDIO;
    i.get_name = [](void*) { return NTR("LocalVocal · Subtítulos locales (Whisper Tiny)", "LocalVocal · Legendas locais (Whisper Tiny)", "LocalVocal · Local Captions (Whisper Tiny)"); };
    i.create = [](obs_data_t *s, obs_source_t*) -> void* { auto *f = new Caption; update(f,s); return f; };
    i.destroy = [](void *f) { delete static_cast<Caption*>(f); };
    i.update = update;
    i.filter_audio = audio;
    i.get_defaults = [](obs_data_t *s){obs_data_set_default_string(s,"whisper_language_select","es");};
    i.get_properties = [](void*) {
        auto *p = obs_properties_create();
        auto *t = obs_properties_add_list(p,"subtitle_sources","Destino de texto",OBS_COMBO_TYPE_LIST,OBS_COMBO_FORMAT_STRING);
        obs_property_list_add_string(t,"Desactivado","");
        obs_enum_sources([](void *prop, obs_source_t *s){
            if (text_source(s)) obs_property_list_add_string(static_cast<obs_property_t*>(prop),obs_source_get_name(s),obs_source_get_name(s));
            return true;
        },t);
        auto *l = obs_properties_add_list(p,"whisper_language_select","Idioma",OBS_COMBO_TYPE_LIST,OBS_COMBO_FORMAT_STRING);
        obs_property_list_add_string(l,"Español","es");
        obs_property_list_add_string(l,"Português","pt");
        obs_property_list_add_string(l,"English","en");
        obs_property_list_add_string(l,"Automático","auto");
        return p;
    };
    obs_register_source(&i);
}

#ifdef OBS_ANDROID_EGM_TEST
std::string android_test_voice() {
    const char *home = getenv("OBS_ANDROID_FILES_PATH");
    if (!home || model.empty()) return {};
    auto *out = obs_get_audio();
    if (!out || audio_output_get_sample_rate(out) != 48000) return {};
    FILE *fp = fopen((std::string(home)+"/voice-test.pcm").c_str(),"rb");
    if (!fp) return {};
    std::vector<float> pcm(144000);
    auto n = fread(pcm.data(),sizeof(float),pcm.size(),fp);
    fclose(fp);
    if (n != pcm.size()) return {};
    auto *target = obs_source_create("text_ft2_source_v2","[Mobile voice test]",nullptr,nullptr);
    if (!target) return {};
    std::string line;
    {
        Caption worker;
        auto *s = obs_data_create();
        obs_data_set_string(s,"subtitle_sources",obs_source_get_name(target));
        obs_data_set_string(s,"whisper_language_select","en");
        update(&worker,s);
        obs_data_release(s);
        obs_audio_data in{};
        in.data[0] = reinterpret_cast<uint8_t*>(pcm.data());
        in.frames = (uint32_t)n;
        audio(&worker,&in);
        for (int i=0; i<150; ++i) {
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
            auto settings = obs_source_get_settings(target);
            line = obs_data_get_string(settings,"text");
            obs_data_release(settings);
            if (line.find("country")!=std::string::npos) break;
        }
    }
    obs_source_remove(target);
    obs_source_release(target);
    return line;
}
#endif
