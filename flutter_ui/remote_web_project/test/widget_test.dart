// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:obs_remote_web/obs_remote_web_app.dart';
import 'package:obs_remote_web/remote_transport.dart';

class _FakeTransport implements ObsRemoteTransport {
  final List<(String method, String path, Map<String, Object?>? body)> calls =
      [];

  @override
  String resolveInitialToken() => 'TESTTOKEN1234567890ABCDEF12345678';

  @override
  void persistToken(String token) {}

  @override
  String loadSavedQuality() => 'medium';

  @override
  void saveQuality(String quality) {}

  @override
  Future<Uint8List?> fetchProgramFrame({
    required String token,
    required String quality,
  }) async => null;

  @override
  Future<dynamic> requestJson(
    String path, {
    required String token,
    String method = 'GET',
    Map<String, Object?>? body,
    Map<String, String>? query,
  }) async {
    calls.add((method, path, body));
    switch (path) {
      case '/api/state':
        return {
          'streaming': false,
          'recording': false,
          'replayActive': false,
          'studioMode': true,
          'fps': 30.0,
          'streamBitrateKbps': 0.0,
          'baseW': 1920,
          'baseH': 1080,
          'activeScene': 'Escena 1',
          'programScene': 'Escena 1',
          'previewScene': 'Escena 2',
          'transitionId': 'fade_transition',
          'transitionName': 'Fundido',
          'transitionDuration': 300,
          'sceneObjs': [
            {'name': 'Escena 1'},
            {'name': 'Escena 2'},
          ],
          'sources': [
            {
              'id': 1,
              'name': 'Cámara (Android)',
              'kind': 'android_camera',
              'visible': true,
              'locked': false,
            },
          ],
          'audio': [
            {'name': 'Micrófono', 'volume': 0.85, 'muted': false},
          ],
          'bugs': [
            {'index': 0, 'assigned': true, 'visible': true},
          ],
          'health': {'tempC': 36.2, 'battery': 88},
        };
      case '/api/graphics':
        return {
          'scoreboard': {
            'visible': true,
            'homeName': 'LOCAL',
            'awayName': 'VISITA',
            'homeScore': 2,
            'awayScore': 1,
            'period': '1T',
            'league': 'LIGA',
            'clockText': '12:30',
            'clockRunning': false,
          },
          'timer': {
            'visible': true,
            'mode': 'countdown',
            'currentText': '04:30',
            'running': false,
            'label': 'COMENZAMOS EN',
            'doneText': 'EN VIVO',
          },
          'lowerthird': {
            'visible': true,
            'badge': 'EN VIVO',
            'title': 'Presentador',
            'subtitle': 'Tema',
            'presets': [],
          },
          'bible': {
            'visible': true,
            'version': 'rv1909',
            'versions': [
              {'id': 'rv1909', 'name': 'Reina-Valera 1909'},
            ],
            'book': 0,
            'chapter': 1,
            'verse': 1,
            'chapters': 50,
            'ref': 'Génesis 1:1',
            'text': 'En el principio creó Dios los cielos y la tierra.',
          },
          'advancedTitle': {
            'onAir': false,
            'badge': 'EN VIVO',
            'title': 'Título',
            'subtitle': 'Subtítulo',
            'ticker': 'Ticker',
          },
        };
      case '/api/multistream':
        return {
          'targets': [
            {'id': 'yt', 'name': 'YouTube', 'active': false},
          ],
          'vertical': {
            'active': false,
            'recording': false,
            'activeScene': '[V] Escena 1',
            'scenes': ['[V] Escena 1'],
          },
        };
      case '/api/audio-levels':
        return {
          'Micrófono': {'peakL': -18.0, 'peakR': -19.0},
        };
      case '/api/bible/books':
        return ['Génesis', 'Éxodo'];
      case '/api/bible/chapters':
        return {'book': 0, 'chapters': 50};
      case '/api/bible/verses':
        return [
          {
            'book': 0,
            'chapter': 1,
            'verse': 1,
            'ref': 'Génesis 1:1',
            'text': 'En el principio creó Dios los cielos y la tierra.',
          },
        ];
      default:
        return {'ok': true};
    }
  }
}

void main() {
  testWidgets('ObsRemoteWebApp navigates all 7 OBS tabs and sends actions', (
    tester,
  ) async {
    final transport = _FakeTransport();
    tester.view.physicalSize = const Size(1280, 800);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    await tester.pumpWidget(
      ObsRemoteWebApp(transport: transport, enableLiveProgramLoop: false),
    );
    await tester.pumpAndSettle();

    expect(find.text('OBS STUDIO · REMOTE'), findsOneWidget);
    expect(find.textContaining('TC'), findsNothing);
    expect(find.text('EN LÍNEA'), findsOneWidget);

    // Navigate to Escenas and trigger TAKE
    await tester.tap(find.text('Escenas'));
    await tester.pumpAndSettle();
    expect(find.text('TAKE (TRANSICIÓN)'), findsOneWidget);
    await tester.tap(find.text('TAKE (TRANSICIÓN)'));
    await tester.pumpAndSettle();
    expect(
      transport.calls.any(
        (c) => c.$2 == '/api/action' && c.$3?['action'] == 'transition',
      ),
      isTrue,
    );

    // Navigate to Biblia and project verse 1
    await tester.tap(find.text('Biblia'));
    await tester.pumpAndSettle();
    expect(find.textContaining('En el principio'), findsAtLeastNWidgets(1));

    // Navigate to Moscas / 9:16
    await tester.tap(find.text('Moscas / 9:16'));
    await tester.pumpAndSettle();
    expect(find.text('ESTUDIO VERTICAL 9:16'), findsOneWidget);

    // Navigate to Audio
    await tester.tap(find.text('Audio'));
    await tester.pumpAndSettle();
    expect(find.text('Micrófono'), findsOneWidget);

    // Navigate to VTuber and trigger gesture
    await tester.tap(find.text('VTuber'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('SALUDO'));
    await tester.pumpAndSettle();
    expect(
      transport.calls.any(
        (c) => c.$2 == '/api/vtuber' && c.$3?['gesture'] == 'wave',
      ),
      isTrue,
    );
  });
}
