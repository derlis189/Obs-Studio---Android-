// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';
import 'package:flutter/services.dart';

import '../l10n/app_l10n.dart';

class ObsSourceItem {
  final int id;
  final String name;
  final String kind;
  final bool isGroup;
  final bool groupCollapsed;
  final int parentGroupId;
  final String parentGroupName;
  final List<ObsSourceItem> children;
  final double cameraZoom;
  final int cameraEv;
  final bool cameraStab;
  final bool cameraAeLock;
  final bool cameraTorch;
  final bool visible;
  final bool locked;
  final double x;
  final double y;
  final double w;
  final double h;
  final double posX;
  final double posY;
  final double scaleX;
  final double scaleY;
  final double rot;
  final int boundsType;
  final double boundsW;
  final double boundsH;
  final int cropLeft;
  final int cropTop;
  final int cropRight;
  final int cropBottom;
  final int srcW;
  final int srcH;

  const ObsSourceItem({
    required this.id,
    required this.name,
    this.kind = '',
    this.isGroup = false,
    this.groupCollapsed = false,
    this.parentGroupId = -1,
    this.parentGroupName = '',
    this.children = const [],
    this.cameraZoom = 1.0,
    this.cameraEv = 0,
    this.cameraStab = false,
    this.cameraAeLock = false,
    this.cameraTorch = false,
    required this.visible,
    this.locked = false,
    this.x = 0,
    this.y = 0,
    this.w = 0,
    this.h = 0,
    this.posX = 0,
    this.posY = 0,
    this.scaleX = 1,
    this.scaleY = 1,
    this.rot = 0,
    this.boundsType = 0,
    this.boundsW = 0,
    this.boundsH = 0,
    this.cropLeft = 0,
    this.cropTop = 0,
    this.cropRight = 0,
    this.cropBottom = 0,
    this.srcW = 0,
    this.srcH = 0,
  });

  factory ObsSourceItem.fromJson(Map<String, dynamic> j) {
    final rawChildren = j['children'];
    final parsedChildren = rawChildren is List
        ? rawChildren
              .whereType<Map>()
              .map(
                (c) => ObsSourceItem.fromJson(
                  c.map((k, v) => MapEntry(k.toString(), v)),
                ),
              )
              .toList()
        : const <ObsSourceItem>[];
    final kind = (j['kind'] as String?) ?? '';
    return ObsSourceItem(
      id: (j['id'] as num?)?.toInt() ?? -1,
      name: (j['name'] as String?) ?? '',
      kind: kind,
      isGroup: (j['isGroup'] as bool?) ?? (kind == 'group'),
      groupCollapsed: (j['groupCollapsed'] as bool?) ?? false,
      parentGroupId: (j['parentGroupId'] as num?)?.toInt() ?? -1,
      parentGroupName: (j['parentGroupName'] as String?) ?? '',
      children: parsedChildren,
      cameraZoom: ((j['cameraZoom'] as num?)?.toDouble() ?? 1.0).clamp(0.6, 10.0),
      cameraEv: ((j['cameraEv'] as num?)?.toInt() ?? 0).clamp(-6, 6),
      cameraStab: (j['cameraStab'] as bool?) ?? false,
      cameraAeLock: (j['cameraAeLock'] as bool?) ?? false,
      cameraTorch: (j['cameraTorch'] as bool?) ?? false,
      visible: (j['visible'] as bool?) ?? true,
      locked: (j['locked'] as bool?) ?? false,
      x: (j['x'] as num?)?.toDouble() ?? 0.0,
      y: (j['y'] as num?)?.toDouble() ?? 0.0,
      w: (j['w'] as num?)?.toDouble() ?? 0.0,
      h: (j['h'] as num?)?.toDouble() ?? 0.0,
      posX: (j['posX'] as num?)?.toDouble() ?? 0.0,
      posY: (j['posY'] as num?)?.toDouble() ?? 0.0,
      scaleX: (j['scaleX'] as num?)?.toDouble() ?? 1.0,
      scaleY: (j['scaleY'] as num?)?.toDouble() ?? 1.0,
      rot: (j['rot'] as num?)?.toDouble() ?? 0.0,
      boundsType: (j['boundsType'] as num?)?.toInt() ?? 0,
      boundsW: (j['boundsW'] as num?)?.toDouble() ?? 0.0,
      boundsH: (j['boundsH'] as num?)?.toDouble() ?? 0.0,
      cropLeft: (j['cropLeft'] as num?)?.toInt() ?? 0,
      cropTop: (j['cropTop'] as num?)?.toInt() ?? 0,
      cropRight: (j['cropRight'] as num?)?.toInt() ?? 0,
      cropBottom: (j['cropBottom'] as num?)?.toInt() ?? 0,
      srcW: (j['srcW'] as num?)?.toInt() ?? 0,
      srcH: (j['srcH'] as num?)?.toInt() ?? 0,
    );
  }
}

class ObsAudioChannel {
  final String name;
  final double volume;
  final bool muted;
  final double balance;
  final int syncOffsetMs;
  final int monitoring;
  final int audioMixers;
  final bool vocalPro;
  final bool ducking;
  final String duckingSource;

  const ObsAudioChannel({
    required this.name,
    required this.volume,
    required this.muted,
    this.balance = 0.5,
    this.syncOffsetMs = 0,
    this.monitoring = 0,
    this.audioMixers = 1,
    this.vocalPro = false,
    this.ducking = false,
    this.duckingSource = '',
  });

  factory ObsAudioChannel.fromJson(Map<String, dynamic> j) => ObsAudioChannel(
    name: (j['name'] as String?) ?? '',
    volume: ((j['volume'] as num?)?.toDouble() ?? 1.0).clamp(0.0, 1.0),
    muted: (j['muted'] as bool?) ?? false,
    balance: ((j['balance'] as num?)?.toDouble() ?? 0.5).clamp(0.0, 1.0),
    syncOffsetMs: (j['syncOffsetMs'] as num?)?.toInt() ?? 0,
    monitoring: (j['monitoring'] as num?)?.toInt() ?? 0,
    audioMixers: (j['audioMixers'] as num?)?.toInt() ?? 1,
    vocalPro: (j['vocalPro'] as bool?) ?? false,
    ducking: (j['ducking'] as bool?) ?? false,
    duckingSource: (j['duckingSource'] as String?) ?? '',
  );
}

class ObsAudioLevel {
  final double magL;
  final double magR;
  final double peakL;
  final double peakR;

  const ObsAudioLevel({
    this.magL = -60.0,
    this.magR = -60.0,
    this.peakL = -60.0,
    this.peakR = -60.0,
  });
}

typedef ObsSceneCollection = ({String id, String name});
typedef ObsSceneTemplate = ({String id, String name, String description});
typedef ObsSceneTransitionOverride = ({
  String id,
  int duration,
  String stingerPath,
  int stingerPointMs,
});

class ObsSavedStreamProfile {
  final String server;
  final String key;

  const ObsSavedStreamProfile({this.server = '', this.key = ''});

  bool get hasData => server.trim().isNotEmpty || key.trim().isNotEmpty;

  factory ObsSavedStreamProfile.fromJson(Map<String, dynamic> j) =>
      ObsSavedStreamProfile(
        server: (j['server'] as String?)?.trim() ?? '',
        key: (j['key'] as String?)?.trim() ?? '',
      );

  Map<String, dynamic> toJson() => {'server': server, 'key': key};
}

class ObsDirectSettings {
  String platform;
  String server;
  String key;
  bool reconnect;
  Map<String, ObsSavedStreamProfile> streamProfiles;
  int vBitrate;
  int aBitrate;
  String encoder;
  bool hdr10;
  String hdrTransfer;
  bool multitrackVideo;
  int multitrackSubBitrate;
  String recFormat;
  String recPath;
  int recTracks;
  int baseW;
  int baseH;
  int outW;
  int outH;
  int fps;
  int sampleRate;
  String channels;
  String theme;
  String language;
  final String graphicsRenderer;
  String profile;
  final List<String> profiles;

