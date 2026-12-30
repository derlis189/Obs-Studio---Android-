// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-voice-modulator-filter.h"
#include "android-native-i18n.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif

#include <media-io/audio-io.h>
#include <obs-module.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <vector>

namespace {

constexpr uint32_t kMaxChannels = 8;
constexpr double kPitchSweepHz = 5.0;
constexpr double kMinimumDelaySeconds = 0.005;
constexpr double kMaximumDelaySeconds = 0.25;
constexpr double kPi = 3.14159265358979323846;

enum class VoiceMode : int { Pitch = 0, Robot = 1 };

uint32_t next_pow2(uint32_t v) {
  uint32_t p = 1;
  while (p < v && p < (1u << 20))
    p <<= 1;
  return p;
}

struct VoiceModulator {
  obs_source_t *context = nullptr;
  // Lock-free atomic parameters written by UI thread, read by RT audio thread
  std::atomic<int> mode{static_cast<int>(VoiceMode::Pitch)};
  std::atomic<float> semitones{0.0f};
  std::atomic<float> mix{1.0f};
  std::atomic<float> carrierHz{70.0f};
  std::atomic<float> pitchRatio{1.0f};

  // Audio-thread-only DSP state (zero lock contention)
  uint32_t sampleRate = 48000;
  uint32_t ringSize = 0; // power of 2 (16384 at 48 kHz)
  uint32_t allocatedChannels = 0;
  uint32_t writeIndex = 0;
  float pitchPhase = 0.0f;
  float pitchRe = 1.0f;
  float pitchIm = 0.0f;
  float robotRe = 1.0f;
  float robotIm = 0.0f;
  std::array<std::vector<float>, kMaxChannels> ring;
};

uint32_t get_sample_rate() {
  const audio_t *audio = obs_get_audio();
  const audio_output_info *info =
      audio ? audio_output_get_info(audio) : nullptr;
  return info && info->samples_per_sec ? info->samples_per_sec : 48000;
}

void ensure_ring_channels(VoiceModulator *m, uint32_t channels) {
  const uint32_t sr = get_sample_rate();
  const uint32_t needSize =
      next_pow2(static_cast<uint32_t>(std::ceil(sr * kMaximumDelaySeconds)) + 4);
  if (m->sampleRate != sr || m->ringSize != needSize) {
    m->sampleRate = sr;
    m->ringSize = needSize;
    m->writeIndex = 0;
    m->allocatedChannels = 0;
    for (auto &ch : m->ring)
      ch.clear();
  }
  const uint32_t clamped = std::min<uint32_t>(channels, kMaxChannels);
  if (clamped > m->allocatedChannels) {
    for (uint32_t c = m->allocatedChannels; c < clamped; ++c) {
      m->ring[c].assign(m->ringSize, 0.0f);
    }
    m->allocatedChannels = clamped;
  }
}

void *voice_create(obs_data_t *, obs_source_t *source) {
  auto *modulator = new VoiceModulator();
  modulator->context = source;
  modulator->sampleRate = get_sample_rate();
  modulator->ringSize = next_pow2(
      static_cast<uint32_t>(std::ceil(modulator->sampleRate * kMaximumDelaySeconds)) + 4);
  return modulator;
}

void voice_destroy(void *data) { delete static_cast<VoiceModulator *>(data); }

void voice_update(void *data, obs_data_t *settings) {
  auto *modulator = static_cast<VoiceModulator *>(data);
  if (!modulator)
    return;
  const int mode = static_cast<int>(
      std::clamp<int64_t>(obs_data_get_int(settings, "mode"), 0, 1));
  const float semi = static_cast<float>(
      std::clamp(obs_data_get_double(settings, "semitones"), -12.0, 12.0));
  const float mix = static_cast<float>(
      std::clamp(obs_data_get_double(settings, "mix"), 0.0, 1.0));
  const float carrier = static_cast<float>(
      std::clamp(obs_data_get_double(settings, "carrier_hz"), 20.0, 400.0));
  modulator->mode.store(mode, std::memory_order_relaxed);
  modulator->semitones.store(semi, std::memory_order_relaxed);
  modulator->pitchRatio.store(static_cast<float>(std::pow(2.0, semi / 12.0)),
                              std::memory_order_relaxed);
  modulator->mix.store(mix, std::memory_order_relaxed);
  modulator->carrierHz.store(carrier, std::memory_order_relaxed);
}

obs_audio_data *voice_filter_audio(void *data, obs_audio_data *audio) {
  auto *modulator = static_cast<VoiceModulator *>(data);
  if (!modulator || !audio || !audio->frames)
    return audio;

  const int mode = modulator->mode.load(std::memory_order_relaxed);
  const float mix = modulator->mix.load(std::memory_order_relaxed);
  const float semitones = modulator->semitones.load(std::memory_order_relaxed);
  const bool pitchEnabled =
      mode == static_cast<int>(VoiceMode::Pitch) && std::fabs(semitones) > 0.01f && mix > 0.0f;
  const bool robotEnabled =
      mode == static_cast<int>(VoiceMode::Robot) && mix > 0.0f;
  // Instant 0%-CPU bypass when neither effect is active
  if (!pitchEnabled && !robotEnabled)
    return audio;

  obs_source_t *parent =
      modulator->context ? obs_filter_get_parent(modulator->context) : nullptr;
  const enum speaker_layout speakers =
      parent ? obs_source_get_speaker_layout(parent) : SPEAKERS_STEREO;
  const uint32_t channels =
      std::min<uint32_t>(get_audio_channels(speakers), kMaxChannels);
  if (!channels)
    return audio;

  // Only allocate delay ring for active channels when Pitch mode is used (saves 75-100% RAM)
  if (pitchEnabled) {
    ensure_ring_channels(modulator, channels);
  } else if (modulator->sampleRate == 0) {
    modulator->sampleRate = get_sample_rate();
  }

  const float sampleRate = static_cast<float>(modulator->sampleRate);
  const float delayMin = sampleRate * static_cast<float>(kMinimumDelaySeconds);
  const float pitchRatio = modulator->pitchRatio.load(std::memory_order_relaxed);
  const float delayDepth =
      std::fabs(1.0f - pitchRatio) / static_cast<float>(kPitchSweepHz) * sampleRate;
  const float carrierHz = modulator->carrierHz.load(std::memory_order_relaxed);

  const double pitchAngle = 2.0 * kPi * kPitchSweepHz / double(sampleRate);
  const float pitchStepRe = static_cast<float>(std::cos(pitchAngle));
  const float pitchStepIm = static_cast<float>(std::sin(pitchAngle));
  const double robotAngle = 2.0 * kPi * double(carrierHz) / double(sampleRate);
  const float robotStepRe = static_cast<float>(std::cos(robotAngle));
  const float robotStepIm = static_cast<float>(std::sin(robotAngle));

  float *planes[kMaxChannels]{};
  float *ringPtrs[kMaxChannels]{};
  for (uint32_t ch = 0; ch < channels; ++ch) {
    planes[ch] = reinterpret_cast<float *>(audio->data[ch]);
    ringPtrs[ch] = (pitchEnabled && ch < modulator->allocatedChannels)
                       ? modulator->ring[ch].data()
                       : nullptr;
  }

#ifdef OBS_RUST_CORE
  ObsRustVoiceState st{
      modulator->writeIndex, modulator->pitchPhase, modulator->pitchRe,
      modulator->pitchIm,    modulator->robotRe,    modulator->robotIm,
  };
  obs_rust_voice_mod_process(
      ringPtrs, modulator->ringSize ? (modulator->ringSize - 1) : 0, &st,
      planes, channels, audio->frames, mode, mix, semitones, delayMin,
      delayDepth, static_cast<float>(kPitchSweepHz) / sampleRate, pitchStepRe,
      pitchStepIm, robotStepRe, robotStepIm);
  modulator->writeIndex = st.write_idx;
  modulator->pitchPhase = st.pitch_phase;
  modulator->pitchRe = st.pitch_re;
  modulator->pitchIm = st.pitch_im;
  modulator->robotRe = st.robot_re;
  modulator->robotIm = st.robot_im;
#else
  const uint32_t mask = modulator->ringSize ? (modulator->ringSize - 1) : 0;
  for (uint32_t frame = 0; frame < audio->frames; ++frame) {
    const float phaseA = modulator->pitchPhase;
    float phaseB = phaseA + 0.5f;
    if (phaseB >= 1.0f) phaseB -= 1.0f;
    const float weightA = 0.5f - 0.5f * modulator->pitchRe;
    const float weightB = 1.0f - weightA;
    const float delayA = delayMin + delayDepth * (semitones > 0.0f ? (1.0f - phaseA) : phaseA);
    const float delayB = delayMin + delayDepth * (semitones > 0.0f ? (1.0f - phaseB) : phaseB);
    const float carrier = modulator->robotIm;
    for (uint32_t ch = 0; ch < channels; ++ch) {
      if (!planes[ch]) continue;
      const float dry = planes[ch][frame];
      if (pitchEnabled && ringPtrs[ch]) {
        ringPtrs[ch][modulator->writeIndex] = dry;
        auto rd = [&](float d) {
          uint32_t di = static_cast<uint32_t>(d);
          float frac = d - float(di);
          uint32_t hi = (modulator->writeIndex - di) & mask;
          uint32_t lo = (hi - 1) & mask;
          return ringPtrs[ch][hi] + (ringPtrs[ch][lo] - ringPtrs[ch][hi]) * frac;
        };
        const float shifted = rd(delayA) * weightA + rd(delayB) * weightB;
        planes[ch][frame] = dry + (shifted - dry) * mix;
      } else if (robotEnabled) {
        planes[ch][frame] = dry + (dry * carrier - dry) * mix;
      }
    }
    if (pitchEnabled) {
      modulator->writeIndex = (modulator->writeIndex + 1) & mask;
      modulator->pitchPhase += static_cast<float>(kPitchSweepHz) / sampleRate;
      if (modulator->pitchPhase >= 1.0f) modulator->pitchPhase -= 1.0f;
      float nr = modulator->pitchRe * pitchStepRe - modulator->pitchIm * pitchStepIm;
      float ni = modulator->pitchRe * pitchStepIm + modulator->pitchIm * pitchStepRe;
      modulator->pitchRe = nr;
      modulator->pitchIm = ni;
    } else {
      float nr = modulator->robotRe * robotStepRe - modulator->robotIm * robotStepIm;
      float ni = modulator->robotRe * robotStepIm + modulator->robotIm * robotStepRe;
      modulator->robotRe = nr;
      modulator->robotIm = ni;
    }
  }
#endif
  return audio;
}

void voice_defaults(obs_data_t *settings) {
  obs_data_set_default_int(settings, "mode",
                           static_cast<int>(VoiceMode::Pitch));
  obs_data_set_default_double(settings, "semitones", 0.0);
  obs_data_set_default_double(settings, "mix", 1.0);
  obs_data_set_default_double(settings, "carrier_hz", 70.0);
}

obs_properties_t *voice_properties(void *) {
  obs_properties_t *props = obs_properties_create();
  obs_property_t *mode = obs_properties_add_list(
      props, "mode", "Modo", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
  obs_property_list_add_int(mode, "Cambio de tono",
                            static_cast<int>(VoiceMode::Pitch));
  obs_property_list_add_int(mode, "Robot", static_cast<int>(VoiceMode::Robot));
  obs_properties_add_float_slider(props, "semitones", "Tono (semitonos)", -12.0,
                                  12.0, 0.1);
  obs_properties_add_float_slider(props, "mix", "Mezcla", 0.0, 1.0, 0.01);
  obs_properties_add_float_slider(
      props, "carrier_hz", "Frecuencia del robot (Hz)", 20.0, 400.0, 1.0);
  return props;
}

const char *voice_name(void *) { return NTR("Modulador de voz", "Modulador de voz", "Voice Modulator"); }

} // namespace

void android_voice_modulator_register() {
  static bool registered = false;
  if (registered)
    return;
  registered = true;

  obs_source_info info{};
  info.id = "android_voice_modulator_filter";
  info.type = OBS_SOURCE_TYPE_FILTER;
  info.output_flags = OBS_SOURCE_AUDIO;
  info.get_name = voice_name;
  info.create = voice_create;
  info.destroy = voice_destroy;
  info.update = voice_update;
  info.get_defaults = voice_defaults;
  info.get_properties = voice_properties;
  info.filter_audio = voice_filter_audio;
  obs_register_source(&info);
}
