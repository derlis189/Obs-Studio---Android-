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
                  {
                    'id': 1,
                    'name': 'Cámara Android',
                    'kind': 'android_camera',
                    'cameraZoom': 1.0,
                    'visible': true,
                  },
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
          find.byKey(const ValueKey('camera-zoom-indicator')),
          findsOneWidget,
        );
        expect(find.byKey(const ValueKey('camera-pro-toggle')), findsOneWidget);
        await tester.tap(find.byKey(const ValueKey('camera-pro-toggle')));
        await tester.pump();
        expect(
          find.byKey(const ValueKey('camera-pro-quick-bar')),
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
        expect(find.byKey(const ValueKey('camera-zoom-indicator')), findsNothing);
        expect(find.byKey(const ValueKey('camera-pro-toggle')), findsNothing);
        expect(find.byKey(const ValueKey('camera-pro-quick-bar')), findsNothing);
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

        // Select Escritorio as default UI mode and verify Móvil / Escritorio labels.
        expect(find.text('Móvil'), findsOneWidget);
        expect(find.text('Escritorio'), findsOneWidget);
        expect(find.text('TC Studio (Flutter)'), findsNothing);
        expect(find.text('Escritorio (Qt)'), findsNothing);
        await tester.tap(find.text('Escritorio'));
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

  testWidgets(
    'Sources tab renders OBS groups, expands/collapses children, and creates groups',
    (WidgetTester tester) async {
      tester.view.physicalSize = const Size(840, 480);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final sceneOps = <Map<String, dynamic>>[];
      var collapsed = false;

      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'getState':
            return jsonEncode({
              'connected': true,
              'baseW': 1920,
              'baseH': 1080,
              'fps': 30.0,
              'activeScene': 'Principal',
              'previewScene': 'Principal',
              'scenes': ['Principal'],
              'sources': [
                {'id': 1, 'name': 'Cámara', 'kind': 'android_camera', 'visible': true},
                {
                  'id': 2,
                  'name': 'Overlays',
                  'kind': 'group',
                  'isGroup': true,
                  'groupCollapsed': collapsed,
                  'visible': true,
                  'children': [
                    {
                      'id': 1,
                      'name': 'Logo PNG',
                      'kind': 'image_source',
                      'parentGroupId': 2,
                      'parentGroupName': 'Overlays',
                      'visible': true,
                    },
                  ],
                },
              ],
              'audio': const [],
            });
          case 'sceneSourceAction':
            final payload =
                jsonDecode(call.arguments['json'] as String)
                    as Map<String, dynamic>;
            sceneOps.add(payload);
            if (payload['action'] == 'toggle_group_collapsed') {
              collapsed = payload['collapsed'] == true;
            }
            return jsonEncode({'ok': true, 'name': payload['name'] ?? 'Grupo'});
          case 'getBrowserDocks':
            return '[]';
          case 'hasQtFallback':
            return true;
          case 'getDefaultUiMode':
            return 'flutter';
          case 'uiPrefs':
            return {'tcTheme': 'dark', 'operatorDock': true};
          case 'attachPreview':
            return 1;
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

      // Open Producción -> Fuentes tab
      await tester.tap(find.byKey(const ValueKey('production-menu-button')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 200));
      await tester.tap(find.text('Fuentes').first);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 120));

      // Group header and indented child are visible
      expect(find.text('Overlays (1)'), findsOneWidget);
      expect(find.text('Logo PNG'), findsOneWidget);
      expect(find.text('Cámara'), findsOneWidget);

      // Collapse group via chevron
      await tester.tap(find.byIcon(Icons.expand_more_rounded));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 120));
      expect(
        sceneOps.any(
          (op) =>
              op['action'] == 'toggle_group_collapsed' &&
              op['id'] == 2 &&
              op['collapsed'] == true,
        ),
        isTrue,
      );
      expect(find.text('Logo PNG'), findsNothing);

      // Open Create Group dialog and create a group
      await tester.tap(find.byKey(const ValueKey('btn-create-source-group')));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const ValueKey('group-name-field')),
        'Escena Pro',
      );
      await tester.tap(find.byKey(const ValueKey('group-confirm-create')));
      await tester.pumpAndSettle();
      expect(
        sceneOps.any(
          (op) => op['action'] == 'create_group' && op['name'] == 'Escena Pro',
        ),
        isTrue,
      );
      await tester.pumpWidget(const SizedBox.shrink());
    },
  );
}
