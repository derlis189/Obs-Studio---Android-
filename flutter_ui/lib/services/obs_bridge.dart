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

class ObsDirectSettings {
  String platform;
  String server;
  String key;
  bool reconnect;
  int vBitrate;
  int aBitrate;
  String encoder;
  String recFormat;
  String recPath;
  int baseW;
  int baseH;
  int outW;
  int outH;
  int fps;
  int sampleRate;
  String channels;
  String theme;

  ObsDirectSettings({
    this.platform = 'custom_rtmp',
    this.server = '',
    this.key = '',
    this.reconnect = true,
    this.vBitrate = 6000,
    this.aBitrate = 160,
    this.encoder = 'android_mediacodec_h264',
    this.recFormat = 'mp4',
    this.recPath = '/storage/emulated/0/Movies/OBS Studio',
    this.baseW = 1280,
    this.baseH = 720,
    this.outW = 1280,
    this.outH = 720,
    this.fps = 30,
    this.sampleRate = 48000,
    this.channels = 'Stereo',
    this.theme = 'com.obsproject.Yami.Default',
  });

  factory ObsDirectSettings.fromJson(Map<String, dynamic> j) => ObsDirectSettings(
        platform: (j['platform'] as String?) ?? 'custom_rtmp',
        server: (j['server'] as String?) ?? '',
        key: (j['key'] as String?) ?? '',
        reconnect: (j['reconnect'] as bool?) ?? true,
        vBitrate: (j['vBitrate'] as num?)?.toInt() ?? 6000,
        aBitrate: (j['aBitrate'] as num?)?.toInt() ?? 160,
        encoder: (j['encoder'] as String?) ?? 'android_mediacodec_h264',
        recFormat: (j['recFormat'] as String?) ?? 'mp4',
        recPath: (j['recPath'] as String?) ?? '/storage/emulated/0/Movies/OBS Studio',
        baseW: (j['baseW'] as num?)?.toInt() ?? 1280,
        baseH: (j['baseH'] as num?)?.toInt() ?? 720,
        outW: (j['outW'] as num?)?.toInt() ?? 1280,
        outH: (j['outH'] as num?)?.toInt() ?? 720,
        fps: (j['fps'] as num?)?.toInt() ?? 30,
        sampleRate: (j['sampleRate'] as num?)?.toInt() ?? 48000,
        channels: (j['channels'] as String?) ?? 'Stereo',
        theme: (j['theme'] as String?) ?? 'com.obsproject.Yami.Default',
      );

  Map<String, dynamic> toJson() => {
        'platform': platform,
        'server': server,
        'key': key,
        'reconnect': reconnect,
        'vBitrate': vBitrate,
        'aBitrate': aBitrate,
        'encoder': encoder,
        'recFormat': recFormat,
        'recPath': recPath,
        'baseW': baseW,
        'baseH': baseH,
        'outW': outW,
        'outH': outH,
        'fps': fps,
        'sampleRate': sampleRate,
        'channels': channels,
        'theme': theme,
      };
}

class ObsBugSlot {
  final int index;
  final bool assigned;
  final bool visible;
  final String label;
  final String uuid;
  final String sourceName;
  final String filePath;
  final bool isVideo;
  final int x;
  final int y;
  final int width;
  final int height;

  const ObsBugSlot({
    required this.index,
    required this.assigned,
    required this.visible,
    required this.label,
    required this.uuid,
    required this.sourceName,
    required this.filePath,
    required this.isVideo,
    required this.x,
    required this.y,
    required this.width,
    required this.height,
  });

  factory ObsBugSlot.fromJson(Map<String, dynamic> j) => ObsBugSlot(
        index: (j['index'] as num?)?.toInt() ?? 0,
        assigned: (j['assigned'] as bool?) ?? false,
        visible: (j['visible'] as bool?) ?? false,
        label: (j['label'] as String?) ?? 'Sin asignar',
        uuid: (j['uuid'] as String?) ?? '',
        sourceName: (j['sourceName'] as String?) ?? '',
        filePath: (j['filePath'] as String?) ?? '',
        isVideo: (j['isVideo'] as bool?) ?? false,
        x: (j['x'] as num?)?.toInt() ?? 86,
        y: (j['y'] as num?)?.toInt() ?? 12,
        width: (j['width'] as num?)?.toInt() ?? 20,
        height: (j['height'] as num?)?.toInt() ?? 20,
      );
}

class ObsVideoSourceRef {
  final String name;
  final String uuid;
  const ObsVideoSourceRef({required this.name, required this.uuid});

