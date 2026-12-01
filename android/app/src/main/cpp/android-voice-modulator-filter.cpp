// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-voice-modulator-filter.h"

#include <media-io/audio-io.h>
#include <obs-module.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <vector>

namespace {

constexpr uint32_t kMaxChannels = 8;
constexpr double kPitchSweepHz = 5.0;
constexpr double kMinimumDelaySeconds = 0.005;
constexpr double kMaximumDelaySeconds = 0.25;
constexpr double kPi = 3.14159265358979323846;

enum class VoiceMode : int { Pitch = 0, Robot = 1 };

struct VoiceModulator {
  std::mutex mutex;
  obs_source_t *context = nullptr;
  VoiceMode mode = VoiceMode::Pitch;
  double semitones = 0.0;
  double mix = 1.0;
  double carrierHz = 70.0;
  uint32_t sampleRate = 48000;
  size_t ringSize = 0;
  size_t writeIndex = 0;
  double pitchPhase = 0.0;
  double robotPhase = 0.0;
  std::array<std::vector<float>, kMaxChannels> ring;
};

uint32_t get_sample_rate() {
  const audio_t *audio = obs_get_audio();
  const audio_output_info *info =
      audio ? audio_output_get_info(audio) : nullptr;
  return info && info->samples_per_sec ? info->samples_per_sec : 48000;
}

size_t get_ring_size(uint32_t sampleRate) {
  return static_cast<size_t>(std::ceil(sampleRate * kMaximumDelaySeconds)) + 4;
}

void reset_delay_ring(VoiceModulator *modulator) {
  modulator->sampleRate = get_sample_rate();
  modulator->ringSize = get_ring_size(modulator->sampleRate);
  modulator->writeIndex = 0;
  for (auto &channel : modulator->ring)
    channel.assign(modulator->ringSize, 0.0f);
}

float read_delayed_sample(const std::vector<float> &ring, size_t writeIndex,
                          double delaySamples) {
  double readPosition = static_cast<double>(writeIndex) - delaySamples;
  if (readPosition < 0.0)
    readPosition += ring.size();
  const size_t first = static_cast<size_t>(readPosition);
  const size_t second = (first + 1) % ring.size();
  const float fraction = static_cast<float>(readPosition - first);
  return ring[first] + (ring[second] - ring[first]) * fraction;
}

void *voice_create(obs_data_t *, obs_source_t *source) {
  auto *modulator = new VoiceModulator();
  modulator->context = source;
  reset_delay_ring(modulator);
  return modulator;
}

void voice_destroy(void *data) { delete static_cast<VoiceModulator *>(data); }

void voice_update(void *data, obs_data_t *settings) {
  auto *modulator = static_cast<VoiceModulator *>(data);
  if (!modulator)
    return;
  std::lock_guard<std::mutex> lock(modulator->mutex);
  const int mode = static_cast<int>(
      std::clamp<int64_t>(obs_data_get_int(settings, "mode"), 0, 1));
  modulator->mode = static_cast<VoiceMode>(mode);
  modulator->semitones =
      std::clamp(obs_data_get_double(settings, "semitones"), -12.0, 12.0);
  modulator->mix = std::clamp(obs_data_get_double(settings, "mix"), 0.0, 1.0);
  modulator->carrierHz =
      std::clamp(obs_data_get_double(settings, "carrier_hz"), 20.0, 400.0);
}

obs_audio_data *voice_filter_audio(void *data, obs_audio_data *audio) {
  auto *modulator = static_cast<VoiceModulator *>(data);
  if (!modulator || !audio || !audio->frames)
    return audio;

  std::lock_guard<std::mutex> lock(modulator->mutex);
  if (!modulator->ringSize)
    return audio;

  obs_source_t *parent =
      modulator->context ? obs_filter_get_parent(modulator->context) : nullptr;
  const enum speaker_layout speakers =
      parent ? obs_source_get_speaker_layout(parent) : SPEAKERS_STEREO;
  const uint32_t channels =
      std::min<uint32_t>(get_audio_channels(speakers), kMaxChannels);
  if (!channels)
    return audio;

  const double mix = modulator->mix;
  const double sampleRate = modulator->sampleRate;
  const double delayMin = sampleRate * kMinimumDelaySeconds;
  const double pitchRatio = std::pow(2.0, modulator->semitones / 12.0);
  const double delayDepth =
      std::abs(1.0 - pitchRatio) / kPitchSweepHz * sampleRate;
  const bool pitchEnabled = modulator->mode == VoiceMode::Pitch &&
                            std::abs(modulator->semitones) > 0.01 && mix > 0.0;
  const bool robotEnabled = modulator->mode == VoiceMode::Robot && mix > 0.0;

  for (uint32_t frame = 0; frame < audio->frames; ++frame) {
    const double phaseA = modulator->pitchPhase;
    double phaseB = phaseA + 0.5;
    if (phaseB >= 1.0)
      phaseB -= 1.0;
    const double weightA = 0.5 - 0.5 * std::cos(2.0 * kPi * phaseA);
    const double weightB = 1.0 - weightA;

    double delayA = delayMin;
    double delayB = delayMin;
    if (modulator->semitones > 0.0) {
      delayA += delayDepth * (1.0 - phaseA);
      delayB += delayDepth * (1.0 - phaseB);
    } else {
      delayA += delayDepth * phaseA;
      delayB += delayDepth * phaseB;
    }

    const float robotCarrier =
        static_cast<float>(std::sin(modulator->robotPhase));
    for (uint32_t channel = 0; channel < channels; ++channel) {
      if (!audio->data[channel])
        continue;
      auto *samples = reinterpret_cast<float *>(audio->data[channel]);
      const float dry = samples[frame];
      modulator->ring[channel][modulator->writeIndex] = dry;

      if (pitchEnabled) {
        const float headA = read_delayed_sample(modulator->ring[channel],
                                                modulator->writeIndex, delayA);
        const float headB = read_delayed_sample(modulator->ring[channel],
                                                modulator->writeIndex, delayB);
        const float shifted =
            static_cast<float>(headA * weightA + headB * weightB);
        samples[frame] = static_cast<float>(dry + (shifted - dry) * mix);
      } else if (robotEnabled) {
        const float ringModulated = dry * robotCarrier;
        samples[frame] = static_cast<float>(dry + (ringModulated - dry) * mix);
      }
    }

    modulator->writeIndex = (modulator->writeIndex + 1) % modulator->ringSize;
    modulator->pitchPhase += kPitchSweepHz / sampleRate;
    if (modulator->pitchPhase >= 1.0)
      modulator->pitchPhase -= 1.0;
    modulator->robotPhase += 2.0 * kPi * modulator->carrierHz / sampleRate;
    if (modulator->robotPhase >= 2.0 * kPi)
      modulator->robotPhase -= 2.0 * kPi;
  }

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

const char *voice_name(void *) { return "Modulador de voz"; }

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
