// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:obs_flutter_ui/services/obs_bridge.dart';
import 'package:obs_flutter_ui/services/stream_platforms.dart';
import 'package:obs_flutter_ui/theme/tc_theme.dart';
import 'package:obs_flutter_ui/widgets/studio_pro_widgets.dart';
import 'package:obs_flutter_ui/widgets/studio_sheets.dart';
import 'package:obs_flutter_ui/widgets/tc_controls.dart';
import 'package:obs_flutter_ui/widgets/vertical_editor.dart';

void main() {
  testWidgets(
    'TcStreamStatusOverlay renders AIMD health telemetry and Pro Camera Quick Bar',
    (tester) async {
      final cam = const ObsSourceItem(
        id: 7,
        name: 'Cámara (Android)',
        kind: 'android_camera',
        cameraZoom: 1.0,
        cameraEv: 1,
        cameraStab: true,
        cameraAeLock: false,
        cameraTorch: false,
        visible: true,
        locked: true,
        w: 1920,
        h: 1080,
      );
      final state = ObsStudioState(
        connected: true,
        streaming: true,
        fps: 30,
        baseW: 1920,
        baseH: 1080,
        streamBitrateKbps: 4200,
        adaptiveBitrateKbps: 3100,
        streamCongestion: 0.45,
        streamHealth: 1,
        droppedFrames: 5,
        sources: [cam],
      );

      Map<String, dynamic>? lastPatch;
      var resetAfCalled = false;

      await tester.pumpWidget(
        MaterialApp(
          theme: ThemeData.dark(),
          home: Scaffold(
            body: Stack(
              children: [
                TcStreamStatusOverlay(
                  state: state,
                  extraActiveStreams: 0,
                  onTapStats: () {},
                  cameraZoom: 1.0,
                  activeCamera: cam,
                  cameraProBarOpen: true,
                  onToggleCameraProBar: () {},
                  onCameraQuickControl: (p) => lastPatch = p,
                  onResetAutoFocus: () => resetAfCalled = true,
                ),
              ],
            ),
          ),
        ),
      );

      expect(find.textContaining('AIMD 3100k'), findsOneWidget);
      expect(find.text('5 drop'), findsOneWidget);
      expect(find.byKey(const ValueKey('camera-pro-quick-bar')), findsOneWidget);
      expect(find.text('+1'), findsOneWidget);

      await tester.tap(find.text('2x'));
      await tester.pump();
      expect(lastPatch, equals({'zoom': 2.0}));

      await tester.tap(find.text('AE Lock'));
      await tester.pump();
      expect(lastPatch, equals({'aeLock': true}));

      await tester.tap(find.text('Luz'));
      await tester.pump();
      expect(lastPatch, equals({'torch': true}));

      await tester.tap(find.text('AF'));
      await tester.pump();
      expect(resetAfCalled, isTrue);
    },
  );

  testWidgets(
    'TcStreamStatusOverlay hides camera Zoom and PRO badges in Studio Mode',
    (tester) async {
      final cam = const ObsSourceItem(
        id: 7,
        name: 'Cámara (Android)',
        kind: 'android_camera',
        cameraZoom: 2.0,
        visible: true,
        locked: true,
        w: 1920,
        h: 1080,
      );

      Widget buildOverlay(bool studioMode) => MaterialApp(
        theme: ThemeData.dark(),
        home: Scaffold(
          body: Stack(
            children: [
              TcStreamStatusOverlay(
                state: ObsStudioState(
                  connected: true,
                  studioMode: studioMode,
                  fps: 30,
                  baseW: 1920,
                  baseH: 1080,
                  sources: [cam],
                ),
                extraActiveStreams: 0,
                onTapStats: () {},
                cameraZoom: 2.0,
                activeCamera: cam,
                cameraProBarOpen: true,
                onToggleCameraProBar: () {},
                onCameraQuickControl: (_) {},
                onResetAutoFocus: () {},
              ),
            ],
          ),
        ),
      );

      await tester.pumpWidget(buildOverlay(false));
      expect(find.byKey(const ValueKey('camera-zoom-indicator')), findsOneWidget);
      expect(find.byKey(const ValueKey('camera-pro-toggle')), findsOneWidget);
      expect(find.byKey(const ValueKey('camera-pro-quick-bar')), findsOneWidget);

      await tester.pumpWidget(buildOverlay(true));
      expect(find.byKey(const ValueKey('camera-zoom-indicator')), findsNothing);
      expect(find.byKey(const ValueKey('camera-pro-toggle')), findsNothing);
      expect(find.byKey(const ValueKey('camera-pro-quick-bar')), findsNothing);
    },
  );

  testWidgets(
    'CanvasTransformOverlay triggers tap-to-focus with reticle on locked camera',
    (tester) async {
      final cam = const ObsSourceItem(
        id: 42,
        name: 'Cámara (Android)',
        kind: 'android_camera',
        visible: true,
        locked: true,
        x: 0,
        y: 0,
        w: 1920,
        h: 1080,
      );
      int? focusedId;
      double? focusX;
      double? focusY;

      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SizedBox(
              width: 400,
              height: 225,
              child: CanvasTransformOverlay(
                sources: [cam],
                baseW: 1920,
                baseH: 1080,
                selectedId: null,
                onSelect: (_) {},
                onTransformDelta: (_, _, _, _, _) async {},
                onCameraFocus: (id, nx, ny) async {
                  focusedId = id;
                  focusX = nx;
                  focusY = ny;
                },
              ),
            ),
          ),
        ),
      );

      await tester.tapAt(const Offset(200, 112.5));
      await tester.pump();

      expect(focusedId, 42);
      expect(focusX, closeTo(0.5, 0.05));
      expect(focusY, closeTo(0.5, 0.05));
      expect(find.byKey(const ValueKey('camera-focus-reticle')), findsOneWidget);

      // Reticle clears after timeout
      await tester.pump(const Duration(milliseconds: 1400));
      expect(find.byKey(const ValueKey('camera-focus-reticle')), findsNothing);
    },
  );

  test('ObsStudioState and ObsAudioChannel parse new telemetry and vocalPro fields', () {
    final st = ObsStudioState.fromJson({
      'streaming': true,
      'streamBitrateKbps': 3600,
      'adaptiveBitrateKbps': 2800,
      'streamCongestion': 0.55,
      'thermalTier': 2,
      'streamHealth': 1,
      'audio': [
        {
          'name': 'Micrófono',
          'volume': 0.9,
          'muted': false,
          'syncOffsetMs': 120,
          'vocalPro': true,
        },
      ],
      'sources': [
        {
          'id': 1,
          'name': 'Cámara (Android)',
          'kind': 'android_camera',
          'cameraZoom': 2.0,
          'cameraEv': -2,
          'cameraStab': true,
          'cameraAeLock': true,
          'cameraTorch': true,
          'visible': true,
          'locked': true,
        },
      ],
    });
    expect(st.adaptiveBitrateKbps, 2800);
    expect(st.streamCongestion, closeTo(0.55, 1e-6));
    expect(st.thermalTier, 2);
    expect(st.streamHealth, 1);
    expect(st.audio.single.vocalPro, isTrue);
    expect(st.audio.single.syncOffsetMs, 120);
    expect(st.sources.single.cameraEv, -2);
    expect(st.sources.single.cameraStab, isTrue);
    expect(st.sources.single.cameraAeLock, isTrue);
    expect(st.sources.single.cameraTorch, isTrue);
  });

  testWidgets(
    'showDynamicPropertiesSheet renders VLC media controls and editable_list playlist',
    (tester) async {
      const channel = MethodChannel('org.obsandroid.port/studio');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final recordedActions = <Map<String, dynamic>>[];
      Map<String, dynamic>? updatedValues;

      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'getProperties':
            return jsonEncode({
              'sourceName': 'VLC Video',
              'typeId': 'vlc_source',
              'properties': [
                {
                  'name': '__media_controls__',
                  'label': 'Controles de reproducción',
                  'type': 'media_controls',
                  'hasPlaylist': true,
                  'enabled': true,
                },
                {
                  'name': 'playlist',
                  'label': 'Lista de reproducción',
                  'type': 'editable_list',
                  'listType': 'files_and_urls',
                  'enabled': true,
                  'value': [
                    {
                      'value': '/storage/videos/intro.mp4',
                      'selected': false,
                      'hidden': false,
                    },
                  ],
                },
              ],
            });
          case 'updateProperties':
            updatedValues = jsonDecode(call.arguments['values'] as String)
                as Map<String, dynamic>;
            return jsonEncode({
              'ok': true,
              'properties': [
                {
                  'name': '__media_controls__',
                  'label': 'Controles de reproducción',
                  'type': 'media_controls',
                  'hasPlaylist': true,
                  'enabled': true,
                },
                {
                  'name': 'playlist',
                  'label': 'Lista de reproducción',
                  'type': 'editable_list',
                  'listType': 'files_and_urls',
                  'enabled': true,
                  'value': updatedValues!['playlist'],
                },
              ],
            });
          case 'executeAction':
            recordedActions.add(
              jsonDecode(call.arguments['json'] as String)
                  as Map<String, dynamic>,
            );
            return '{"ok":true}';
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

      final bridge = ObsBridge();
      final palette = TcThemeController.instance.obsPalette;

      await tester.pumpWidget(
        MaterialApp(
          theme: ThemeData.dark(),
          home: Builder(
            builder: (ctx) => Scaffold(
              body: ElevatedButton(
                onPressed: () => showDynamicPropertiesSheet(
                  context: ctx,
                  bridge: bridge,
                  palette: palette,
                  sourceName: 'VLC Video',
                ),
                child: const Text('Abrir'),
              ),
            ),
          ),
        ),
      );

      await tester.tap(find.text('Abrir'));
      await tester.pumpAndSettle();

      expect(find.byKey(const ValueKey('media-controls-bar')), findsOneWidget);
      expect(
        find.byKey(const ValueKey('editable-list-playlist')),
        findsOneWidget,
      );
      expect(find.text('intro.mp4'), findsOneWidget);

      await tester.tap(find.text('Play'));
      await tester.pump();
      expect(recordedActions.any((a) => a['action'] == 'media_control' && a['cmd'] == 'play'), isTrue);

      // Add a network URL to VLC playlist
      await tester.tap(find.byKey(const ValueKey('editable-list-add-url-playlist')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField).last, 'rtsp://192.168.1.10/live');
      await tester.tap(find.text('Agregar'));
      await tester.pumpAndSettle();

      expect(updatedValues?['playlist'], isA<List>());
      expect((updatedValues!['playlist'] as List).length, 2);
      expect(find.text('rtsp://192.168.1.10/live'), findsOneWidget);
    },
  );

  testWidgets(
    'VerticalEditor provides unified 9:16 preview, scenes, links and output tabs',
    (tester) async {
      const channel = MethodChannel('org.obsandroid.port/studio');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final actions = <Map<String, dynamic>>[];

      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'attachStudioPreview':
            return 99;
          case 'detachStudioPreview':
            return null;
          case 'getMultistream':
            return jsonEncode({
              'vertical': {
                'res': 1,
                'bitrate': 4500,
                'scene': '[V] Cámara',
                'resolved': '[V] Cámara',
                'program': 'Escena 1',
                'sceneChoices': ['[V] Cámara', '[V] Bienvenido'],
                'independent': ['[V] Cámara', '[V] Bienvenido'],
                'mainScenes': ['Escena 1', 'Final'],
                'links': {'Escena 1': '[V] Cámara'},
                'configured': true,
                'server': 'rtmps://live.tiktok.com/app',
                'key': 'k',
              },
            });
          case 'sceneSourceAction':
            return jsonEncode({
              'ok': true,
              'sources': [
                {
                  'id': 10,
                  'name': 'Cámara (Android)',
                  'kind': 'android_camera',
                  'visible': true,
                  'locked': false,
                  'w': 720,
                  'h': 1280,
                },
              ],
              'inputs': ['Cámara (Android)', 'VLC Video'],
            });
          case 'multistreamAction':
            actions.add(
              jsonDecode(call.arguments['json'] as String)
                  as Map<String, dynamic>,
            );
            return '{"ok":true}';
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

      tester.view.physicalSize = const Size(900, 480);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      await tester.pumpWidget(
        MaterialApp(
          theme: ThemeData.dark(),
          home: VerticalEditor(
            bridge: ObsBridge(),
            palette: TcThemeController.instance.obsPalette,
            scene: '[V] Cámara',
          ),
        ),
      );
      await tester.pumpAndSettle();

      // Fuentes tab visible by default with loaded layer
      expect(find.text('Cámara (Android)'), findsOneWidget);
      expect(find.byKey(const ValueKey('vertical-add-source')), findsOneWidget);

      // Cycle safe-zone guides Off -> 80% -> TikTok/Reels
      await tester.tap(find.byKey(const ValueKey('vertical-guides-toggle')));
      await tester.pump();
      await tester.tap(find.byKey(const ValueKey('vertical-guides-toggle')));
      await tester.pump();

      // Switch to Escenas tab and verify create controls + scene list
      await tester.tap(find.text('Escenas'));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('vertical-create-empty')), findsOneWidget);
      expect(find.byKey(const ValueKey('vertical-copy-program')), findsOneWidget);
      expect(find.text('EN SALIDA · Cámara'), findsAtLeastNWidgets(2));
      expect(find.text('Bienvenido'), findsOneWidget);

      // Switch to Salida tab and tap Transmitir 9:16
      await tester.tap(find.text('Salida'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('vertical-studio-stream-btn')));
      await tester.pumpAndSettle();
      expect(actions.any((a) => a['action'] == 'start_vertical'), isTrue);
    },
  );

  test('Hybrid MP4, HDR10, Multitrack settings and HLS endpoint validation', () {
    final s = ObsDirectSettings.fromJson({
      'encoder': 'android_mediacodec_hevc',
      'hdr10': true,
      'hdrTransfer': 'hlg',
      'multitrackVideo': true,
      'multitrackSubBitrate': 2200,
      'recFormat': 'hybrid_mp4',
    });
    expect(s.hdr10, isTrue);
    expect(s.hdrTransfer, 'hlg');
    expect(s.multitrackVideo, isTrue);
    expect(s.multitrackSubBitrate, 2200);
    expect(s.recFormat, 'hybrid_mp4');
    final j = s.toJson();
    expect(j['hdr10'], isTrue);
    expect(j['hdrTransfer'], 'hlg');
    expect(j['multitrackVideo'], isTrue);
    expect(j['multitrackSubBitrate'], 2200);
    expect(j['recFormat'], 'hybrid_mp4');

    expect(
      validateStreamEndpoint(
        server: 'hls://local',
        key: '',
        platformId: 'hls_lan',
      ),
      isNull,
    );
    expect(
      validateStreamEndpoint(
        server: 'https://a.upload.youtube.com/http_upload_hls?cid=test&copy=0&file=master.m3u8',
        key: '',
        platformId: 'hls',
      ),
      isNull,
    );
  });
}