  factory ObsVideoSourceRef.fromJson(Map<String, dynamic> j) => ObsVideoSourceRef(
        name: (j['name'] as String?) ?? '',
        uuid: (j['uuid'] as String?) ?? '',
      );
}

class ObsStudioState {
  final bool connected;
  final String engineMode;
  final bool streaming;
  final bool recording;
  final bool studioMode;
  final bool reconnecting;
  final bool hasStreamConfig;
  final String platform;
  final String server;
  final String streamError;
  final String recError;
  final double fps;
  final double renderMs;
  final double tempC;
  final int battery;
  final int ramMb;
  final String activeScene;
  final String previewScene;
  final List<String> scenes;
  final List<ObsSourceItem> sources;
  final List<ObsAudioChannel> audio;
  final List<ObsBugSlot> bugs;
  final List<ObsVideoSourceRef> allVideoSources;
  final String theme;
  final String transitionId;
  final String transitionName;
  final int transitionDuration;
  final String stingerPath;
  final int stingerPointMs;

  const ObsStudioState({
    this.connected = false,
    this.engineMode = 'direct',
    this.streaming = false,
    this.recording = false,
    this.studioMode = false,
    this.reconnecting = false,
    this.hasStreamConfig = false,
    this.platform = 'custom_rtmp',
    this.server = '',
    this.streamError = '',
    this.recError = '',
    this.fps = 0.0,
    this.renderMs = 0.0,
    this.tempC = 0.0,
    this.battery = -1,
    this.ramMb = 0,
    this.activeScene = '',
    this.previewScene = '',
    this.scenes = const [],
    this.sources = const [],
    this.audio = const [],
    this.bugs = const [],
    this.allVideoSources = const [],
    this.theme = 'com.obsproject.Yami.Default',
    this.transitionId = 'fade_transition',
    this.transitionName = 'Fundido',
    this.transitionDuration = 300,
    this.stingerPath = '',
    this.stingerPointMs = 300,
  });

  factory ObsStudioState.fromJson(Map<String, dynamic> j) {
    final health = (j['health'] is Map<String, dynamic>)
        ? j['health'] as Map<String, dynamic>
        : const <String, dynamic>{};

    final List<String> parsedScenes = [];
    if (j['scenes'] is List) {
      for (final e in (j['scenes'] as List)) {
        if (e is String && e.isNotEmpty) parsedScenes.add(e);
      }
    } else if (j['sceneObjs'] is List) {
      for (final e in (j['sceneObjs'] as List)) {
        if (e is Map && e['name'] is String && (e['name'] as String).isNotEmpty) {
          parsedScenes.add(e['name'] as String);
        }
      }
    }

    final sourcesRaw = (j['sources'] as List<dynamic>?) ?? const [];
    final audioRaw = (j['audio'] as List<dynamic>?) ?? const [];
    final bugsRaw = (j['bugs'] as List<dynamic>?) ?? const [];
    final vidRaw = (j['allVideoSources'] as List<dynamic>?) ?? const [];

    return ObsStudioState(
      connected: true,
      engineMode: (j['engineMode'] as String?) ?? 'direct',
      streaming: (j['streaming'] as bool?) ?? false,
      recording: (j['recording'] as bool?) ?? false,
      studioMode: (j['studioMode'] as bool?) ?? false,
      reconnecting: (j['reconnecting'] as bool?) ?? false,
      hasStreamConfig: (j['hasStreamConfig'] as bool?) ?? false,
      platform: (j['platform'] as String?) ?? 'custom_rtmp',
      server: (j['server'] as String?) ?? '',
      streamError: (j['streamError'] as String?) ?? '',
      recError: (j['recError'] as String?) ?? '',
      fps: (j['fps'] as num?)?.toDouble() ?? 0.0,
      renderMs: (j['render_ms'] as num?)?.toDouble() ?? 0.0,
      tempC: (health['temp_c'] as num?)?.toDouble() ?? 0.0,
      battery: (health['battery'] as num?)?.toInt() ?? -1,
      ramMb: ((health['java_heap_mb'] as num?)?.toInt() ?? 0) +
          ((health['native_heap_mb'] as num?)?.toInt() ?? 0),
      activeScene: (j['activeScene'] as String?) ?? '',
      previewScene: (j['previewScene'] as String?) ?? '',
      scenes: parsedScenes,
      sources: sourcesRaw
          .whereType<Map<String, dynamic>>()
          .map(ObsSourceItem.fromJson)
          .toList(),
      audio: audioRaw
          .whereType<Map<String, dynamic>>()
          .map(ObsAudioChannel.fromJson)
          .toList(),
      bugs: bugsRaw
          .whereType<Map<String, dynamic>>()
          .map(ObsBugSlot.fromJson)
          .toList(),
      allVideoSources: vidRaw
          .whereType<Map<String, dynamic>>()
          .map(ObsVideoSourceRef.fromJson)
          .toList(),
      theme: (j['theme'] as String?) ?? 'com.obsproject.Yami.Default',
      transitionId: (j['transitionId'] as String?) ?? 'fade_transition',
      transitionName: (j['transitionName'] as String?) ?? 'Fundido',
      transitionDuration: (j['transitionDuration'] as num?)?.toInt() ?? 300,
      stingerPath: (j['stingerPath'] as String?) ?? '',
      stingerPointMs: (j['stingerPointMs'] as num?)?.toInt() ?? 300,
    );
  }
}

