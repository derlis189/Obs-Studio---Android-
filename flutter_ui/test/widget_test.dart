// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:obs_flutter_ui/main.dart';
import 'package:obs_flutter_ui/services/obs_bridge.dart';
import 'package:obs_flutter_ui/theme/tc_theme.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('org.obsandroid.port/studio');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  setUp(() {
    TcThemeController.instance.applyFromNative('dark');
  });

  for (final size in [const Size(840, 390), const Size(390, 840)]) {
    testWidgets(
      'TC Studio OBS shell renders console, Producción, Studio Mode, and Qt switch at $size',
      (WidgetTester tester) async {
        tester.view.physicalSize = size;
        tester.view.devicePixelRatio = 1;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        var switchedToQt = false;
        var studioMode = false;
        String? savedUiMode;
        String? savedTcTheme;
        final executedActions = <Map<String, dynamic>>[];

        messenger.setMockMethodCallHandler(channel, (call) async {
          switch (call.method) {
            case 'getState':
              return jsonEncode({
                'connected': true,
                'baseW': 1920,
                'baseH': 1080,
                'fps': 30.0,
                'activeScene': 'Cámara 1',
                'previewScene': 'Cámara 2',
                'scenes': ['Cámara 1', 'Cámara 2'],
                'sources': [
                  {'id': 1, 'name': 'Cámara Android', 'visible': true},
                ],
                'audio': [
                  {'name': 'Micrófono', 'volume': 0.85, 'muted': false},
                ],
                'studioMode': studioMode,
              });
            case 'executeAction':
              final payload =
                  jsonDecode(call.arguments['json'] as String)
                      as Map<String, dynamic>;
              executedActions.add(payload);
              if (payload['action'] == 'toggle_studio') {
                studioMode = !studioMode;
              }
              return '{"ok":true}';
            case 'getSettings':
              return jsonEncode({
                'platform': 'youtube',
                'vBitrate': 6000,
                'baseW': 1920,
                'baseH': 1080,
                'outW': 1920,
                'outH': 1080,
                'fps': 30,
              });
            case 'getMultistream':
              return jsonEncode({
                'targets': [],
                'vertical': {'scenes': [], 'links': {}, 'stats': {}},
              });
            case 'getBrowserDocks':
              return '[]';
            case 'hasQtFallback':
              return true;
            case 'getDefaultUiMode':
              return 'flutter';
            case 'setDefaultUiMode':
              savedUiMode = call.arguments['mode'] as String?;
              return null;
            case 'switchToQt':
              switchedToQt = true;
              return null;
            case 'multistreamAction':
              return '{"ok":true}';
            case 'uiPrefs':
              final args = call.arguments as Map?;
              if (args?['tcTheme'] is String) {
                savedTcTheme = args!['tcTheme'] as String;
              }
              return {'tcTheme': savedTcTheme ?? 'dark', 'operatorDock': true};
            case 'attachPreview':
              return 1;
            case 'attachStudioPreview':
              return 2;
            case 'getAudioLevels':
              return '{}';
            default:
              return null;
          }
        });
        addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

        await tester.pumpWidget(const ObsMobileStudioApp());
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 120));

        // Console chrome renders cleanly with TC Studio menu, status pill & rail.
        expect(
          find.byKey(const ValueKey('production-menu-button')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('stream-status-overlay')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('mobile-bottom-controls')),
          findsOneWidget,
        );
        expect(find.byKey(const ValueKey('quick-scene-strip')), findsOneWidget);

        // Toggle Studio Mode via TC Studio rail button and verify PREVIEW/PROGRAM + CUT/TAKE.
        await tester.tap(find.byKey(const ValueKey('rail-studio-mode')));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 200));
        expect(find.byKey(const ValueKey('studio-workspace')), findsOneWidget);
        expect(find.byKey(const ValueKey('studio-cut')), findsOneWidget);
        expect(find.byKey(const ValueKey('studio-take')), findsOneWidget);
        if (size.width > size.height) {
          final previewRect = tester.getRect(
            find.byKey(const ValueKey('studio-monitor-canvas-preview')),
          );
          final programRect = tester.getRect(
            find.byKey(const ValueKey('studio-monitor-canvas-program')),
          );
          final menuRect = tester.getRect(
            find.byKey(const ValueKey('production-menu-button')),
          );
          expect(previewRect.left, lessThan(40));
          expect(programRect.right, lessThanOrEqualTo(size.width - 74));
          expect(previewRect.top, greaterThanOrEqualTo(menuRect.bottom));
        }
        await tester.tap(find.byKey(const ValueKey('studio-take')));
        await tester.pump();
        expect(
          executedActions.any((a) => a['action'] == 'transition'),
          isTrue,
        );

        // Open Producción drawer and verify Paneles personalizados + missing OBS sections.
        await tester.tap(find.byKey(const ValueKey('production-menu-button')));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 200));
        expect(
          find.byKey(const ValueKey('left-production-tab-panel')),
          findsOneWidget,
        );
        if (size.height >= 480) {
          expect(find.text('Producción'), findsOneWidget);
        }
        expect(find.text('Escenas'), findsWidgets);
        expect(find.text('Fuentes'), findsWidgets);
        expect(find.text('Audio'), findsWidgets);
        expect(find.text('Paneles'), findsWidgets);
        expect(find.text('Vertical'), findsWidgets);
        expect(find.text('Moscas'), findsWidgets);
        expect(find.text('Hora y clima'), findsNothing);
        expect(
          find.descendant(
            of: find.byKey(const ValueKey('left-production-tab-panel')),
            matching: find.text('Operar'),
          ),
          findsNothing,
        );

        // Close Producción drawer, then open General Settings.
        await tester.tap(find.byKey(const ValueKey('production-menu-button')));
        await tester.pump();
        final settingsBtn = find.byKey(const ValueKey('open-general-settings'));
        await tester.ensureVisible(settingsBtn);
        await tester.pump();
        await tester.tap(settingsBtn);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));
        expect(
          find.byKey(const ValueKey('general-settings-screen')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('settings-qt-interface-section')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('settings-switch-to-qt')),
          findsOneWidget,
        );

        // Select Qt as default UI mode.
        await tester.tap(find.text('Escritorio (Qt)'));
        await tester.pump();
        expect(savedUiMode, 'qt');

        // Switch TC theme inside General Settings.
        final blueTheme = find.byKey(const ValueKey('theme-option-blue'));
        await tester.ensureVisible(blueTheme);
        await tester.pump();
        await tester.tap(blueTheme);
        await tester.pump();
        expect(TcThemeController.instance.value, TcThemeId.blue);
        expect(savedTcTheme, 'blue');

        // Trigger immediate switch to Qt from General Settings.
        final switchBtn = find.byKey(const ValueKey('settings-switch-to-qt'));
        await tester.ensureVisible(switchBtn);
        await tester.pump();
        await tester.tap(switchBtn);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 200));
        expect(switchedToQt, isTrue);
        expect(tester.takeException(), isNull);
        await tester.pumpWidget(const SizedBox.shrink());
      },
    );
  }

  test(
    'lightweight polls retain sources and detect a remote scene change',
    () async {
      final calls = <bool>[];
      var scene = 'Entrada';
      var elapsed = 4;
      messenger.setMockMethodCallHandler(channel, (call) async {
        expect(call.method, 'getState');
        final full = call.arguments['includeSceneDetails'] as bool;
        calls.add(full);
        return jsonEncode({
          'activeScene': scene,
          'streaming': true,
          'streamSec': elapsed,
          'extraActiveCount': 1,
          if (full) ...{
            'scenes': ['Entrada', 'Programa'],
            'sources': [
              {'id': scene == 'Entrada' ? 1 : 2, 'name': scene},
            ],
          },
        });
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));

      final bridge = ObsBridge();
      final initial = await bridge.getState();
      elapsed = 5;
      final live = await bridge.getState(
        includeSceneDetails: false,
        previous: initial,
      );
      expect(live.sources, same(initial.sources));
      expect(live.editorState, initial.editorState);
      expect(live.streamSec, 5);
      expect(live.extraActiveCount, 1);

      scene = 'Programa';
      final moved = await bridge.getState(
        includeSceneDetails: false,
        previous: live,
      );
      expect(moved.activeScene, 'Programa');
      expect(moved.sources.single.id, 2);
      expect(moved.editorState, isNot(live.editorState));
      expect(calls, [true, false, false, true]);
    },
  );
}
