// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:obs_flutter_ui/services/obs_bridge.dart';
import 'package:obs_flutter_ui/widgets/studio_pro_widgets.dart';
import 'package:obs_flutter_ui/widgets/tc_controls.dart';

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
}
