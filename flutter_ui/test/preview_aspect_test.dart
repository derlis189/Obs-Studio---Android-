// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:obs_flutter_ui/main.dart';

void main() {
  test('previewTextureSizeForCanvas matches horizontal and vertical canvas aspects', () {
    final h1080 = previewTextureSizeForCanvas(1920, 1080, maxEdge: 1280);
    expect(h1080.width, 1280);
    expect(h1080.height, 720);

    final v1080 = previewTextureSizeForCanvas(1080, 1920, maxEdge: 1280);
    expect(v1080.width, 720);
    expect(v1080.height, 1280);
    expect(v1080.width / v1080.height, closeTo(1080 / 1920, 1e-6));

    final v720 = previewTextureSizeForCanvas(720, 1280, maxEdge: 1280);
    expect(v720.width, 720);
    expect(v720.height, 1280);

    final studioV = previewTextureSizeForCanvas(1080, 1920, maxEdge: 960);
    expect(studioV.width, 540);
    expect(studioV.height, 960);
    expect(studioV.width / studioV.height, closeTo(1080 / 1920, 1e-6));

    final sq = previewTextureSizeForCanvas(1080, 1080, maxEdge: 1280);
    expect(sq.width, 1280);
    expect(sq.height, 1280);

    final fallback = previewTextureSizeForCanvas(0, 0, maxEdge: 1280);
    expect(fallback.width, 1280);
    expect(fallback.height, 720);
  });

  test('normalizePreviewMaxEdge and studioPreviewMaxEdgeFor map tiers cleanly', () {
    expect(normalizePreviewMaxEdge(null), 1920);
    expect(normalizePreviewMaxEdge(2160), 1920);
    expect(normalizePreviewMaxEdge(1920), 1920);
    expect(normalizePreviewMaxEdge(1280), 1280);
    expect(normalizePreviewMaxEdge(1080), 1280);
    expect(normalizePreviewMaxEdge(960), 960);
    expect(normalizePreviewMaxEdge(480), 960);

    expect(studioPreviewMaxEdgeFor(1920), 1280);
    expect(studioPreviewMaxEdgeFor(1280), 960);
    expect(studioPreviewMaxEdgeFor(960), 720);
  });

  testWidgets('ObsMobileStudioApp respects persisted and changed preview resolution cap', (tester) async {
    TestWidgetsFlutterBinding.ensureInitialized();
    const channel = MethodChannel('org.obsandroid.port/studio');
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final attachCalls = <Map<String, dynamic>>[];
    final studioAttachCalls = <Map<String, dynamic>>[];
    int savedPreviewMaxEdge = 1280;
    int nextTexId = 40;

    messenger.setMockMethodCallHandler(channel, (call) async {
      switch (call.method) {
        case 'getState':
        case 'getStateCompact':
          return jsonEncode({
            'connected': true,
            'baseW': 1920,
            'baseH': 1080,
            'fps': 30.0,
            'activeScene': 'Escena 1',
            'previewScene': 'Escena 1',
            'scenes': ['Escena 1'],
            'sources': [],
            'audio': [],
            'studioMode': true,
          });
        case 'getMultistream':
          return jsonEncode({'targets': [], 'vertical': {'scenes': [], 'links': {}, 'stats': {}}});
        case 'uiPrefs':
          final args = call.arguments is Map
              ? Map<String, dynamic>.from(call.arguments as Map)
              : const <String, dynamic>{};
          if (args['previewMaxEdge'] is num) {
            savedPreviewMaxEdge = (args['previewMaxEdge'] as num).toInt();
          }
          return {
            'tcTheme': 'dark',
            'operatorDock': true,
            'previewMaxEdge': savedPreviewMaxEdge,
          };
        case 'attachPreview':
          attachCalls.add(Map<String, dynamic>.from(call.arguments as Map));
          return nextTexId++;
        case 'attachStudioPreview':
          studioAttachCalls.add(Map<String, dynamic>.from(call.arguments as Map));
          return nextTexId++;
        case 'getSettings':
          return '{}';
        case 'getEncoderCapabilities':
        case 'getMobilePluginsState':
        case 'getAudioLevels':
        case 'getDeviceTelemetry':
          return '{}';
        case 'getBrowserDocks':
          return '[]';
        case 'hasDesktopFallback':
          return true;
        case 'getDefaultUiMode':
          return 'flutter';
        case 'oneHand':
          return false;
        default:
          return null;
      }
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    tester.view.physicalSize = const Size(900, 420);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    await tester.pumpWidget(const ObsMobileStudioApp());
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250));

    // Starts with persisted 720p (1280) cap -> 1280x720 program & 960x540 studio.
    expect(attachCalls, isNotEmpty);
    expect(attachCalls.last['width'], 1280);
    expect(attachCalls.last['height'], 720);
    expect(studioAttachCalls, isNotEmpty);
    expect(studioAttachCalls.last['width'], 960);
    expect(studioAttachCalls.last['height'], 540);

    // Open General Settings via control rail button and lower preview resolution to 540p Eco (960).
    final settingsBtn = find.byKey(const ValueKey('open-general-settings'));
    await tester.ensureVisible(settingsBtn);
    await tester.pump();
    await tester.tap(settingsBtn);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250));

    final ecoSegment = find.text('540p · Eco');
    await tester.ensureVisible(ecoSegment);
    await tester.pump();
    await tester.tap(ecoSegment);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    expect(savedPreviewMaxEdge, 960);

    // Close settings -> reattaches at 960x540 program & 720x406 studio.
    await tester.tap(find.byKey(const ValueKey('settings-close-button')));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250));

    expect(attachCalls.last['width'], 960);
    expect(attachCalls.last['height'], 540);
    expect(studioAttachCalls.last['width'], 720);
    expect(studioAttachCalls.last['height'], 406);
    expect(tester.takeException(), isNull);
  });

  testWidgets('Compact screen auth chip auto-hides and silent internal audio chip shows blocked source', (tester) async {
    TestWidgetsFlutterBinding.ensureInitialized();
    const channel = MethodChannel('org.obsandroid.port/studio');
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    int screenReqCount = 0;

    messenger.setMockMethodCallHandler(channel, (call) async {
      switch (call.method) {
        case 'getState':
        case 'getStateCompact':
          return jsonEncode({
            'connected': true,
            'baseW': 1920,
            'baseH': 1080,
            'fps': 30.0,
            'activeScene': 'captura de pantalla',
            'previewScene': 'captura de pantalla',
            'scenes': ['captura de pantalla'],
            'sources': [],
            'audio': [],
            'health': {
              'screen_capture': 'needs_permission',
              'playback_silenced': true,
              'playback_blocked_source': 'el juego abierto',
            },
          });
        case 'requestScreenCapture':
          screenReqCount++;
          return null;
        case 'getMultistream':
          return jsonEncode({'targets': [], 'vertical': {'scenes': [], 'links': {}, 'stats': {}}});
        case 'attachPreview':
          return 77;
        case 'getBrowserDocks':
          return '[]';
        case 'hasDesktopFallback':
          return true;
        case 'getDefaultUiMode':
          return 'flutter';
        case 'oneHand':
          return false;
        case 'uiPrefs':
          return {'tcTheme': 'dark', 'operatorDock': true, 'previewMaxEdge': 1920};
        case 'getMobilePluginsState':
        case 'getAudioLevels':
        case 'getDeviceTelemetry':
          return '{}';
        default:
          return null;
      }
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    tester.view.physicalSize = const Size(900, 420);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    await tester.pumpWidget(const ObsMobileStudioApp());
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250));

    // Compact screen authorization chip is visible (old bulky banner text is gone).
    expect(find.byKey(const ValueKey('screen-auth-compact-chip')), findsOneWidget);
    expect(find.text('La fuente Pantalla necesita autorización'), findsNothing);
    // Silent internal audio chip names the blocked source category.
    expect(find.byKey(const ValueKey('playback-silenced-chip')), findsOneWidget);
    expect(find.textContaining('el juego abierto'), findsOneWidget);

    // Tapping the compact screen chip triggers requestScreenCapture.
    await tester.tap(find.text('Pantalla · Activar'));
    await tester.pump();
    expect(screenReqCount, 1);

    // Auto-hide hides the screen auth chip after 8 seconds without blocking Program.
    await tester.pump(const Duration(seconds: 9));
    expect(find.byKey(const ValueKey('screen-auth-compact-chip')), findsNothing);

    // Dismissing the playback silence chip hides it cleanly.
    await tester.tap(find.byKey(const ValueKey('playback-silenced-dismiss')));
    await tester.pump();
    expect(find.byKey(const ValueKey('playback-silenced-chip')), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets('ObsMobileStudioApp attaches vertical preview textures for vertical base canvas', (tester) async {
    TestWidgetsFlutterBinding.ensureInitialized();
    const channel = MethodChannel('org.obsandroid.port/studio');
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    final attachCalls = <Map<String, dynamic>>[];
    final studioAttachCalls = <Map<String, dynamic>>[];
    int nextTexId = 10;
    int baseW = 1920;
    int baseH = 1080;
    bool studioMode = false;

    messenger.setMockMethodCallHandler(channel, (call) async {
      switch (call.method) {
        case 'getState':
        case 'getStateCompact':
          return jsonEncode({
            'connected': true,
            'baseW': baseW,
            'baseH': baseH,
            'fps': 30.0,
            'activeScene': 'Escena 1',
            'previewScene': 'Escena 1',
            'scenes': ['Escena 1'],
            'sources': [],
            'audio': [],
            'studioMode': studioMode,
          });
        case 'getMultistream':
          return jsonEncode({'targets': [], 'vertical': {'scenes': [], 'links': {}, 'stats': {}}});
        case 'attachPreview':
          final args = Map<String, dynamic>.from(call.arguments as Map);
          attachCalls.add(args);
          return nextTexId++;
        case 'attachStudioPreview':
          final args = Map<String, dynamic>.from(call.arguments as Map);
          studioAttachCalls.add(args);
          return nextTexId++;
        case 'getBrowserDocks':
          return '[]';
        case 'hasDesktopFallback':
          return true;
        case 'getDefaultUiMode':
          return 'flutter';
        case 'getOneHandMode':
          return false;
        case 'getMobilePluginsState':
        case 'getAudioLevels':
        case 'getDeviceTelemetry':
          return '{}';
        default:
          return null;
      }
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

    tester.view.physicalSize = const Size(390, 840);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    await tester.pumpWidget(const ObsMobileStudioApp());
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));

    expect(attachCalls, isNotEmpty);
    expect(attachCalls.last['width'], 1920);
    expect(attachCalls.last['height'], 1080);

    // Switch base canvas to vertical 1080x1920 + Studio Mode at runtime.
    baseW = 1080;
    baseH = 1920;
    studioMode = true;
    await tester.pump(const Duration(milliseconds: 1100));
    await tester.pump(const Duration(milliseconds: 200));

    expect(attachCalls.last['width'], 1080);
    expect(attachCalls.last['height'], 1920);
    expect(studioAttachCalls, isNotEmpty);
    expect(studioAttachCalls.last['width'], 720);
    expect(studioAttachCalls.last['height'], 1280);
    expect(tester.takeException(), isNull);
  });
}