  ObsDirectSettings({
    this.platform = 'custom_rtmp',
    this.server = '',
    this.key = '',
    this.reconnect = true,
    Map<String, ObsSavedStreamProfile>? streamProfiles,
    this.vBitrate = 6000,
    this.aBitrate = 160,
    this.encoder = 'android_mediacodec_h264',
    this.hdr10 = false,
    this.hdrTransfer = 'pq',
    this.multitrackVideo = false,
    this.multitrackSubBitrate = 1800,
    this.recFormat = 'hybrid_mp4',
    this.recPath = '/storage/emulated/0/Movies/OBS Studio',
    this.recTracks = 1,
    this.baseW = 1280,
    this.baseH = 720,
    this.outW = 1280,
    this.outH = 720,
    this.fps = 30,
    this.sampleRate = 48000,
    this.channels = 'Stereo',
    this.theme = 'com.obsproject.Yami.Default',
    this.language = 'es-ES',
    this.graphicsRenderer = '',
    this.profile = '',
    this.profiles = const [],
  }) : streamProfiles = Map<String, ObsSavedStreamProfile>.from(
         streamProfiles ?? const {},
       );

  ObsSavedStreamProfile profileFor(String platformId) {
    return streamProfiles[platformId] ?? const ObsSavedStreamProfile();
  }

  bool hasSavedProfile(String platformId) {
    return streamProfiles[platformId]?.hasData ?? false;
  }

  void setProfile(
    String platformId, {
    required String server,
    required String key,
  }) {
    final s = server.trim();
    final k = key.trim();
    if (s.isEmpty && k.isEmpty) {
      streamProfiles.remove(platformId);
    } else {
      streamProfiles[platformId] = ObsSavedStreamProfile(server: s, key: k);
    }
  }

  factory ObsDirectSettings.fromJson(Map<String, dynamic> j) {
    final parsedProfiles = <String, ObsSavedStreamProfile>{};
    final rawProfiles = j['streamProfiles'];
    if (rawProfiles is Map) {
      for (final entry in rawProfiles.entries) {
        final pid = entry.key.toString();
        final val = entry.value;
        if (pid.isEmpty || val is! Map) continue;
        final p = ObsSavedStreamProfile.fromJson(
          Map<String, dynamic>.from(val),
        );
        if (p.hasData) parsedProfiles[pid] = p;
      }
    }
    final activePlatform = (j['platform'] as String?) ?? 'custom_rtmp';
    final activeServer = (j['server'] as String?) ?? '';
    final activeKey = (j['key'] as String?) ?? '';
    if ((activeServer.trim().isNotEmpty || activeKey.trim().isNotEmpty) &&
        !parsedProfiles.containsKey(activePlatform)) {
      parsedProfiles[activePlatform] = ObsSavedStreamProfile(
        server: activeServer.trim(),
        key: activeKey.trim(),
      );
    }
    return ObsDirectSettings(
      platform: activePlatform,
      server: activeServer,
      key: activeKey,
      reconnect: (j['reconnect'] as bool?) ?? true,
      streamProfiles: parsedProfiles,
      vBitrate: (j['vBitrate'] as num?)?.toInt() ?? 6000,
      aBitrate: (j['aBitrate'] as num?)?.toInt() ?? 160,
      encoder: (j['encoder'] as String?) ?? 'android_mediacodec_h264',
      hdr10: (j['hdr10'] as bool?) ?? false,
      hdrTransfer: (j['hdrTransfer'] as String?) ?? 'pq',
      multitrackVideo: (j['multitrackVideo'] as bool?) ?? false,
      multitrackSubBitrate: (j['multitrackSubBitrate'] as num?)?.toInt() ?? 1800,
      recFormat: (j['recFormat'] as String?) ?? 'hybrid_mp4',
      recPath:
          (j['recPath'] as String?) ?? '/storage/emulated/0/Movies/OBS Studio',
      recTracks: (j['recTracks'] as num?)?.toInt() ?? 1,
      baseW: (j['baseW'] as num?)?.toInt() ?? 1280,
      baseH: (j['baseH'] as num?)?.toInt() ?? 720,
      outW: (j['outW'] as num?)?.toInt() ?? 1280,
      outH: (j['outH'] as num?)?.toInt() ?? 720,
      fps: (j['fps'] as num?)?.toInt() ?? 30,
      sampleRate: (j['sampleRate'] as num?)?.toInt() ?? 48000,
      channels: (j['channels'] as String?) ?? 'Stereo',
      theme: (j['theme'] as String?) ?? 'com.obsproject.Yami.Default',
      language: (j['language'] as String?) ?? 'es-ES',
      graphicsRenderer: (j['graphicsRenderer'] as String?) ?? '',
      profile: (j['profile'] as String?) ?? '',
      profiles: ((j['profiles'] as List?) ?? const [])
          .map((e) => e.toString())
          .where((e) => e.isNotEmpty)
          .toList(),
    );
  }

  Map<String, dynamic> toJson() => {
    'platform': platform,
    'server': server,
    'key': key,
    'reconnect': reconnect,
    'streamProfiles': {
      for (final entry in streamProfiles.entries)
        if (entry.value.hasData) entry.key: entry.value.toJson(),
    },
    'vBitrate': vBitrate,
    'aBitrate': aBitrate,
    'encoder': encoder,
    'hdr10': hdr10,
    'hdrTransfer': hdrTransfer,
    'multitrackVideo': multitrackVideo,
    'multitrackSubBitrate': multitrackSubBitrate,
    'recFormat': recFormat,
    'recPath': recPath,
    'recTracks': recTracks,
    'baseW': baseW,
    'baseH': baseH,
    'outW': outW,
    'outH': outH,
    'fps': fps,
    'sampleRate': sampleRate,
    'channels': channels,
    'theme': theme,
    'language': language,
    if (profile.isNotEmpty) 'profile': profile,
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
    label: (j['label'] as String?) ?? tr('Sin asignar'),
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

  factory ObsVideoSourceRef.fromJson(Map<String, dynamic> j) =>
      ObsVideoSourceRef(
        name: (j['name'] as String?) ?? '',
        uuid: (j['uuid'] as String?) ?? '',
      );
}

class ObsStudioState {
  final bool connected;
  final String engineMode;
  final int stateRev;
  final bool streaming;
  final bool recording;
  final bool recordingPaused;
  final bool canPauseRecording;
  final bool replayActive;
  final bool studioMode;
  final bool reconnecting;
  final bool hasStreamConfig;
  final String platform;
  final String server;
  final String streamError;
  final int streamErrorSeq;
  final String recError;
  final double fps;
  final double renderMs;
  final int streamSec;
  final int recSec;
  final double streamBitrateKbps;
  final int adaptiveBitrateKbps;
  final double streamCongestion;
  final int thermalTier;
  final int streamHealth;
  final int droppedFrames;
  final int totalStreamFrames;
  final int laggedFrames;
  final int totalRenderedFrames;
  final int skippedFrames;
  final int totalEncodedFrames;
  final int baseW;
  final int baseH;
  final String sceneCollection;
  final double tempC;
  final int battery;
  final bool charging;
  final int ramMb;
  final int systemRamTotalMb;
  final int systemRamAvailableMb;
  final int systemRamUsedMb;
  final int javaHeapUsedMb;
  final int javaHeapMaxMb;
  final bool canUndo;
  final bool canRedo;
  final bool lowMemory;
  final String screenCaptureStatus;
  final bool playbackSilenced;
  final String playbackBlockedSource;
  final String appVersion;
  final String activeScene;
  final String previewScene;
  final List<String> scenes;
  final Map<String, ObsSceneTransitionOverride> sceneTransitions;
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
  final bool pcRemoteMode;
  final String pcRemoteHost;
  final int pcRemotePort;
  final String pcObsVersion;
  final int? extraActiveCount;
  final String _sceneDetailsKey;