class ObsBrowserDock {
  String uuid;
  String title;
  String url;
  bool desktop;

  ObsBrowserDock({
    required this.uuid,
    required this.title,
    required this.url,
    this.desktop = true,
  });

  int get nativeId {
    int h = 2166136261;
    for (final c in uuid.codeUnits) {
      h ^= c;
      h = (h * 16777619) & 0x7FFFFFFF;
    }
    return h == 0 ? 1 : h;
  }

  factory ObsBrowserDock.fromJson(Map<String, dynamic> j) => ObsBrowserDock(
        uuid: (j['uuid'] as String?) ?? '${DateTime.now().microsecondsSinceEpoch}',
        title: (j['title'] as String?) ?? 'Panel',
        url: (j['url'] as String?) ?? '',
        desktop: (j['desktop'] as bool?) ?? true,
      );

  Map<String, dynamic> toJson() => {
        'uuid': uuid,
        'title': title,
        'url': url,
        'desktop': desktop,
      };
}

class ObsMultistreamTarget {
  String id;
  String name;
  String server;
  String key;
  int bitrate;
  bool vertical;
  bool active;
  bool reconnecting;

  ObsMultistreamTarget({
    required this.id,
    required this.name,
    required this.server,
    required this.key,
    required this.bitrate,
    required this.vertical,
    this.active = false,
    this.reconnecting = false,
  });

  factory ObsMultistreamTarget.fromJson(Map<String, dynamic> j) => ObsMultistreamTarget(
        id: (j['id'] as String?) ?? '',
        name: (j['name'] as String?) ?? 'Destino',
        server: (j['server'] as String?) ?? '',
        key: (j['key'] as String?) ?? '',
        bitrate: (j['bitrate'] as num?)?.toInt() ?? 4000,
        vertical: (j['vertical'] as bool?) ?? false,
        active: (j['active'] as bool?) ?? false,
        reconnecting: (j['reconnecting'] as bool?) ?? false,
      );
}

class ObsVerticalStreamState {
  final bool configured;
  final String server;
  final String key;
  final int bitrate;
  final int res;
  final bool active;
  final bool reconnecting;

  const ObsVerticalStreamState({
    this.configured = false,
    this.server = '',
    this.key = '',
    this.bitrate = 3500,
    this.res = 0,
    this.active = false,
    this.reconnecting = false,
  });

  factory ObsVerticalStreamState.fromJson(Map<String, dynamic> j) => ObsVerticalStreamState(
        configured: (j['configured'] as bool?) ?? false,
        server: (j['server'] as String?) ?? '',
        key: (j['key'] as String?) ?? '',
        bitrate: (j['bitrate'] as num?)?.toInt() ?? 3500,
        res: (j['res'] as num?)?.toInt() ?? 0,
        active: (j['active'] as bool?) ?? false,
        reconnecting: (j['reconnecting'] as bool?) ?? false,
      );
}

class ObsMultistreamState {
  final List<ObsMultistreamTarget> targets;
  final ObsVerticalStreamState vertical;
  final int extraActiveCount;

  const ObsMultistreamState({
    this.targets = const [],
    this.vertical = const ObsVerticalStreamState(),
    this.extraActiveCount = 0,
  });

  factory ObsMultistreamState.fromJson(Map<String, dynamic> j) => ObsMultistreamState(
        targets: ((j['targets'] as List?) ?? const [])
            .whereType<Map<String, dynamic>>()
            .map(ObsMultistreamTarget.fromJson)
            .toList(),
        vertical: (j['vertical'] is Map<String, dynamic>)
            ? ObsVerticalStreamState.fromJson(j['vertical'] as Map<String, dynamic>)
            : const ObsVerticalStreamState(),
        extraActiveCount: (j['extraActiveCount'] as num?)?.toInt() ?? 0,
      );
}

