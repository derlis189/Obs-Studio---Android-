// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';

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