  const ObsStudioState({
    this.connected = false,
    this.engineMode = 'direct',
    this.stateRev = 0,
    this.streaming = false,
    this.recording = false,
    this.recordingPaused = false,
    this.canPauseRecording = false,
    this.replayActive = false,
    this.studioMode = false,
    this.reconnecting = false,
    this.hasStreamConfig = false,
    this.platform = 'custom_rtmp',
    this.server = '',
    this.streamError = '',
    this.streamErrorSeq = 0,
    this.recError = '',
    this.fps = 0.0,
    this.renderMs = 0.0,
    this.streamSec = 0,
    this.recSec = 0,
    this.streamBitrateKbps = 0.0,
    this.adaptiveBitrateKbps = 0,
    this.streamCongestion = 0.0,
    this.thermalTier = 0,
    this.streamHealth = 0,
    this.droppedFrames = 0,
    this.totalStreamFrames = 0,
    this.laggedFrames = 0,
    this.totalRenderedFrames = 0,
    this.skippedFrames = 0,
    this.totalEncodedFrames = 0,
    this.baseW = 1920,
    this.baseH = 1080,
    this.sceneCollection = 'Sin_título',
    this.tempC = 0.0,
    this.battery = -1,
    this.charging = false,
    this.ramMb = 0,
    this.systemRamTotalMb = 0,
    this.systemRamAvailableMb = 0,
    this.systemRamUsedMb = 0,
    this.javaHeapUsedMb = 0,
    this.javaHeapMaxMb = 0,
    this.canUndo = false,
    this.canRedo = false,
    this.lowMemory = false,
    this.screenCaptureStatus = 'stopped',
    this.playbackSilenced = false,
    this.playbackBlockedSource = '',
    this.appVersion = '',
    this.activeScene = '',
    this.previewScene = '',
    this.scenes = const [],
    this.sceneTransitions = const {},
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
    this.pcRemoteMode = false,
    this.pcRemoteHost = '',
    this.pcRemotePort = 4455,
    this.pcObsVersion = '',
    this.extraActiveCount,
    this._sceneDetailsKey = '',
  });

  // Live counters and device telemetry are displayed independently from the
  // editor so incoming samples do not rebuild the scene and source widgets.
  Object get editorState => (
    connected,
    engineMode,
    streaming,
    recording,
    recordingPaused,
    canPauseRecording,
    reconnecting,
    replayActive,
    studioMode,
    hasStreamConfig,
    platform,
    server,
    streamError,
    streamErrorSeq,
    recError,
    baseW,
    baseH,
    sceneCollection,
    activeScene,
    previewScene,
    canUndo,
    canRedo,
    screenCaptureStatus,
    playbackSilenced,
    playbackBlockedSource,
    theme,
    transitionId,
    transitionName,
    transitionDuration,
    stingerPath,
    stingerPointMs,
    pcRemoteMode,
    pcRemoteHost,
    pcRemotePort,
    pcObsVersion,
    _sceneDetailsKey,
  );

  Object get sceneSelection => (
    sceneCollection,
    activeScene,
    previewScene,
    studioMode,
    baseW,
    baseH,
    pcRemoteMode,
  );

  factory ObsStudioState.fromJson(
    Map<String, dynamic> j, {
    ObsStudioState? previous,
  }) {
    final health = (j['health'] is Map<String, dynamic>)
        ? j['health'] as Map<String, dynamic>
        : const <String, dynamic>{};

    const detailFields = [
      'scenes',
      'sceneObjs',
      'sources',
      'audio',
      'bugs',
      'allVideoSources',
    ];
    final hasDetails = detailFields.any(j.containsKey);
    final detailsKey = hasDetails
        ? _hashJsonDetails(j, detailFields)
        : previous?._sceneDetailsKey ?? '';
    final cached = previous?._sceneDetailsKey == detailsKey ? previous : null;

    List<String> parseScenes() {
      final names = j['scenes'];
      if (names is List) {
        return names.whereType<String>().where((s) => s.isNotEmpty).toList();
      }
      final objects = j['sceneObjs'];
      if (objects is! List) return const [];
      return objects
          .whereType<Map>()
          .map((e) => e['name'])
          .whereType<String>()
          .where((s) => s.isNotEmpty)
          .toList();
    }

    Map<String, ObsSceneTransitionOverride> parseSceneTransitions() {
      final objects = j['sceneObjs'];
      if (objects is! List) return const {};
      final out = <String, ObsSceneTransitionOverride>{};
      for (final raw in objects) {
        if (raw is! Map) continue;
        final name = raw['name'];
        final tid = raw['transitionId'];
        if (name is! String ||
            name.isEmpty ||
            tid is! String ||
            tid.isEmpty ||
            tid == 'default') {
          continue;
        }
        out[name] = (
          id: tid,
          duration: (raw['transitionDuration'] as num?)?.toInt() ?? 300,
          stingerPath: (raw['stingerPath'] as String?) ?? '',
          stingerPointMs: (raw['stingerPointMs'] as num?)?.toInt() ?? 300,
        );
      }
      return out;
    }

    List<T> parseList<T>(String key, T Function(Map<String, dynamic>) parse) {
      final values = j[key];
      return values is List
          ? values.whereType<Map<String, dynamic>>().map(parse).toList()
          : <T>[];
    }

    return ObsStudioState(
      connected: true,
      engineMode: (j['engineMode'] as String?) ?? 'direct',
      stateRev: (j['stateRev'] as num?)?.toInt() ?? 0,
      streaming: (j['streaming'] as bool?) ?? false,
      recording: (j['recording'] as bool?) ?? false,
      recordingPaused: (j['recordingPaused'] as bool?) ?? false,
      canPauseRecording: (j['canPauseRecording'] as bool?) ?? false,
      replayActive: (j['replayActive'] as bool?) ?? false,
      studioMode: (j['studioMode'] as bool?) ?? false,
      reconnecting: (j['reconnecting'] as bool?) ?? false,
      hasStreamConfig: (j['hasStreamConfig'] as bool?) ?? false,
      platform: (j['platform'] as String?) ?? 'custom_rtmp',
      server: (j['server'] as String?) ?? '',
      streamError: (j['streamError'] as String?) ?? '',
      streamErrorSeq: (j['streamErrorSeq'] as num?)?.toInt() ?? 0,
      recError: (j['recError'] as String?) ?? '',
      fps: (j['fps'] as num?)?.toDouble() ?? 0.0,
      renderMs: (j['render_ms'] as num?)?.toDouble() ?? 0.0,
      streamSec: (j['streamSec'] as num?)?.toInt() ?? 0,
      recSec: (j['recSec'] as num?)?.toInt() ?? 0,
      streamBitrateKbps: (j['streamBitrateKbps'] as num?)?.toDouble() ?? 0.0,
      adaptiveBitrateKbps: (j['adaptiveBitrateKbps'] as num?)?.toInt() ?? 0,
      streamCongestion: ((j['streamCongestion'] as num?)?.toDouble() ?? 0.0)
          .clamp(0.0, 1.0),
      thermalTier: (j['thermalTier'] as num?)?.toInt() ?? 0,
      streamHealth: ((j['streamHealth'] as num?)?.toInt() ?? 0).clamp(0, 2),
      droppedFrames: (j['droppedFrames'] as num?)?.toInt() ?? 0,
      totalStreamFrames: (j['totalStreamFrames'] as num?)?.toInt() ?? 0,
      laggedFrames: (j['laggedFrames'] as num?)?.toInt() ?? 0,
      totalRenderedFrames: (j['totalRenderedFrames'] as num?)?.toInt() ?? 0,
      skippedFrames: (j['skippedFrames'] as num?)?.toInt() ?? 0,
      totalEncodedFrames: (j['totalEncodedFrames'] as num?)?.toInt() ?? 0,
      baseW: (j['baseW'] as num?)?.toInt() ?? 1920,
      baseH: (j['baseH'] as num?)?.toInt() ?? 1080,
      sceneCollection: (j['sceneCollection'] as String?) ?? 'Sin_título',
      tempC: (health['temp_c'] as num?)?.toDouble() ?? 0.0,
      battery: (health['battery'] as num?)?.toInt() ?? -1,
      charging: (health['charging'] as bool?) ?? false,
      ramMb:
          (health['process_pss_mb'] as num?)?.toInt() ??
          (j['ramMb'] as num?)?.toInt() ??
          ((health['java_heap_mb'] as num?)?.toInt() ?? 0) +
              ((health['native_heap_mb'] as num?)?.toInt() ?? 0),
      systemRamTotalMb: (health['system_ram_total_mb'] as num?)?.toInt() ?? 0,
      systemRamAvailableMb:
          (health['system_ram_available_mb'] as num?)?.toInt() ?? 0,
      systemRamUsedMb: (health['system_ram_used_mb'] as num?)?.toInt() ?? 0,
      javaHeapUsedMb: (health['java_heap_mb'] as num?)?.toInt() ?? 0,
      javaHeapMaxMb: (health['java_heap_max_mb'] as num?)?.toInt() ?? 0,
      canUndo: (j['canUndo'] as bool?) ?? false,
      canRedo: (j['canRedo'] as bool?) ?? false,
      lowMemory: (health['low_memory'] as bool?) ?? false,
      screenCaptureStatus: (health['screen_capture'] as String?) ?? 'stopped',
      playbackSilenced: (health['playback_silenced'] as bool?) ?? false,
      playbackBlockedSource:
          (health['playback_blocked_source'] as String?) ?? '',
      appVersion:
          (health['app_version'] as String?) ??
          (j['appVersion'] as String?) ??
          '',
      activeScene: (j['activeScene'] as String?) ?? '',
      previewScene: (j['previewScene'] as String?) ?? '',
      scenes: cached?.scenes ?? parseScenes(),
      sceneTransitions: cached?.sceneTransitions ?? parseSceneTransitions(),
      sources: cached?.sources ?? parseList('sources', ObsSourceItem.fromJson),
      audio: cached?.audio ?? parseList('audio', ObsAudioChannel.fromJson),
      bugs: cached?.bugs ?? parseList('bugs', ObsBugSlot.fromJson),
      allVideoSources:
          cached?.allVideoSources ??
          parseList('allVideoSources', ObsVideoSourceRef.fromJson),
      theme: (j['theme'] as String?) ?? 'com.obsproject.Yami.Default',
      transitionId: (j['transitionId'] as String?) ?? 'fade_transition',
      transitionName: (j['transitionName'] as String?) ?? tr('Fundido'),
      transitionDuration: (j['transitionDuration'] as num?)?.toInt() ?? 300,
      stingerPath: (j['stingerPath'] as String?) ?? '',
      stingerPointMs: (j['stingerPointMs'] as num?)?.toInt() ?? 300,
      pcRemoteMode:
          (j['pcRemoteMode'] as bool?) ?? (j['engineMode'] == 'pc_remote'),
      pcRemoteHost:
          (j['pcRemoteHost'] as String?) ?? (j['host'] as String?) ?? '',
      pcRemotePort:
          (j['pcRemotePort'] as num?)?.toInt() ??
          (j['port'] as num?)?.toInt() ??
          4455,
      pcObsVersion:
          (j['pcObsVersion'] as String?) ?? (j['obsVersion'] as String?) ?? '',
      extraActiveCount: (j['extraActiveCount'] as num?)?.toInt(),
      sceneDetailsKey: detailsKey,
    );
  }
}

class ObsBrowserDock {
  String uuid;
  String title;
  String url;
  bool desktop;
  final bool qtPlaced;

