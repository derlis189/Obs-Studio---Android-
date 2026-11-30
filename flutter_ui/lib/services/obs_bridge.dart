// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';
import 'package:flutter/services.dart';

class ObsSourceItem {
  final int id;
  final String name;
  final bool visible;

  const ObsSourceItem({
    required this.id,
    required this.name,
    required this.visible,
  });

  factory ObsSourceItem.fromJson(Map<String, dynamic> j) => ObsSourceItem(
        id: (j['id'] as num?)?.toInt() ?? -1,
        name: (j['name'] as String?) ?? '',
        visible: (j['visible'] as bool?) ?? true,
      );
}

class ObsAudioChannel {
  final String name;
  final double volume;
  final bool muted;

  const ObsAudioChannel({
    required this.name,
    required this.volume,
    required this.muted,
  });

  factory ObsAudioChannel.fromJson(Map<String, dynamic> j) => ObsAudioChannel(
        name: (j['name'] as String?) ?? '',
        volume: ((j['volume'] as num?)?.toDouble() ?? 1.0).clamp(0.0, 1.0),
        muted: (j['muted'] as bool?) ?? false,
      );
}

class ObsStudioState {
  final bool connected;
  final bool streaming;
  final bool recording;
  final bool studioMode;
  final bool reconnecting;
  final double fps;
  final double renderMs;
  final double cpu;
  final double tempC;
  final String activeScene;
  final String previewScene;
  final List<String> scenes;
  final List<ObsSourceItem> sources;
  final List<ObsAudioChannel> audio;

  const ObsStudioState({
    this.connected = false,
    this.streaming = false,
    this.recording = false,
    this.studioMode = false,
    this.reconnecting = false,
    this.fps = 0.0,
    this.renderMs = 0.0,
    this.cpu = 0.0,
    this.tempC = 0.0,
    this.activeScene = '',
    this.previewScene = '',
    this.scenes = const [],
    this.sources = const [],
    this.audio = const [],
  });

  factory ObsStudioState.fromJson(Map<String, dynamic> j) {
    final health = (j['health'] is Map<String, dynamic>)
        ? j['health'] as Map<String, dynamic>
        : const <String, dynamic>{};
    final scenesRaw = (j['scenes'] as List<dynamic>?) ?? const [];
    final sourcesRaw = (j['sources'] as List<dynamic>?) ?? const [];
    final audioRaw = (j['audio'] as List<dynamic>?) ?? const [];

    return ObsStudioState(
      connected: true,
      streaming: (j['streaming'] as bool?) ?? false,
      recording: (j['recording'] as bool?) ?? false,
      studioMode: (j['studioMode'] as bool?) ?? false,
      reconnecting: (j['reconnecting'] as bool?) ?? false,
      fps: (j['fps'] as num?)?.toDouble() ?? 0.0,
      renderMs: (j['render_ms'] as num?)?.toDouble() ?? 0.0,
      cpu: (j['cpu'] as num?)?.toDouble() ?? 0.0,
      tempC: (health['temp_c'] as num?)?.toDouble() ?? 0.0,
      activeScene: (j['activeScene'] as String?) ??
          (j['currentScene'] as String?) ??
          (j['programScene'] as String?) ??
          '',
      previewScene: (j['previewScene'] as String?) ?? '',
      scenes: scenesRaw.map((e) => e.toString()).toList(),
      sources: sourcesRaw
          .whereType<Map<String, dynamic>>()
          .map(ObsSourceItem.fromJson)
          .toList(),
      audio: audioRaw
          .whereType<Map<String, dynamic>>()
          .map(ObsAudioChannel.fromJson)
          .toList(),
    );
  }
}

/// Platform-agnostic bridge for Android (JNI -> libobs) and iOS (VideoToolbox/Metal -> libobs).
class ObsBridge {
  static const MethodChannel _channel = MethodChannel('org.obsandroid.port/studio');

  Future<ObsStudioState> getState() async {
    try {
      final raw = await _channel.invokeMethod<String>('getState');
      if (raw == null || raw.isEmpty) {
        return const ObsStudioState(connected: false);
      }
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) {
        return ObsStudioState.fromJson(decoded);
      }
    } catch (_) {}
    return const ObsStudioState(connected: false);
  }

  Future<bool> executeAction(Map<String, dynamic> action) async {
    try {
      final raw = await _channel.invokeMethod<String>(
        'executeAction',
        {'json': jsonEncode(action)},
      );
      if (raw == null || raw.isEmpty) return false;
      final decoded = jsonDecode(raw);
      return decoded is Map<String, dynamic> && decoded['ok'] == true;
    } catch (_) {
      return false;
    }
  }

  Future<int?> attachPreview({int width = 1280, int height = 720}) async {
    try {
      final id = await _channel.invokeMethod<int>('attachPreview', {
        'width': width,
        'height': height,
      });
      return id;
    } catch (_) {
      return null;
    }
  }

  Future<void> detachPreview() async {
    try {
      await _channel.invokeMethod<void>('detachPreview');
    } catch (_) {}
  }

  Future<void> triggerVtuberGesture(String gestureId, {int durationMs = 4500}) async {
    try {
      await _channel.invokeMethod<void>('triggerVtuberGesture', {
        'id': gestureId,
        'durationMs': durationMs,
      });
    } catch (_) {}
  }

  Future<void> setVtuberExpression(String key, bool active) async {
    try {
      await _channel.invokeMethod<void>('setVtuberExpression', {
        'key': key,
        'active': active,
      });
    } catch (_) {}
  }

  Future<void> setVtuberFraming(String framing) async {
    try {
      await _channel.invokeMethod<void>('setVtuberFraming', {
        'framing': framing,
      });
    } catch (_) {}
  }

  Future<void> switchToQt() async {
    try {
      await _channel.invokeMethod<void>('switchToQt');
    } catch (_) {}
  }

  Future<String> getDefaultUiMode() async {
    try {
      final mode = await _channel.invokeMethod<String>('getDefaultUiMode');
      if (mode == 'qt' || mode == 'flutter') return mode!;
    } catch (_) {}
    return 'flutter';
  }

  Future<void> setDefaultUiMode(String mode) async {
    try {
      await _channel.invokeMethod<void>('setDefaultUiMode', {'mode': mode});
    } catch (_) {}
  }

  Future<bool> hasQtFallback() async {
    try {
      return (await _channel.invokeMethod<bool>('hasQtFallback')) ?? true;
    } catch (_) {
      return false;
    }
  }
}
