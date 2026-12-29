// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-vst2-filter.h"
#include "android-audio-simd.h"

#include <media-io/audio-io.h>
#include <obs-module.h>
#include <util/platform.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <string>
#include <vector>

#include <aeffectx.h>

namespace {

constexpr size_t kVstBlockSize = 512;
constexpr size_t kMaxVstChannels = 8;
constexpr int kMaxShownParameters = 64;
constexpr size_t kMaxChunkBytes = 4 * 1024 * 1024;
constexpr const char *kPluginPath = "plugin_path";
constexpr const char *kParameterPrefix = "vst_parameter_";

using VstPluginMain = AEffect *(*)(audioMasterCallback);

struct AndroidVst2Filter {
  std::recursive_mutex mutex;
  obs_source_t *context = nullptr;
  void *library = nullptr;
  AEffect *effect = nullptr;
  std::string path;
  std::string requestedPath;
  std::string status = "Selecciona un plugin VST2 Android ARM64 (.so).";
  std::array<std::array<float, kVstBlockSize>, kMaxVstChannels> input{};
  std::array<std::array<float, kVstBlockSize>, kMaxVstChannels> output{};
  std::array<float *, kMaxVstChannels> inputPointers{};
  std::array<float *, kMaxVstChannels> outputPointers{};
  std::array<char, 128> effectName{};
  bool active = false;
};

int sample_rate() {
  const audio_t *audio = obs_get_audio();
  const audio_output_info *info =
      audio ? audio_output_get_info(audio) : nullptr;
  return info && info->samples_per_sec ? static_cast<int>(info->samples_per_sec)
                                       : 48000;
}

intptr_t vst_host_callback(AEffect *effect, int32_t opcode, int32_t index,
                           intptr_t value, void *ptr, float opt) {
  UNUSED_PARAMETER(effect);
  UNUSED_PARAMETER(index);
  UNUSED_PARAMETER(value);
  UNUSED_PARAMETER(opt);

  switch (opcode) {
  case audioMasterVersion:
    return 2400;
  case audioMasterGetCurrentProcessLevel:
    return 1; // real-time audio thread
  case audioMasterWillReplaceOrAccumulate:
    return 1;
  case audioMasterGetSampleRate:
    return sample_rate();
  case audioMasterGetBlockSize:
    return static_cast<intptr_t>(kVstBlockSize);
  case audioMasterGetVendorString:
    if (ptr) {
      std::strncpy(static_cast<char *>(ptr), "OBS Android", 64);
      return 1;
    }
    return 0;
  case audioMasterGetProductString:
    if (ptr) {
      std::strncpy(static_cast<char *>(ptr), "OBS Studio Android", 64);
      return 1;
    }
    return 0;
  case audioMasterGetVendorVersion:
    return 1;
  case audioMasterCanDo:
    return 0;
  default:
    return 0;
  }
}

void close_plugin(AndroidVst2Filter *filter) {
  if (filter->effect) {
    if (filter->active) {
      filter->effect->dispatcher(filter->effect, effMainsChanged, 0, 0, nullptr,
                                 0.0f);
      filter->active = false;
    }
    filter->effect->dispatcher(filter->effect, effClose, 0, 0, nullptr, 0.0f);
    filter->effect = nullptr;
  }
  if (filter->library) {
    dlclose(filter->library);
    filter->library = nullptr;
  }
  filter->path.clear();
  filter->effectName.fill('\0');
}

bool open_plugin(AndroidVst2Filter *filter, const std::string &path) {
  if (path.empty())
    return false;

  filter->library = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
  if (!filter->library) {
    const char *error = dlerror();
    filter->status = std::string("No se pudo cargar el plugin: ") +
                     (error ? error : "error del enlazador Android");
    blog(LOG_WARNING, "VST2 Android: '%s': %s", path.c_str(),
         filter->status.c_str());
    return false;
  }

  VstPluginMain entry =
      reinterpret_cast<VstPluginMain>(dlsym(filter->library, "VSTPluginMain"));
  if (!entry)
    entry = reinterpret_cast<VstPluginMain>(
        dlsym(filter->library, "VstPluginMain()"));
  if (!entry)
    entry = reinterpret_cast<VstPluginMain>(dlsym(filter->library, "main"));
  if (!entry) {
    filter->status =
        "El archivo no exporta VSTPluginMain; no es un plugin VST2.";
    blog(LOG_WARNING, "VST2 Android: '%s': %s", path.c_str(),
         filter->status.c_str());
    close_plugin(filter);
    return false;
  }

  AEffect *effect = entry(vst_host_callback);
  if (!effect || effect->magic != kEffectMagic || !effect->dispatcher ||
      !effect->process) {
    filter->status = "El archivo no se reconoce como un efecto VST2 válido.";
    blog(LOG_WARNING, "VST2 Android: '%s': %s", path.c_str(),
         filter->status.c_str());
    if (effect && effect->dispatcher)
      effect->dispatcher(effect, effClose, 0, 0, nullptr, 0.0f);
    close_plugin(filter);
    return false;
  }
  if (effect->flags & effFlagsIsSynth || effect->numInputs < 1 ||
      effect->numInputs > kMaxVstChannels || effect->numOutputs < 1 ||
      effect->numOutputs > kMaxVstChannels || effect->numParams < 0) {
    filter->status =
        "El plugin no es un efecto compatible con este filtro de audio.";
    blog(LOG_WARNING, "VST2 Android: '%s': %s", path.c_str(),
         filter->status.c_str());
    effect->dispatcher(effect, effClose, 0, 0, nullptr, 0.0f);
    close_plugin(filter);
    return false;
  }

  effect->user = filter;
  filter->effect = effect;
  filter->path = path;
  effect->dispatcher(effect, effOpen, 0, 0, nullptr, 0.0f);
  effect->dispatcher(effect, effSetSampleRate, 0, 0, nullptr,
                     static_cast<float>(sample_rate()));
  effect->dispatcher(effect, effSetBlockSize, 0,
                     static_cast<intptr_t>(kVstBlockSize), nullptr, 0.0f);
  effect->dispatcher(effect, effMainsChanged, 0, 1, nullptr, 0.0f);
  filter->active = true;
  effect->dispatcher(effect, effGetEffectName, 0, 0, filter->effectName.data(),
                     0.0f);
  filter->status = std::string("Plugin cargado: ") + filter->effectName.data();

  blog(LOG_INFO, "VST2 Android: cargado '%s' desde %s",
       filter->effectName.data(), path.c_str());
  return true;
}

std::string encode_hex(const uint8_t *data, size_t size) {
  static constexpr char digits[] = "0123456789abcdef";
  std::string result(size * 2, '\0');
  for (size_t index = 0; index < size; ++index) {
    result[index * 2] = digits[data[index] >> 4];
    result[index * 2 + 1] = digits[data[index] & 0x0f];
  }
  return result;
}

bool decode_hex(const char *text, std::vector<uint8_t> &data) {
  if (!text)
    return false;
  const size_t length = std::strlen(text);
  if ((length % 2) != 0 || length / 2 > kMaxChunkBytes)
    return false;
  auto digit = [](char value) -> int {
    if (value >= '0' && value <= '9')
      return value - '0';
    if (value >= 'a' && value <= 'f')
      return value - 'a' + 10;
    if (value >= 'A' && value <= 'F')
      return value - 'A' + 10;
    return -1;
  };
  data.resize(length / 2);
  for (size_t index = 0; index < data.size(); ++index) {
    const int high = digit(text[index * 2]);
    const int low = digit(text[index * 2 + 1]);
    if (high < 0 || low < 0) {
      data.clear();
      return false;
    }
    data[index] = static_cast<uint8_t>((high << 4) | low);
  }
  return !data.empty();
}

void restore_chunk(AndroidVst2Filter *filter, obs_data_t *settings) {
  if (!filter->effect || !(filter->effect->flags & effFlagsProgramChunks) ||
      filter->path != obs_data_get_string(settings, "chunk_plugin_path"))
    return;
  std::vector<uint8_t> chunk;
  if (!decode_hex(obs_data_get_string(settings, "chunk_data"), chunk))
    return;
  filter->effect->dispatcher(filter->effect, effSetChunk, 1,
                             static_cast<intptr_t>(chunk.size()), chunk.data(),
                             0.0f);
}

void apply_parameters(AndroidVst2Filter *filter, obs_data_t *settings,
                      bool onlyUserValues) {
  if (!filter->effect || !filter->effect->setParameter)
    return;
  const int count =
      std::min<int>(filter->effect->numParams, kMaxShownParameters);
  for (int index = 0; index < count; ++index) {
    const std::string key =
        std::string(kParameterPrefix) + std::to_string(index);
    if (onlyUserValues && !obs_data_has_user_value(settings, key.c_str()))
      continue;
    const double value =
        std::clamp(obs_data_get_double(settings, key.c_str()), 0.0, 1.0);
    filter->effect->setParameter(filter->effect, index,
                                 static_cast<float>(value));
  }
}

void vst_update(void *data, obs_data_t *settings);

void *vst_create(obs_data_t *settings, obs_source_t *source) {
  auto *filter = new AndroidVst2Filter();
  filter->context = source;
  vst_update(filter, settings);
  return filter;
}

void vst_destroy(void *data) {
  auto *filter = static_cast<AndroidVst2Filter *>(data);
  if (!filter)
    return;
  {
    std::lock_guard<std::recursive_mutex> lock(filter->mutex);
    close_plugin(filter);
  }
  delete filter;
}

void vst_update(void *data, obs_data_t *settings) {
  auto *filter = static_cast<AndroidVst2Filter *>(data);
  if (!filter)
    return;
  const char *selectedPath = obs_data_get_string(settings, kPluginPath);
  std::lock_guard<std::recursive_mutex> lock(filter->mutex);
  if (filter->requestedPath != selectedPath) {
    close_plugin(filter);
    filter->requestedPath = selectedPath ? selectedPath : "";
    filter->status = "Selecciona un plugin VST2 Android ARM64 (.so).";
    if (!filter->requestedPath.empty() &&
        open_plugin(filter, filter->requestedPath))
      restore_chunk(filter, settings);
  }
  apply_parameters(filter, settings, true);
}

void vst_save(void *data, obs_data_t *settings) {
  auto *filter = static_cast<AndroidVst2Filter *>(data);
  if (!filter)
    return;
  std::lock_guard<std::recursive_mutex> lock(filter->mutex);
  if (!filter->effect)
    return;
  obs_data_set_string(settings, "chunk_plugin_path", filter->path.c_str());
  if (filter->effect->flags & effFlagsProgramChunks) {
    void *chunk = nullptr;
    const intptr_t size = filter->effect->dispatcher(
        filter->effect, effGetChunk, 1, 0, &chunk, 0.0f);
    if (chunk && size > 0 && static_cast<size_t>(size) <= kMaxChunkBytes)
      obs_data_set_string(settings, "chunk_data",
                          encode_hex(static_cast<const uint8_t *>(chunk),
                                     static_cast<size_t>(size))
                              .c_str());
  } else if (filter->effect->getParameter) {
    const int count =
        std::min<int>(filter->effect->numParams, kMaxShownParameters);
    for (int index = 0; index < count; ++index) {
      const std::string key =
          std::string(kParameterPrefix) + std::to_string(index);
      obs_data_set_double(settings, key.c_str(),
                          filter->effect->getParameter(filter->effect, index));
    }
  }
}

obs_audio_data *vst_filter_audio(void *data, obs_audio_data *audio) {
  auto *filter = static_cast<AndroidVst2Filter *>(data);
  if (!filter || !audio || !audio->frames)
    return audio;
  // Never stall the real-time audio mixing thread while a VST2 .so is loading/updating.
  std::unique_lock<std::recursive_mutex> lock(filter->mutex, std::try_to_lock);
  if (!lock.owns_lock())
    return audio;
  AEffect *effect = filter->effect;
  if (!effect || !filter->active || !effect->process)
    return audio;

  obs_source_t *parent =
      filter->context ? obs_filter_get_parent(filter->context) : nullptr;
  const enum speaker_layout speakers =
      parent ? obs_source_get_speaker_layout(parent) : SPEAKERS_STEREO;
  const uint32_t channels =
      std::min<uint32_t>(get_audio_channels(speakers), kMaxVstChannels);
  if (!channels)
    return audio;
  const uint32_t inputChannels = static_cast<uint32_t>(effect->numInputs);
  const uint32_t outputChannels = static_cast<uint32_t>(effect->numOutputs);
  for (size_t channel = 0; channel < kMaxVstChannels; ++channel) {
    filter->inputPointers[channel] = filter->input[channel].data();
    filter->outputPointers[channel] = filter->output[channel].data();
  }

  uint32_t offset = 0;
  while (offset < audio->frames) {
    const uint32_t frames = std::min<uint32_t>(
        static_cast<uint32_t>(kVstBlockSize), audio->frames - offset);
    for (uint32_t channel = 0; channel < inputChannels; ++channel) {
      float *input = filter->input[channel].data();
      if (inputChannels == 1 && channel == 0 && channels > 1 &&
          audio->data[0] && audio->data[1]) {
        const float *left =
            reinterpret_cast<const float *>(audio->data[0]) + offset;
        const float *right =
            reinterpret_cast<const float *>(audio->data[1]) + offset;
        android_mix_mono(input, left, right, frames);
      } else if (channel < channels && audio->data[channel]) {
        const float *source =
            reinterpret_cast<const float *>(audio->data[channel]) + offset;
        std::memcpy(input, source, frames * sizeof(float));
      } else {
        std::fill_n(input, frames, 0.0f);
      }
    }
    for (uint32_t channel = 0; channel < outputChannels; ++channel)
      std::fill_n(filter->output[channel].data(), frames, 0.0f);

    if ((effect->flags & effFlagsCanReplacing) && effect->processReplacing)
      effect->processReplacing(effect, filter->inputPointers.data(),
                               filter->outputPointers.data(),
                               static_cast<int>(frames));
    else
      effect->process(effect, filter->inputPointers.data(),
                      filter->outputPointers.data(), static_cast<int>(frames));

    for (uint32_t channel = 0; channel < channels; ++channel) {
      if (!audio->data[channel])
        continue;
      float *destination =
          reinterpret_cast<float *>(audio->data[channel]) + offset;
      const uint32_t outputChannel = outputChannels == 1 ? 0 : channel;
      if (outputChannel < outputChannels)
        std::memcpy(destination, filter->output[outputChannel].data(),
                    frames * sizeof(float));
    }
    offset += frames;
  }
  return audio;
}

void vst_defaults(obs_data_t *settings) {
  obs_data_set_default_string(settings, kPluginPath, "");
  for (int index = 0; index < kMaxShownParameters; ++index) {
    const std::string key =
        std::string(kParameterPrefix) + std::to_string(index);
    obs_data_set_default_double(settings, key.c_str(), 0.5);
  }
}

obs_properties_t *vst_properties(void *data) {
  auto *filter = static_cast<AndroidVst2Filter *>(data);
  obs_properties_t *props = obs_properties_create();
  obs_properties_add_path(props, kPluginPath, "Plugin VST2 Android ARM64 (.so)",
                          OBS_PATH_FILE, "Librerias VST2 Android ARM64 (*.so)",
                          nullptr);

  if (!filter)
    return props;
  std::lock_guard<std::recursive_mutex> lock(filter->mutex);
  obs_properties_add_text(props, "vst_status", filter->status.c_str(),
                          OBS_TEXT_INFO);
  if (!filter->effect || !filter->effect->getParameter)
    return props;

  const int count =
      std::min<int>(filter->effect->numParams, kMaxShownParameters);
  for (int index = 0; index < count; ++index) {
    std::array<char, 64> name{};
    std::array<char, 64> label{};
    filter->effect->dispatcher(filter->effect, effGetParamName, index, 0,
                               name.data(), 0.0f);
    filter->effect->dispatcher(filter->effect, effGetParamLabel, index, 0,
                               label.data(), 0.0f);
    if (!name[0])
      std::snprintf(name.data(), name.size(), "Parametro %d", index + 1);
    std::string description = name.data();
    if (label[0])
      description += " (" + std::string(label.data()) + ")";
    const std::string key =
        std::string(kParameterPrefix) + std::to_string(index);
    obs_properties_add_float_slider(props, key.c_str(), description.c_str(),
                                    0.0, 1.0, 0.001);
  }
  if (filter->effect->numParams > kMaxShownParameters) {
    obs_properties_add_text(
        props, "vst_parameter_limit",
        "Solo se muestran los primeros 64 parametros del plugin.",
        OBS_TEXT_INFO);
  }
  return props;
}

const char *vst_name(void *) { return "VST 2 (Android ARM64)"; }

} // namespace

void android_vst2_register() {
  static std::atomic<bool> registered{false};
  if (registered.exchange(true))
    return;

  obs_source_info info{};
  info.id = "vst_filter";
  info.type = OBS_SOURCE_TYPE_FILTER;
  info.output_flags = OBS_SOURCE_AUDIO;
  info.get_name = vst_name;
  info.create = vst_create;
  info.destroy = vst_destroy;
  info.update = vst_update;
  info.save = vst_save;
  info.get_defaults = vst_defaults;
  info.get_properties = vst_properties;
  info.filter_audio = vst_filter_audio;
  obs_register_source(&info);
}