  ObsBrowserDock({
    required this.uuid,
    required this.title,
    required this.url,
    this.desktop = true,
    this.qtPlaced = false,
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
    title: (j['title'] as String?) ?? tr('Panel'),
    url: (j['url'] as String?) ?? '',
    desktop: (j['desktop'] as bool?) ?? true,
    // Legacy Qt IDs are UUIDs. Flutter used a hexadecimal timestamp + "dock".
    qtPlaced:
        (j['qtPlaced'] as bool?) ??
        !((j['uuid'] as String?) ?? '').endsWith('dock'),
  );

  Map<String, dynamic> toJson() => {
    'uuid': uuid,
    'title': title,
    'url': url,
    'desktop': desktop,
    'qtPlaced': qtPlaced,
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
  String lastError;

  ObsMultistreamTarget({
    required this.id,
    required this.name,
    required this.server,
    required this.key,
    required this.bitrate,
    required this.vertical,
    this.active = false,
    this.reconnecting = false,
    this.lastError = '',
  });

  factory ObsMultistreamTarget.fromJson(Map<String, dynamic> j) =>
      ObsMultistreamTarget(
        id: (j['id'] as String?) ?? '',
        name: (j['name'] as String?) ?? tr('Destino'),
        server: (j['server'] as String?) ?? '',
        key: (j['key'] as String?) ?? '',
        bitrate: (j['bitrate'] as num?)?.toInt() ?? 4000,
        vertical: (j['vertical'] as bool?) ?? false,
        active: (j['active'] as bool?) ?? false,
        reconnecting: (j['reconnecting'] as bool?) ?? false,
        lastError: (j['lastError'] as String?) ?? '',
      );
}

class ObsVerticalStreamState {
  final bool configured;
  final String server;
  final String key;
  final int bitrate;
  final int res;
  final String scene;
  final List<String> sceneChoices;
  final List<String> independent;
  final List<String> mainScenes;
  final String program;
  final String resolved;
  final Map<String, String> links;
  final int fit;
  final bool showBugs;
  final String background;
  final Map<String, int> framing;
  final Map<String, dynamic> stats;
  bool get recording => stats['recording'] == true;
  bool get backtrack => stats['backtrack'] == true;
  bool get linked => fit == 4;
  final bool active;
  final bool reconnecting;
  final String lastError;

  const ObsVerticalStreamState({
    this.configured = false,
    this.server = '',
    this.key = '',
    this.bitrate = 3500,
    this.res = 0,
    this.scene = '',
    this.sceneChoices = const [],
    this.independent = const [],
    this.mainScenes = const [],
    this.program = '',
    this.resolved = '',
    this.links = const {},
    this.fit = 1,
    this.showBugs = false,
    this.background = '',
    this.framing = const {},
    this.stats = const {},
    this.active = false,
    this.reconnecting = false,
    this.lastError = '',
  });

  factory ObsVerticalStreamState.fromJson(
    Map<String, dynamic> j,
  ) => ObsVerticalStreamState(
    configured: (j['configured'] as bool?) ?? false,
    server: (j['server'] as String?) ?? '',
    key: (j['key'] as String?) ?? '',
    bitrate: (j['bitrate'] as num?)?.toInt() ?? 3500,
    res: (j['res'] as num?)?.toInt() ?? 0,
    scene: (j['scene'] as String?) ?? '',
    independent:
        (j['independent'] as List?)?.whereType<String>().toList() ?? const [],
    mainScenes:
        (j['mainScenes'] as List?)?.whereType<String>().toList() ?? const [],
    program: j['program'] as String? ?? '',
    resolved: (j['resolved'] ?? j['scene']) as String? ?? '',
    links: {
      for (final entry in (j['links'] as Map? ?? const {}).entries)
        if (entry.value is String) entry.key as String: entry.value as String,
    },
    fit: (j['fit'] as num?)?.toInt() ?? 1,
    showBugs: j['showBugs'] == true,
    background: j['background'] as String? ?? '',
    framing: {
      for (final key in [
        'cropX',
        'posX',
        'posY',
        'scale',
        'blur',
        'backtrackSecs',
      ])
        if (j[key] is num) key: (j[key] as num).toInt(),
    },
    stats: j['stats'] as Map<String, dynamic>? ?? const {},
    sceneChoices:
        (j['sceneChoices'] as List?)?.whereType<String>().toList() ?? const [],
    active: (j['active'] as bool?) ?? false,
    reconnecting: (j['reconnecting'] as bool?) ?? false,
    lastError: (j['lastError'] as String?) ?? '',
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

  factory ObsMultistreamState.fromJson(Map<String, dynamic> j) =>
      ObsMultistreamState(
        targets: ((j['targets'] as List?) ?? const [])
            .whereType<Map<String, dynamic>>()
            .map(ObsMultistreamTarget.fromJson)
            .toList(),
        vertical: (j['vertical'] is Map<String, dynamic>)
            ? ObsVerticalStreamState.fromJson(
                j['vertical'] as Map<String, dynamic>,
              )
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
  final bool video;
  final bool audio;
  final bool enabled;

  const ObsFilterItem({
    required this.name,
    required this.id,
    this.video = false,
    this.audio = false,
    required this.enabled,
  });

  factory ObsFilterItem.fromJson(Map<String, dynamic> j) => ObsFilterItem(
    name: (j['name'] as String?) ?? '',
    id: (j['id'] as String?) ?? '',
    video: (j['video'] as bool?) ?? false,
    audio: (j['audio'] as bool?) ?? false,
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
  static const MethodChannel _channel = MethodChannel(
    'org.obsandroid.port/studio',
  );
  static const EventChannel _vuEvents = EventChannel(
    'org.obsandroid.port/studio_vu',
  );

  static Map<String, ObsAudioLevel> parseAudioLevels(String? raw) {
    if (raw == null || raw.isEmpty) return const {};
    try {
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) {
        final out = <String, ObsAudioLevel>{};
        decoded.forEach((k, v) {
          if (v is List && v.length >= 4) {
            out[k] = ObsAudioLevel(
              magL: (v[0] as num?)?.toDouble() ?? -60.0,
              magR: (v[1] as num?)?.toDouble() ?? -60.0,
              peakL: (v[2] as num?)?.toDouble() ?? -60.0,
              peakR: (v[3] as num?)?.toDouble() ?? -60.0,
            );
          }
        });
        return out;
      }
    } catch (_) {}
    return const {};
  }

  /// Push stream of audio VU levels from native Android (zero 90 ms polling overhead).
  Stream<Map<String, ObsAudioLevel>> get audioLevelsStream => _vuEvents
      .receiveBroadcastStream()
      .map((event) => parseAudioLevels(event is String ? event : null));

  Future<ObsStudioState> getState({
    bool includeSceneDetails = true,
    ObsStudioState? previous,
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('getState', {
        'includeSceneDetails': includeSceneDetails,
      });
      if (raw == null || raw.isEmpty) {
        return const ObsStudioState(connected: false);
      }
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) {
        final next = ObsStudioState.fromJson(
          decoded,
          previous: includeSceneDetails && !decoded.containsKey('sources')
              ? null
              : previous,
        );
        // A remote action can select a different scene between full snapshots.
        // Fetch its source geometry before publishing the new selection.
        if (!includeSceneDetails &&
            (previous == null ||
                next.sceneSelection != previous.sceneSelection) &&
            !decoded.containsKey('sources')) {
          return await getState(previous: previous);
        }
        return next;
      }
    } catch (_) {}
    return const ObsStudioState(connected: false);
  }

  Future<ObsActionResult> executeAction(Map<String, dynamic> action) async {
    try {
      final raw = await _channel.invokeMethod<String>('executeAction', {
        'json': jsonEncode(action),
      });
      if (raw == null || raw.isEmpty) return const ObsActionResult(ok: false);
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) {
        return ObsActionResult(
          ok: decoded['ok'] == true,
          error: (decoded['error'] as String?) ?? '',
        );
      }
    } on PlatformException catch (e) {
      return ObsActionResult(ok: false, error: e.message ?? e.code);
    } catch (e) {
      return ObsActionResult(ok: false, error: e.toString());
    }
    return ObsActionResult(ok: false, error: tr('Respuesta vacía del motor'));
  }

  Future<Map<String, dynamic>> getGraphicsState() async {
    try {
      final raw = await _channel.invokeMethod<String>('graphicsGetState');
      if (raw == null || raw.isEmpty) return const {};
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) return decoded;
    } catch (_) {}
    return const {};
  }

  Future<Map<String, dynamic>> executeGraphicsAction(
    Map<String, dynamic> action,
  ) async {
    try {
      final raw = await _channel.invokeMethod<String>('graphicsExecuteAction', {
        'json': jsonEncode(action),
      });
      if (raw == null || raw.isEmpty) return const {'ok': false};
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) return decoded;
    } on PlatformException catch (e) {
      return {'ok': false, 'message': e.message ?? e.code};
    } catch (e) {
      return {'ok': false, 'message': e.toString()};
    }
    return {'ok': false, 'message': tr('Sin respuesta de SRT')};
  }

