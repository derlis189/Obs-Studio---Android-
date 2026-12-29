// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:obs_flutter_ui/main.dart';
import 'package:obs_flutter_ui/services/obs_bridge.dart';
import 'package:obs_flutter_ui/widgets/multiview_sheet.dart';
import 'package:obs_flutter_ui/widgets/tc_controls.dart';

void main() {
  test(
    'ObsStudioState parses recordingPaused, canPauseRecording, sceneTransitions and ducking',
    () {
      final st = ObsStudioState.fromJson({
        'streaming': true,
        'recording': true,
        'recordingPaused': true,
        'canPauseRecording': true,
        'recSec': 75,
        'sceneObjs': [
          {'name': 'Escena 1'},
          {
            'name': 'Entrevista',
            'transitionId': 'cut_transition',
            'transitionDuration': 150,
          },
          {
            'name': 'Intro',
            'transitionId': 'android_move_transition',
            'transitionDuration': 600,
          },
        ],
        'audio': [
          {
            'name': 'Música',
            'volume': 0.7,
            'muted': false,
            'ducking': true,
            'duckingSource': 'Micrófono',
          },
        ],
      });

      expect(st.recordingPaused, isTrue);
      expect(st.canPauseRecording, isTrue);
      expect(st.scenes, equals(['Escena 1', 'Entrevista', 'Intro']));
      expect(st.sceneTransitions.containsKey('Escena 1'), isFalse);
      expect(st.sceneTransitions['Entrevista']?.id, equals('cut_transition'));
      expect(st.sceneTransitions['Intro']?.id, equals('android_move_transition'));
      expect(st.sceneTransitions['Intro']?.duration, equals(600));
      expect(st.audio.single.ducking, isTrue);
      expect(st.audio.single.duckingSource, equals('Micrófono'));
    },
  );

  test('multiviewGridDimensions matches native C++ layout formula', () {
    expect(multiviewGridDimensions(1), equals((cols: 2, rows: 1)));
    expect(multiviewGridDimensions(2), equals((cols: 2, rows: 1)));
    expect(multiviewGridDimensions(3), equals((cols: 2, rows: 2)));
    expect(multiviewGridDimensions(4), equals((cols: 2, rows: 2)));
    expect(multiviewGridDimensions(5), equals((cols: 3, rows: 2)));
    expect(multiviewGridDimensions(6), equals((cols: 3, rows: 2)));
    expect(multiviewGridDimensions(7), equals((cols: 3, rows: 3)));
    expect(multiviewGridDimensions(9), equals((cols: 3, rows: 3)));
  });

  testWidgets('TcStreamStatusOverlay shows PAUSA badge when recording is paused', (
    tester,
  ) async {
    const pausedState = ObsStudioState(
      connected: true,
      recording: true,
      recordingPaused: true,
      canPauseRecording: true,
      recSec: 42,
      fps: 30,
      baseW: 1920,
      baseH: 1080,
    );

    await tester.pumpWidget(
      MaterialApp(
        theme: ThemeData.dark(),
        home: Scaffold(
          body: Stack(
            children: [
              TcStreamStatusOverlay(
                state: pausedState,
                extraActiveStreams: 0,
                onTapStats: () {},
              ),
            ],
          ),
        ),
      ),
    );

    expect(find.byKey(const ValueKey('status-rec-pill')), findsOneWidget);
    expect(find.text('PAUSA 00:42'), findsOneWidget);
  });

  testWidgets(
    'MultiviewLiveOverlay attaches GPU surface, renders tally badges, switches scenes and detaches',
    (tester) async {
      const channel = MethodChannel('org.obsandroid.port/studio');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      List<dynamic>? attachedScenes;
      var detachCalled = false;

      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'attachMultiview':
            attachedScenes = call.arguments['scenes'] as List<dynamic>?;
            return 77;
          case 'detachMultiview':
            detachCalled = true;
            return null;
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

      String? selectedScene;
      var closed = false;

      const st = ObsStudioState(
        connected: true,
        studioMode: true,
        activeScene: 'Cam 1',
        previewScene: 'Cam 2',
        scenes: ['Cam 1', 'Cam 2', 'Pantalla', 'Final'],
        baseW: 1920,
        baseH: 1080,
      );

      await tester.pumpWidget(
        MaterialApp(
          theme: ThemeData.dark(),
          home: Scaffold(
            body: MultiviewLiveOverlay(
              bridge: ObsBridge(),
              state: st,
              extraActiveStreams: 0,
              onSelectScene: (s) async => selectedScene = s,
              onCutScene: (_) async {},
              onTake: () async {},
              onToggleStudioMode: () async {},
              onClose: () => closed = true,
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(attachedScenes, equals(['Cam 1', 'Cam 2', 'Pantalla', 'Final']));
      expect(find.text('Multiview en vivo (2×2)'), findsOneWidget);
      expect(find.text('AL AIRE'), findsOneWidget);
      expect(find.text('PREVIO'), findsOneWidget);

      await tester.tap(find.byKey(const ValueKey('multiview-cell-Pantalla')));
      await tester.pump(const Duration(milliseconds: 350));
      expect(selectedScene, equals('Pantalla'));

      await tester.tap(find.byKey(const ValueKey('multiview-close-btn')));
      await tester.pump();
      expect(closed, isTrue);

      await tester.pumpWidget(const SizedBox.shrink());
      expect(detachCalled, isTrue);
    },
  );

  testWidgets(
    'StudioHomeScreen wires Pause/Resume, Transition Override, Ducking, Network Alert Sparkline, Paneles Dashboards and Keyboard Hotkeys',
    (tester) async {
      const channel = MethodChannel('org.obsandroid.port/studio');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

      final actions = <Map<String, dynamic>>[];
      var savedDocks = <Map<String, dynamic>>[];
      var recordingPaused = false;
      var duckingOn = false;
      var multiviewAttached = false;

      Map<String, dynamic> buildState() => {
        'engineMode': 'direct',
        'stateRev': 1,
        'streaming': true,
        'recording': true,
        'recordingPaused': recordingPaused,
        'canPauseRecording': true,
        'recSec': 12,
        'streamSec': 20,
        'streamBitrateKbps': 1400.0,
        'adaptiveBitrateKbps': 2500,
        'streamCongestion': 0.58,
        'streamHealth': 1,
        'droppedFrames': 4,
        'totalStreamFrames': 600,
        'studioMode': false,
        'fps': 30.0,
        'baseW': 1920,
        'baseH': 1080,
        'activeScene': 'Escena 1',
        'previewScene': 'Escena 1',
        'sceneObjs': [
          {'name': 'Escena 1'},
          {
            'name': 'Entrevista',
            'transitionId': 'cut_transition',
            'transitionDuration': 100,
          },
        ],
        'sources': [],
        'audio': [
          {
            'name': 'Micrófono',
            'volume': 1.0,
            'muted': false,
            'ducking': false,
          },
          {
            'name': 'Música',
            'volume': 0.6,
            'muted': false,
            'ducking': duckingOn,
            if (duckingOn) 'duckingSource': 'Micrófono',
          },
        ],
        'bugs': [],
        'allVideoSources': [],
      };

      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'getDefaultUiMode':
            return 'flutter';
          case 'hasQtFallback':
            return true;
          case 'getBrowserDocks':
            return jsonEncode(savedDocks);
          case 'saveBrowserDocks':
            savedDocks = (jsonDecode(call.arguments['json'] as String) as List)
                .cast<Map<String, dynamic>>();
            return true;
          case 'uiPrefs':
            return {
              'tcTheme': 'dark',
              'operatorDock': true,
              'previewMaxEdge': 1920,
              'hotkeysEnabled': true,
            };
          case 'oneHand':
            return false;
          case 'consumeQuickAction':
            return '';
          case 'getState':
            return jsonEncode(buildState());
          case 'getMultistream':
            return jsonEncode({
              'targets': [],
              'vertical': {},
              'extraActiveCount': 0,
            });
          case 'attachPreview':
            return 1;
          case 'attachMultiview':
            multiviewAttached = true;
            return 2;
          case 'detachPreview':
          case 'detachStudioPreview':
          case 'detachMultiview':
          case 'browserDockSuspend':
          case 'browserDockUpsert':
          case 'browserDockBounds':
          case 'setSafeLockMode':
            return null;
          case 'getAudioLevels':
            return '{}';
          case 'executeAction':
            final payload =
                jsonDecode(call.arguments['json'] as String)
                    as Map<String, dynamic>;
            actions.add(payload);
            if (payload['action'] == 'toggle_pause_record') {
              recordingPaused = !recordingPaused;
            } else if (payload['action'] == 'set_audio_ducking') {
              duckingOn = payload['enabled'] == true;
            }
            return '{"ok":true}';
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

      tester.view.physicalSize = const Size(1200, 720);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      await tester.pumpWidget(const ObsMobileStudioApp());
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 200));

      // 1. Preventive network health warning chip visible & opens live sparkline sheet
      expect(
        find.byKey(const ValueKey('network-health-warning-chip')),
        findsOneWidget,
      );
      await tester.tap(find.byKey(const ValueKey('network-health-warning-chip')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 350));
      expect(find.byKey(const ValueKey('stats-bitrate-sparkline')), findsOneWidget);
      await tester.tap(find.byIcon(Icons.close_rounded).last);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 350));

      // 2. Pause/Resume Recording button visible on rail and toggles recordingPaused
      expect(find.byKey(const ValueKey('rail-pause-record')), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('rail-pause-record')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 100));
      expect(
        actions.any((a) => a['action'] == 'toggle_pause_record'),
        isTrue,
      );
      expect(find.text('PAUSA 00:12'), findsOneWidget);

      // 3. Hardware keyboard hotkey: Digit2 -> switch_scene 'Entrevista'
      await tester.sendKeyDownEvent(LogicalKeyboardKey.digit2);
      await tester.sendKeyUpEvent(LogicalKeyboardKey.digit2);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 100));
      expect(
        actions.any(
          (a) => a['action'] == 'switch_scene' && a['scene'] == 'Entrevista',
        ),
        isTrue,
      );

      // 4. Hardware keyboard hotkey: F11 opens Multiview, Escape closes it
      await tester.sendKeyDownEvent(LogicalKeyboardKey.f11);
      await tester.sendKeyUpEvent(LogicalKeyboardKey.f11);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 250));
      expect(find.byKey(const ValueKey('multiview-live-overlay')), findsOneWidget);
      expect(multiviewAttached, isTrue);

      await tester.sendKeyDownEvent(LogicalKeyboardKey.escape);
      await tester.sendKeyUpEvent(LogicalKeyboardKey.escape);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 250));
      expect(find.byKey(const ValueKey('multiview-live-overlay')), findsNothing);

      // 5. Open Producción -> Escenas shows scene transition badge & Audio Ducking toggle
      await tester.tap(find.byKey(const ValueKey('production-menu-button')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 250));
      expect(
        find.byKey(const ValueKey('scene-transition-badge-Entrevista')),
        findsOneWidget,
      );

      // Switch to Audio tab and toggle Ducking on Música
      await tester.tap(find.text('Audio'));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 250));
      await tester.tap(find.byKey(const ValueKey('audio-ducking-Música')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 100));
      expect(
        actions.any(
          (a) =>
              a['action'] == 'set_audio_ducking' &&
              a['source'] == 'Música' &&
              a['enabled'] == true,
        ),
        isTrue,
      );

      // Switch to Paneles tab -> quick Live Dashboard preset adds YouTube Live dock
      await tester.tap(find.byKey(const ValueKey('production-quick-paneles')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 250));
      expect(find.byKey(const ValueKey('panels-quick-youtube')), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('panels-quick-youtube')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 100));
      expect(savedDocks.length, 1);
      expect(savedDocks.single['title'], equals('YouTube Live'));
    },
  );
}