class ObsTypeEntry {
  final String id;
  final String name;
  final bool video;
  final bool audio;

  const ObsTypeEntry({
    required this.id,
    required this.name,
    required this.video,
    required this.audio,
  });

  factory ObsTypeEntry.fromJson(Map<String, dynamic> j) => ObsTypeEntry(
        id: (j['id'] as String?) ?? '',
        name: (j['name'] as String?) ?? '',
        video: (j['video'] as bool?) ?? false,
        audio: (j['audio'] as bool?) ?? false,
      );
}

class ObsFilterItem {
  final String name;
  final String id;
  final bool enabled;

  const ObsFilterItem({required this.name, required this.id, required this.enabled});

  factory ObsFilterItem.fromJson(Map<String, dynamic> j) => ObsFilterItem(
        name: (j['name'] as String?) ?? '',
        id: (j['id'] as String?) ?? '',
        enabled: (j['enabled'] as bool?) ?? true,
      );
}

class ObsActionResult {
  final bool ok;
  final String error;
  const ObsActionResult({required this.ok, this.error = ''});
}

/// Platform-agnostic bridge for direct libobs on Android & iOS.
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

  Future<ObsActionResult> executeAction(Map<String, dynamic> action) async {
    try {
      final raw = await _channel.invokeMethod<String>(
        'executeAction',
        {'json': jsonEncode(action)},
      );
      if (raw == null || raw.isEmpty) return const ObsActionResult(ok: false);
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) {
        return ObsActionResult(
          ok: decoded['ok'] == true,
          error: (decoded['error'] as String?) ?? '',
        );
      }
    } catch (_) {}
    return const ObsActionResult(ok: false);
  }

  Future<ObsDirectSettings> getSettings() async {
    try {
      final raw = await _channel.invokeMethod<String>('getSettings');
      if (raw != null && raw.isNotEmpty) {
        final decoded = jsonDecode(raw);
        if (decoded is Map<String, dynamic>) {
          return ObsDirectSettings.fromJson(decoded);
        }
      }
    } catch (_) {}
    return ObsDirectSettings();
  }

  Future<bool> saveSettings(ObsDirectSettings settings) async {
    try {
      final raw = await _channel.invokeMethod<String>(
        'saveSettings',
        {'json': jsonEncode(settings.toJson())},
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
      return await _channel.invokeMethod<int>('attachPreview', {
        'width': width,
        'height': height,
      });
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

  Future<void> switchToDesktop() async {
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

  Future<void> openWebRemoteQr() async {
    try {
      await _channel.invokeMethod<void>('openWebRemoteQr');
    } catch (_) {}
  }

  Future<void> toggleFloatingOverlay() async {
    try {
      await _channel.invokeMethod<void>('toggleFloatingOverlay');
    } catch (_) {}
  }

  Future<({String path, bool isVideo})?> pickBugMedia() async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('pickBugMedia');
      if (raw is Map && raw['path'] is String && (raw['path'] as String).isNotEmpty) {
        return (
          path: raw['path'] as String,
          isVideo: (raw['isVideo'] as bool?) ?? false,
        );
      }
    } catch (_) {}
    return null;
  }

  Future<bool> hasDesktopFallback() async {
    try {
      return (await _channel.invokeMethod<bool>('hasQtFallback')) ?? true;
    } catch (_) {
      return false;
    }
  }

  Future<List<ObsBrowserDock>> getBrowserDocks() async {
    try {
      final raw = await _channel.invokeMethod<String>('getBrowserDocks');
      if (raw == null || raw.isEmpty) return [];
      final decoded = jsonDecode(raw);
      if (decoded is List) {
        return decoded
            .whereType<Map<String, dynamic>>()
            .map(ObsBrowserDock.fromJson)
            .where((d) => d.title.isNotEmpty && d.url.isNotEmpty)
            .toList();
      }
    } catch (_) {}
    return [];
  }

  Future<bool> saveBrowserDocks(List<ObsBrowserDock> docks) async {
    try {
      final encoded = jsonEncode(docks.map((d) => d.toJson()).toList());
      return (await _channel.invokeMethod<bool>('saveBrowserDocks', {'json': encoded})) ?? false;
    } catch (_) {
      return false;
    }
  }

  Future<void> browserDockUpsert(int id, String url, bool desktop) async {
    try {
      await _channel.invokeMethod<void>('browserDockUpsert', {
        'id': id,
        'url': url,
        'desktop': desktop,
      });
    } catch (_) {}
  }

  Future<void> browserDockBounds(int id, int x, int y, int w, int h, bool visible) async {
    try {
      await _channel.invokeMethod<void>('browserDockBounds', {
        'id': id,
        'x': x,
        'y': y,
        'w': w,
        'h': h,
        'visible': visible,
      });
    } catch (_) {}
  }

  Future<void> browserDockNavigate(int id, int action) async {
    try {
      await _channel.invokeMethod<void>('browserDockNavigate', {
        'id': id,
        'action': action,
      });
    } catch (_) {}
  }

  Future<void> browserDockDestroy(int id) async {
    try {
      await _channel.invokeMethod<void>('browserDockDestroy', {'id': id});
    } catch (_) {}
  }

  Future<void> browserDockSuspend(bool suspended) async {
    try {
      await _channel.invokeMethod<void>('browserDockSuspend', {'suspended': suspended});
    } catch (_) {}
  }

  Future<ObsMultistreamState> getMultistream() async {
    try {
      final raw = await _channel.invokeMethod<String>('getMultistream');
      if (raw != null && raw.isNotEmpty) {
        final decoded = jsonDecode(raw);
        if (decoded is Map<String, dynamic>) {
          return ObsMultistreamState.fromJson(decoded);
        }
      }
    } catch (_) {}
    return const ObsMultistreamState();
  }

  Future<ObsActionResult> multistreamAction(Map<String, dynamic> payload) async {
    try {
      final raw = await _channel.invokeMethod<String>(
        'multistreamAction',
        {'json': jsonEncode(payload)},
      );
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) {
          return ObsActionResult(
            ok: (d['ok'] as bool?) ?? false,
            error: (d['error'] as String?) ?? '',
          );
        }
      }
    } catch (_) {}
    return const ObsActionResult(ok: false);
  }

  Future<({List<ObsTypeEntry> sources, List<ObsTypeEntry> filters})> getCatalog() async {
    try {
      final raw = await _channel.invokeMethod<String>('getCatalog');
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) {
          return (
            sources: ((d['sources'] as List?) ?? const [])
                .whereType<Map<String, dynamic>>()
                .map(ObsTypeEntry.fromJson)
                .toList(),
            filters: ((d['filters'] as List?) ?? const [])
                .whereType<Map<String, dynamic>>()
                .map(ObsTypeEntry.fromJson)
                .toList(),
          );
        }
      }
    } catch (_) {}
    return (sources: <ObsTypeEntry>[], filters: <ObsTypeEntry>[]);
  }

  Future<Map<String, dynamic>> sceneSourceAction(Map<String, dynamic> payload) async {
    try {
      final raw = await _channel.invokeMethod<String>(
        'sceneSourceAction',
        {'json': jsonEncode(payload)},
      );
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return {'ok': false};
  }

  Future<List<Map<String, dynamic>>> getProperties(String sourceName, {String filterName = ''}) async {
    try {
      final raw = await _channel.invokeMethod<String>('getProperties', {
        'source': sourceName,
        'filter': filterName,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic> && d['properties'] is List) {
          return (d['properties'] as List).whereType<Map<String, dynamic>>().toList();
        }
      }
    } catch (_) {}
    return [];
  }

  Future<List<Map<String, dynamic>>?> updateProperties(
    String sourceName,
    Map<String, dynamic> values, {
    String filterName = '',
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('updateProperties', {
        'source': sourceName,
        'filter': filterName,
        'values': jsonEncode(values),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic> && d['ok'] == true && d['properties'] is List) {
          return (d['properties'] as List).whereType<Map<String, dynamic>>().toList();
        }
      }
    } catch (_) {}
    return null;
  }

  Future<List<Map<String, dynamic>>?> clickPropertyButton(
    String sourceName,
    String propName, {
    String filterName = '',
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('clickPropertyButton', {
        'source': sourceName,
        'filter': filterName,
        'property': propName,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic> && d['properties'] is List) {
          return (d['properties'] as List).whereType<Map<String, dynamic>>().toList();
        }
      }
    } catch (_) {}
    return null;
  }

  Future<List<ObsFilterItem>> getFilters(String sourceName) async {
    try {
      final raw = await _channel.invokeMethod<String>('getFilters', {'source': sourceName});
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is List) {
          return d.whereType<Map<String, dynamic>>().map(ObsFilterItem.fromJson).toList();
        }
      }
    } catch (_) {}
    return [];
  }

  Future<Map<String, dynamic>> filterAction(Map<String, dynamic> payload) async {
    try {
      final raw = await _channel.invokeMethod<String>(
        'filterAction',
        {'json': jsonEncode(payload)},
      );
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return {'ok': false};
  }
}