  Future<String?> pickGraphicsLogo() async {
    try {
      return await _channel.invokeMethod<String>('pickGraphicsLogo');
    } catch (_) {}
    return null;
  }

  Future<({String path, String name})?> pickFile({
    List<String> extensions = const [],
  }) async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('pickFile', {
        'extensions': extensions,
      });
      if (raw is Map &&
          raw['path'] is String &&
          (raw['path'] as String).isNotEmpty) {
        return (
          path: raw['path'] as String,
          name: (raw['name'] as String?) ?? '',
        );
      }
    } catch (_) {}
    return null;
  }

  Future<({bool ok, String message})> installNdiRuntime(String path) async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('installNdiRuntime', {
        'path': path,
      });
      if (raw is Map) {
        return (
          ok: raw['ok'] == true,
          message: (raw['message'] as String?) ?? '',
        );
      }
    } catch (_) {}
    return (ok: false, message: tr('No se pudo instalar el runtime NDI.'));
  }

  Future<List<String>> getGraphicsBibleBooks() async {
    try {
      final raw = await _channel.invokeMethod<String>('graphicsGetBibleBooks');
      if (raw == null || raw.isEmpty) return const [];
      final decoded = jsonDecode(raw);
      if (decoded is List) {
        return decoded.map((value) => value.toString()).toList(growable: false);
      }
    } catch (_) {}
    return const [];
  }

  Future<List<Map<String, dynamic>>> searchGraphicsBible(String query) async {
    try {
      final raw = await _channel.invokeMethod<String>('graphicsSearchBible', {
        'query': query,
      });
      if (raw == null || raw.isEmpty) return const [];
      final decoded = jsonDecode(raw);
      if (decoded is List) {
        return decoded.whereType<Map<String, dynamic>>().toList(
          growable: false,
        );
      }
    } catch (_) {}
    return const [];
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
      final raw = await _channel.invokeMethod<String>('saveSettings', {
        'json': jsonEncode(settings.toJson()),
      });
      if (raw == null || raw.isEmpty) return false;
      final decoded = jsonDecode(raw);
      return decoded is Map<String, dynamic> && decoded['ok'] == true;
    } catch (_) {
      return false;
    }
  }

  Future<bool> openGraphicsDriverSettings() async {
    try {
      return await _channel.invokeMethod<bool>('openGraphicsDriverSettings') ??
          false;
    } on PlatformException {
      return false;
    } on MissingPluginException {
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

  Future<void> triggerVtuberGesture(
    String gestureId, {
    int durationMs = 4500,
  }) async {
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

  Future<String?> pickRecordingDirectory() =>
      _channel.invokeMethod<String>('pickRecordingDirectory');

  Future<void> switchToDesktop() async {
    await _channel.invokeMethod<void>('switchToQt');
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

  Future<String> getLanguage() async {
    try {
      final lang = await _channel.invokeMethod<String>('getLanguage');
      if (lang != null && lang.isNotEmpty) return lang;
    } catch (_) {}
    return 'es-ES';
  }

  Future<String> setLanguage(String language) async {
    try {
      final res = await _channel.invokeMethod<String>('setLanguage', {
        'language': language,
      });
      if (res != null && res.isNotEmpty) return res;
    } catch (_) {}
    return language;
  }

  Future<
    ({
      String tcTheme,
      bool operatorDock,
      int previewMaxEdge,
      bool hotkeysEnabled,
      String language,
    })
  >
  uiPrefs({
    String? tcTheme,
    bool? operatorDock,
    int? previewMaxEdge,
    bool? hotkeysEnabled,
    String? language,
  }) async {
    try {
      final raw = await _channel.invokeMapMethod<String, dynamic>('uiPrefs', {
        'tcTheme': ?tcTheme,
        'operatorDock': ?operatorDock,
        'previewMaxEdge': ?previewMaxEdge,
        'hotkeysEnabled': ?hotkeysEnabled,
        'language': ?language,
      });
      if (raw != null) {
        final rawEdge = (raw['previewMaxEdge'] as num?)?.toInt();
        return (
          tcTheme: (raw['tcTheme'] as String?) ?? 'dark',
          operatorDock: (raw['operatorDock'] as bool?) ?? true,
          previewMaxEdge: rawEdge ?? (previewMaxEdge ?? 1920),
          hotkeysEnabled:
              (raw['hotkeysEnabled'] as bool?) ?? (hotkeysEnabled ?? true),
          language: (raw['language'] as String?) ?? (language ?? 'es-ES'),
        );
      }
    } catch (_) {}
    return (
      tcTheme: tcTheme ?? 'dark',
      operatorDock: operatorDock ?? true,
      previewMaxEdge: previewMaxEdge ?? 1920,
      hotkeysEnabled: hotkeysEnabled ?? true,
      language: language ?? 'es-ES',
    );
  }

  Future<void> requestScreenCapture() async {
    await _channel.invokeMethod<void>('requestScreenCapture');
  }

  Future<void> openWebRemoteQr() async {
    try {
      await _channel.invokeMethod<void>('openWebRemoteQr');
    } catch (_) {}
  }

  Future<void> focusCamera(double normX, double normY) async {
    try {
      await _channel.invokeMethod<void>('focusCamera', {
        'x': normX,
        'y': normY,
      });
    } catch (_) {}
  }

  Future<({bool ok, String message})> exportStudioBackup({
    bool includeStreamKeys = false,
  }) async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('exportStudioBackup', {
        'includeStreamKeys': includeStreamKeys,
      });
      if (raw is Map) {
        return (
          ok: (raw['ok'] as bool?) ?? false,
          message: (raw['message'] as String?) ?? tr('Operación finalizada.'),
        );
      }
    } catch (e) {
      return (
        ok: false,
        message: tr('Error al exportar backup: {error}', {'error': e}),
      );
    }
    return (ok: false, message: tr('No se pudo completar la exportación.'));
  }

  Future<({bool ok, String message})> importStudioBackup() async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('importStudioBackup');
      if (raw is Map) {
        return (
          ok: (raw['ok'] as bool?) ?? false,
          message: (raw['message'] as String?) ?? tr('Operación finalizada.'),
        );
      }
    } catch (e) {
      return (
        ok: false,
        message: tr('Error al importar backup: {error}', {'error': e}),
      );
    }
    return (ok: false, message: tr('No se pudo completar la importación.'));
  }

  Future<List<Map<String, dynamic>>> getOnDemandModules() async {
    try {
      final raw = await _channel.invokeMethod<String>('getOnDemandModules');
      if (raw != null && raw.isNotEmpty) {
        final decoded = jsonDecode(raw);
        if (decoded is List) {
          return decoded
              .whereType<Map>()
              .map((e) => Map<String, dynamic>.from(e))
              .toList();
        }
      }
    } catch (_) {}
    return const [];
  }

  Future<({bool ok, String message})> installOnDemandModule(
    String moduleId,
  ) async {
    try {
      final raw = await _channel.invokeMethod<dynamic>(
        'installOnDemandModule',
        {'moduleId': moduleId},
      );
      if (raw is Map) {
        return (
          ok: (raw['ok'] as bool?) ?? false,
          message: (raw['message'] as String?) ?? tr('Operación completada.'),
        );
      }
    } catch (e) {
      return (
        ok: false,
        message: tr('No se pudo descargar el módulo: {error}', {'error': e}),
      );
    }
    return (ok: false, message: tr('No se pudo descargar el módulo.'));
  }

  Future<void> toggleFloatingOverlay() async {
    try {
      await _channel.invokeMethod<void>('toggleFloatingOverlay');
    } catch (_) {}
  }

  Future<void> openFloatingChat() async {
    try {
      await _channel.invokeMethod<void>('openFloatingChat');
    } catch (_) {}
  }

  Future<void> openPictureInPicture({int mode = 0}) async {
    try {
      await _channel.invokeMethod<void>('openPictureInPicture', {'mode': mode});
    } catch (_) {}
  }

  Future<({String path, bool isVideo})?> pickBugMedia() async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('pickBugMedia');
      if (raw is Map &&
          raw['path'] is String &&
          (raw['path'] as String).isNotEmpty) {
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
      return (await _channel.invokeMethod<bool>('saveBrowserDocks', {
            'json': encoded,
          })) ??
          false;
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

  Future<bool> browserDockBounds(
    int id,
    int x,
    int y,
    int w,
    int h,
    bool visible,
  ) async {
    try {
      await _channel.invokeMethod<void>('browserDockBounds', {
        'id': id,
        'x': x,
        'y': y,
        'w': w,
        'h': h,
        'visible': visible,
      });
      return true;
    } catch (_) {
      return false;
    }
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
      await _channel.invokeMethod<void>('browserDockSuspend', {
        'suspended': suspended,
      });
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

  Future<ObsActionResult> multistreamAction(
    Map<String, dynamic> payload,
  ) async {
    try {
      final raw = await _channel.invokeMethod<String>('multistreamAction', {
        'json': jsonEncode(payload),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) {
          return ObsActionResult(
            ok: (d['ok'] as bool?) ?? false,
            error: (d['error'] as String?) ?? '',
          );
        }
      }
    } on PlatformException catch (e) {
      return ObsActionResult(ok: false, error: e.message ?? e.code);
    } catch (e) {
      return ObsActionResult(ok: false, error: e.toString());
    }
    return ObsActionResult(ok: false, error: tr('Respuesta vacía del motor'));
  }

  Future<({List<ObsTypeEntry> sources, List<ObsTypeEntry> filters})>
  getCatalog() async {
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

  Future<Map<String, dynamic>> sceneSourceAction(
    Map<String, dynamic> payload,
  ) async {
    try {
      final raw = await _channel.invokeMethod<String>('sceneSourceAction', {
        'json': jsonEncode(payload),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return {'ok': false};
  }

  Future<List<Map<String, dynamic>>> getProperties(
    String sourceName, {
    String filterName = '',
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('getProperties', {
        'source': sourceName,
        'filter': filterName,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic> && d['properties'] is List) {
          return (d['properties'] as List)
              .whereType<Map<String, dynamic>>()
              .toList();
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
        if (d is Map<String, dynamic> &&
            d['ok'] == true &&
            d['properties'] is List) {
          return (d['properties'] as List)
              .whereType<Map<String, dynamic>>()
              .toList();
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
          return (d['properties'] as List)
              .whereType<Map<String, dynamic>>()
              .toList();
        }
      }
    } catch (_) {}
    return null;
  }

  Future<List<ObsFilterItem>> getFilters(String sourceName) async {
    try {
      final raw = await _channel.invokeMethod<String>('getFilters', {
        'source': sourceName,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is List) {
          return d
              .whereType<Map<String, dynamic>>()
              .map(ObsFilterItem.fromJson)
              .toList();
        }
      }
    } catch (_) {}
    return [];
  }

  Future<Map<String, dynamic>> filterAction(
    Map<String, dynamic> payload,
  ) async {
    try {
      final raw = await _channel.invokeMethod<String>('filterAction', {
        'json': jsonEncode(payload),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return {'ok': false};
  }

  Future<int?> attachStudioPreview({
    int width = 960,
    int height = 540,
    String? verticalScene,
  }) async {
    try {
      return await _channel.invokeMethod<int>('attachStudioPreview', {
        'verticalScene': ?verticalScene,
        'width': width,
        'height': height,
      });
    } catch (_) {
      return null;
    }
  }

  Future<void> detachStudioPreview() async {
    try {
      await _channel.invokeMethod<void>('detachStudioPreview');
    } catch (_) {}
  }

  Future<int?> attachMultiview({
    required int width,
    required int height,
    required List<String> scenes,
  }) async {
    try {
      return await _channel.invokeMethod<int>('attachMultiview', {
        'width': width,
        'height': height,
        'scenes': scenes,
      });
    } catch (_) {
      return null;
    }
  }

  Future<void> detachMultiview() async {
    try {
      await _channel.invokeMethod<void>('detachMultiview');
    } catch (_) {}
  }

  Future<void> setSafeLockMode({
    required bool locked,
    required bool dimScreen,
  }) async {
    try {
      await _channel.invokeMethod<void>('setSafeLockMode', {
        'locked': locked,
        'dimScreen': dimScreen,
      });
    } catch (_) {}
  }

  Future<Map<String, ObsAudioLevel>> getAudioLevels() async {
    try {
      final raw = await _channel.invokeMethod<String>('getAudioLevels');
      return parseAudioLevels(raw);
    } catch (_) {}
    return const {};
  }

  Future<
    ({
      String current,
      List<ObsSceneCollection> collections,
      List<ObsSceneTemplate> templates,
    })
  >
  getCollections() async {
    try {
      final raw = await _channel.invokeMethod<String>('getCollections');
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) {
          final cur = (d['current'] as String?) ?? '';
          final list = <ObsSceneCollection>[];
          if (d['collections'] is List) {
            for (final e in (d['collections'] as List)) {
              if (e is Map &&
                  e['name'] is String &&
                  (e['name'] as String).isNotEmpty) {
                final name = e['name'] as String;
                final id = e['id'];
                list.add((
                  id: id is String && id.isNotEmpty ? id : name,
                  name: name,
                ));
              } else if (e is String && e.isNotEmpty) {
                list.add((id: e, name: e));
              }
            }
          }
          final templates = <ObsSceneTemplate>[];
          final catalog = d['templates'];
          if (catalog is List) {
            for (final entry in catalog) {
              if (entry is! Map) continue;
              final id = entry['id'];
              final name = entry['name'];
              final description = entry['description'];
              if (id is String &&
                  id.isNotEmpty &&
                  name is String &&
                  name.isNotEmpty) {
                templates.add((
                  id: id,
                  name: name,
                  description: description is String ? description : '',
                ));
              }
            }
          }
          return (current: cur, collections: list, templates: templates);
        }
      }
    } catch (_) {}
    return (
      current: '',
      collections: <ObsSceneCollection>[],
      templates: <ObsSceneTemplate>[],
    );
  }

  // ============================================================================
  // OBS PC REMOTE CONTROL (obs-websocket v5 client)
  // ============================================================================

  Future<Map<String, dynamic>> pcRemoteGetSavedConfig() async {
    try {
      final raw = await _channel.invokeMethod<String>('pcRemoteGetSavedConfig');
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return {'host': '', 'port': 4455, 'password': '', 'recent': <dynamic>[]};
  }

  Future<Map<String, dynamic>> pcRemoteConnect({
    required String host,
    int port = 4455,
    String password = '',
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('pcRemoteConnect', {
        'host': host,
        'port': port,
        'password': password,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (e) {
      return {'ok': false, 'connected': false, 'error': '$e'};
    }
    return {
      'ok': false,
      'connected': false,
      'error': tr('Sin respuesta del cliente PC'),
    };
  }

  Future<void> pcRemoteDisconnect() async {
    try {
      await _channel.invokeMethod<String>('pcRemoteDisconnect');
    } catch (_) {}
  }

  Future<Map<String, dynamic>> pcRemoteGetState({String scene = ''}) async {
    try {
      final raw = await _channel.invokeMethod<String>('pcRemoteGetState', {
        'scene': scene,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (e) {
      return {'ok': false, 'connected': false, 'error': '$e'};
    }
    return {'ok': false, 'connected': false};
  }

  Future<Uint8List?> pcRemoteGetScreenshotBytes(
    String sourceName, {
    int width = 1280,
    int height = 0,
    int quality = 88,
  }) async {
    try {
      return await _channel.invokeMethod<Uint8List>(
        'pcRemoteGetScreenshotBytes',
        {
          'source': sourceName,
          'width': width,
          'height': height,
          'quality': quality,
        },
      );
    } catch (_) {}
    return null;
  }

  Future<String?> pcRemoteGetScreenshot(
    String sourceName, {
    int width = 1280,
    int height = 0,
    int quality = 88,
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('pcRemoteGetScreenshot', {
        'source': sourceName,
        'width': width,
        'height': height,
        'quality': quality,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic> && d['ok'] == true) {
          final b64 = d['imageBase64'];
          if (b64 is String && b64.isNotEmpty) return b64;
        }
      }
    } catch (_) {}
    return null;
  }

  Future<Map<String, dynamic>> pcRemoteAction(
    Map<String, dynamic> payload,
  ) async {
    try {
      final raw = await _channel.invokeMethod<String>('pcRemoteAction', {
        'json': jsonEncode(payload),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (e) {
      return {'ok': false, 'error': '$e'};
    }
    return {'ok': false, 'error': tr('Error de acción PC')};
  }

  Future<Map<String, dynamic>> pcRemoteGetFilters(String sourceName) async {
    try {
      final raw = await _channel.invokeMethod<String>('pcRemoteGetFilters', {
        'source': sourceName,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (e) {
      return {'ok': false, 'error': '$e'};
    }
    return {'ok': false, 'filters': <dynamic>[], 'availableKinds': <dynamic>[]};
  }

  Future<Map<String, dynamic>> pcRemoteGetFilterDetail(
    String sourceName,
    String filterName, {
    String kind = '',
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>(
        'pcRemoteGetFilterDetail',
        {'source': sourceName, 'filter': filterName, 'kind': kind},
      );
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (e) {
      return {'ok': false, 'error': '$e'};
    }
    return {'ok': false};
  }

  Future<Map<String, dynamic>> pcRemoteFilterAction(
    Map<String, dynamic> payload,
  ) async {
    try {
      final raw = await _channel.invokeMethod<String>('pcRemoteFilterAction', {
        'json': jsonEncode(payload),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (e) {
      return {'ok': false, 'error': '$e'};
    }
    return {'ok': false};
  }

  Future<Map<String, dynamic>> mobilePolicy([String? profile]) async {
    final raw = await _channel.invokeMethod<String>('mobilePolicy', {
      'profile': ?profile,
    });
    return jsonDecode(raw ?? '{}') as Map<String, dynamic>;
  }

  Future<bool> oneHand([bool? enabled]) async =>
      await _channel.invokeMethod<bool>('oneHand', {'enabled': ?enabled}) ??
      false;

  Future<List<Map<String, dynamic>>> sourceTimings(bool enabled) async {
    final raw = await _channel.invokeMethod<String>('sourceTimings', {
      'enabled': enabled,
    });
    return (jsonDecode(raw ?? '[]') as List)
        .cast<Map<String, dynamic>>()
        .toList();
  }

  Future<Map<String, dynamic>> getDiagnostics() async {
    try {
      final raw = await _channel.invokeMethod<String>('getDiagnostics');
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return const {};
  }

  Future<({bool ok, String message})> shareDiagnosticLog() async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('shareDiagnosticLog');
      if (raw is Map) {
        return (
          ok: raw['ok'] == true,
          message:
              (raw['message'] as String?) ??
              tr('Log de diagnóstico listo para compartir.'),
        );
      }
    } on PlatformException catch (e) {
      return (
        ok: false,
        message: e.message ?? tr('No se pudo compartir el log de diagnóstico.'),
      );
    } catch (e) {
      return (ok: false, message: e.toString());
    }
    return (ok: false, message: tr('No se pudo compartir el log de diagnóstico.'));
  }

  Future<({bool ok, String message})> saveDiagnosticLog() async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('saveDiagnosticLog');
      if (raw is Map) {
        return (
          ok: raw['ok'] == true,
          message:
              (raw['message'] as String?) ?? tr('Log de diagnóstico guardado.'),
        );
      }
    } on PlatformException catch (e) {
      return (
        ok: false,
        message: e.message ?? tr('No se pudo guardar el log de diagnóstico.'),
      );
    } catch (e) {
      return (ok: false, message: e.toString());
    }
    return (ok: false, message: tr('No se pudo guardar el log de diagnóstico.'));
  }

  Future<void> pickCubismCore() async {
    try {
      await _channel.invokeMethod<bool>('pickCubismCore');
    } catch (_) {}
  }

  Future<Map<String, dynamic>> replayAction(
    String op, {
    String source = '__PROGRAM__',
    int maxSec = 30,
    int clipSec = 15,
    int bitrateKbps = 4500,
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('replayAction', {
        'op': op,
        'source': source,
        'maxSec': maxSec,
        'clipSec': clipSec,
        'bitrateKbps': bitrateKbps,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } on PlatformException catch (e) {
      return {'ok': false, 'message': e.message ?? e.code};
    } catch (e) {
      return {'ok': false, 'message': e.toString()};
    }
    return {'ok': false, 'message': tr('Sin respuesta de SRT')};
  }

  Future<Map<String, dynamic>> isoAction(
    String op, {
    Map<String, dynamic>? config,
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('isoAction', {
        'op': op,
        if (config != null) 'configJson': jsonEncode(config),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } on PlatformException catch (e) {
      return {'ok': false, 'message': e.message ?? e.code};
    } catch (e) {
      return {'ok': false, 'message': e.toString()};
    }
    return {'ok': false, 'message': tr('Sin respuesta de SRT')};
  }

  Future<Map<String, dynamic>> srtAction(
    String op, {
    String mode = 'caller',
    String host = '',
    int port = 9999,
    int latencyMs = 250,
    String streamId = '',
    String passphrase = '',
    int bitrateKbps = 3500,
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('srtAction', {
        'op': op,
        'mode': mode,
        'host': host,
        'port': port,
        'latencyMs': latencyMs,
        'streamId': streamId,
        'passphrase': passphrase,
        'bitrateKbps': bitrateKbps,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } on PlatformException catch (e) {
      return {'ok': false, 'message': e.message ?? e.code};
    } catch (e) {
      return {'ok': false, 'message': e.toString()};
    }
    return {'ok': false, 'message': tr('Sin respuesta de SRT')};
  }

  Future<Map<String, dynamic>> ndiAction(
    String op, {
    String name = 'OBS Android',
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('ndiAction', {
        'op': op,
        'name': name,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } on PlatformException catch (e) {
      return {'ok': false, 'message': e.message ?? e.code};
    } catch (e) {
      return {'ok': false, 'message': e.toString()};
    }
    return {'ok': false, 'message': tr('Sin respuesta de SRT')};
  }

  Future<Map<String, dynamic>> hdmiAction(
    String op, {
    int displayId = -1,
  }) async {
    try {
      final raw = await _channel.invokeMethod<String>('hdmiAction', {
        'op': op,
        'displayId': displayId,
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return const {'ok': false, 'displays': <dynamic>[]};
  }

  Future<Map<String, dynamic>> ptzGetState() async {
    try {
      final raw = await _channel.invokeMethod<String>('ptzGetState');
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return const {};
  }

  Future<Map<String, dynamic>> ptzAction(Map<String, dynamic> payload) async {
    try {
      final raw = await _channel.invokeMethod<String>('ptzAction', {
        'json': jsonEncode(payload),
      });
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } on PlatformException catch (e) {
      return {'ok': false, 'message': e.message ?? e.code};
    } catch (e) {
      return {'ok': false, 'message': e.toString()};
    }
    return {'ok': false, 'message': tr('Sin respuesta de SRT')};
  }

  Future<Map<String, dynamic>> remuxRecording() async {
    try {
      final res = await _channel.invokeMethod<dynamic>('remuxRecording');
      if (res is Map) return Map<String, dynamic>.from(res);
    } on PlatformException catch (e) {
      return {'ok': false, 'message': e.message ?? e.code};
    } catch (e) {
      return {'ok': false, 'message': e.toString()};
    }
    return {'ok': false, 'message': tr('No se pudo iniciar el Remux.')};
  }

  Future<Map<String, dynamic>> getEncoderCapabilities() async {
    try {
      final raw = await _channel.invokeMethod<String>('getEncoderCapabilities');
      if (raw != null && raw.isNotEmpty) {
        final d = jsonDecode(raw);
        if (d is Map<String, dynamic>) return d;
      }
    } catch (_) {}
    return const {};
  }

  Future<String> getHlsBaseUrl() async {
    try {
      final url = await _channel.invokeMethod<String>('getHlsBaseUrl');
      if (url != null) return url;
    } catch (_) {}
    return '';
  }

  Future<String> consumeQuickAction() async {
    try {
      final qa = await _channel.invokeMethod<String>('consumeQuickAction');
      if (qa != null) return qa;
    } catch (_) {}
    return '';
  }
}

/// Zero-allocation structural hash for scene-detail diffing (avoids full jsonEncode on UI thread).
String _hashJsonDetails(Map<String, dynamic> j, List<String> keys) {
  int h1 = 0x811c9dc5;
  int h2 = 0x9e3779b9;
  void mix(int v) {
    h1 = ((h1 ^ v) * 0x01000193) & 0x7fffffff;
    h2 = ((h2 ^ (v + 0x9e3779b9)) * 0x27d4eb2d) & 0x7fffffff;
  }
  void walk(dynamic val) {
    if (val == null) {
      mix(0x11);
    } else if (val is bool) {
      mix(val ? 0x21 : 0x22);
    } else if (val is num) {
      mix(val.hashCode);
    } else if (val is String) {
      mix(0x31);
      mix(val.length);
      mix(val.hashCode);
    } else if (val is List) {
      mix(0x41);
      mix(val.length);
      for (final item in val) {
        walk(item);
      }
    } else if (val is Map) {
      mix(0x51);
      mix(val.length);
      for (final entry in val.entries) {
        mix(entry.key.hashCode);
        walk(entry.value);
      }
    } else {
      mix(val.hashCode);
    }
  }
  for (final k in keys) {
    mix(k.hashCode);
    walk(j[k]);
  }
  return '${h1.toRadixString(16)}:${h2.toRadixString(16)}';
}
