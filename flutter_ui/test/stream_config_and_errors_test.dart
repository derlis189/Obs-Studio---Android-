// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:obs_flutter_ui/main.dart';
import 'package:obs_flutter_ui/services/obs_bridge.dart';
import 'package:obs_flutter_ui/services/stream_platforms.dart';
import 'package:obs_flutter_ui/theme/tc_theme.dart';
import 'package:obs_flutter_ui/widgets/studio_sheets.dart';
import 'package:obs_flutter_ui/widgets/tc_general_settings.dart';

class _FakeStreamBridge extends ObsBridge {
  ObsDirectSettings savedSettings;
  final ObsStudioState state = const ObsStudioState(connected: true);
  final ObsMultistreamState multistream = const ObsMultistreamState();
  bool clearErrorCalled = false;

  _FakeStreamBridge({required this.savedSettings});

  @override
  Future<ObsDirectSettings> getSettings() async =>
      ObsDirectSettings.fromJson(savedSettings.toJson());

  @override
  Future<bool> saveSettings(ObsDirectSettings settings) async {
    savedSettings = ObsDirectSettings.fromJson(settings.toJson());
    return true;
  }

  @override
  Future<void> setDefaultUiMode(String mode) async {}

  @override
  Future<ObsStudioState> getState({
    bool includeSceneDetails = true,
    ObsStudioState? previous,
  }) async => state;

  @override
  Future<ObsMultistreamState> getMultistream() async => multistream;

  @override
  Future<ObsActionResult> executeAction(Map<String, dynamic> action) async {
    if (action['action'] == 'clear_stream_error') {
      clearErrorCalled = true;
      return const ObsActionResult(ok: true);
    }
    return const ObsActionResult(ok: true);
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('Stream server normalization & validation', () {
    test('normalizeStreamServer keeps empty servers empty by default', () {
      for (final id in const ['youtube', 'facebook', 'twitch', 'kick', 'tiktok']) {
        expect(normalizeStreamServer('', platformId: id), isEmpty);
      }
      expect(
        normalizeStreamServer(
          '',
          platformId: 'youtube',
          fillDefault: true,
        ),
        'rtmps://a.rtmps.youtube.com:443/live2',
      );
      expect(
        normalizeStreamServer('rtmps://a.rtmp.youtube.com/live2'),
        'rtmps://a.rtmps.youtube.com:443/live2',
      );
    });

    test('validateStreamEndpoint reports clear Spanish errors for missing server or key', () {
      expect(
        validateStreamEndpoint(server: '', key: '', platformId: 'youtube'),
        contains('Falta configurar el servidor'),
      );
      expect(
        validateStreamEndpoint(server: 'rtmps://', key: 'abc', platformId: 'youtube'),
        contains('incompleta'),
      );
      expect(
        validateStreamEndpoint(
          server: 'rtmps://a.rtmps.youtube.com:443/live2',
          key: '',
          platformId: 'youtube',
        ),
        contains('Falta la clave de transmisión'),
      );
      expect(
        validateStreamEndpoint(
          server: 'rtmps://a.rtmps.youtube.com:443/live2',
          key: 'xxxx-yyyy',
          platformId: 'youtube',
        ),
        isNull,
      );
    });
  });

  testWidgets(
    'Platforms start empty on first visit and persist independently when loaded',
    (tester) async {
      final bridge = _FakeStreamBridge(savedSettings: ObsDirectSettings());
      bool closed = false;

      await tester.pumpWidget(
        MaterialApp(
          theme: ThemeData.dark(),
          home: Scaffold(
            body: TcGeneralSettingsScreen(
              bridge: bridge,
              initialSettings: ObsDirectSettings(),
              initialUiMode: 'flutter',
              state: const ObsStudioState(connected: true),
              hasDesktopFallback: false,
              operatorDockEnabled: true,
              oneHandEnabled: false,
              onClose: () => closed = true,
              onSettingsSaved: () async {},
              onUiModeChanged: (_) {},
              onOperatorDockChanged: (_) {},
              onOneHandChanged: (_) async {},
              onSwitchToQt: () async {},
              onOpenMultistream: () async {},
              onOpenSafeLock: () async {},
              onOpenPcRemote: () async {},
              onOpenPerformance: () async {},
              onOpenStats: () async {},
              onSnack: (_, {isError = false}) {},
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      Future<void> tapPlatform(String id) async {
        final chip = find.byKey(ValueKey('settings-platform-$id'));
        await tester.ensureVisible(chip);
        await tester.tap(chip);
        await tester.pumpAndSettle();
      }

      TextField serverField() => tester.widget<TextField>(
        find.byKey(const ValueKey('settings-stream-server')),
      );
      TextField keyField() => tester.widget<TextField>(
        find.byKey(const ValueKey('settings-stream-key')),
      );

      // Every platform starts completely empty on first selection.
      for (final id in const ['youtube', 'kick', 'twitch', 'tiktok', 'facebook']) {
        await tapPlatform(id);
        expect(serverField().controller!.text, isEmpty, reason: '$id server should start empty');
        expect(keyField().controller!.text, isEmpty, reason: '$id key should start empty');
      }

      // Load Kick credentials using official helper + key.
      await tapPlatform('kick');
      final fillOfficial = find.byKey(
        const ValueKey('settings-fill-official-server'),
      );
      await tester.ensureVisible(fillOfficial);
      await tester.tap(fillOfficial);
      await tester.pumpAndSettle();
      expect(
        serverField().controller!.text,
        presetForId('kick').defaultServer,
      );
      await tester.enterText(
        find.byKey(const ValueKey('settings-stream-key')),
        'kick_live_secret_123',
      );
      await tester.pumpAndSettle();

      // Switch to YouTube -> still empty on first visit!
      await tapPlatform('youtube');
      expect(serverField().controller!.text, isEmpty);
      expect(keyField().controller!.text, isEmpty);

      // Load YouTube credentials.
      await tester.enterText(
        find.byKey(const ValueKey('settings-stream-server')),
        'rtmps://a.rtmps.youtube.com:443/live2',
      );
      await tester.enterText(
        find.byKey(const ValueKey('settings-stream-key')),
        'yt-key-9999',
      );
      await tester.pumpAndSettle();

      // Switch back to Kick -> saved credentials restored!
      await tapPlatform('kick');
      expect(
        serverField().controller!.text,
        presetForId('kick').defaultServer,
      );
      expect(keyField().controller!.text, 'kick_live_secret_123');

      // Switch to Twitch -> still empty!
      await tapPlatform('twitch');
      expect(serverField().controller!.text, isEmpty);
      expect(keyField().controller!.text, isEmpty);

      // Save with YouTube active and verify per-platform storage persisted.
      await tapPlatform('youtube');
      await tester.tap(find.byKey(const ValueKey('settings-apply-button')));
      await tester.pumpAndSettle();

      expect(closed, isTrue);
      expect(bridge.savedSettings.platform, 'youtube');
      expect(
        bridge.savedSettings.profileFor('youtube').server,
        'rtmps://a.rtmps.youtube.com:443/live2',
      );
      expect(bridge.savedSettings.profileFor('youtube').key, 'yt-key-9999');
      expect(
        bridge.savedSettings.profileFor('kick').server,
        presetForId('kick').defaultServer,
      );
      expect(
        bridge.savedSettings.profileFor('kick').key,
        'kick_live_secret_123',
      );
      expect(bridge.savedSettings.hasSavedProfile('twitch'), isFalse);
      expect(bridge.savedSettings.hasSavedProfile('tiktok'), isFalse);
    },
  );

  testWidgets(
    'Multistream sheet shows inline Spanish error when server or key is missing',
    (tester) async {
      final bridge = _FakeStreamBridge(
        savedSettings: ObsDirectSettings(
          platform: 'youtube',
          server: 'rtmps://a.rtmps.youtube.com:443/live2',
          key: '',
        ),
      );
      String? lastSnack;

      await tester.pumpWidget(
        MaterialApp(
          theme: ThemeData.dark(),
          home: Scaffold(
            body: Builder(
              builder: (ctx) => ElevatedButton(
                onPressed: () => showMultistreamGoLiveSheet(
                  context: ctx,
                  bridge: bridge,
                  palette: TcThemeController.instance.obsPalette,
                  studioState: const ObsStudioState(connected: true),
                  onStateChanged: () async {},
                  onSnack: (m, {isError = false}) => lastSnack = m,
                ),
                child: const Text('Abrir'),
              ),
            ),
          ),
        ),
      );

      await tester.tap(find.text('Abrir'));
      await tester.pumpAndSettle();

      await tester.tap(find.byKey(const ValueKey('multistream-start-selected')));
      await tester.pumpAndSettle();

      expect(
        find.byKey(const ValueKey('multistream-error-banner')),
        findsOneWidget,
      );
      expect(lastSnack, contains('Falta la clave de transmisión'));
    },
  );

  testWidgets(
    'StudioHomeScreen shows stream error dialog and banner when native streamError arrives',
    (tester) async {
      const channel = MethodChannel('org.obsandroid.port/studio');
      final binding = TestDefaultBinaryMessengerBinding.instance;
      bool streamErrorCleared = false;
      String currentStreamError =
          'El servidor rechazó la transmisión. Verifica que tu clave de stream sea correcta.';
      int currentStreamErrorSeq = 1;

      binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
        call,
      ) async {
        switch (call.method) {
          case 'getDefaultUiMode':
            return 'flutter';
          case 'hasQtFallback':
            return false;
          case 'getBrowserDocks':
            return '[]';
          case 'uiPrefs':
            return {'tcTheme': 'dark', 'operatorDock': true};
          case 'getMultistream':
            return jsonEncode({
              'targets': [],
              'vertical': {'configured': false},
              'extraActiveCount': 0,
            });
          case 'getAudioLevels':
            return '{}';
          case 'attachPreview':
          case 'attachStudioPreview':
            return 1;
          case 'detachPreview':
          case 'detachStudioPreview':
          case 'browserDockSuspend':
          case 'setSafeLockMode':
            return null;
          case 'executeAction':
            final raw = call.arguments?['json'] as String? ?? '{}';
            final decoded = jsonDecode(raw) as Map<String, dynamic>;
            if (decoded['action'] == 'clear_stream_error') {
              streamErrorCleared = true;
              currentStreamError = '';
            }
            return jsonEncode({'ok': true});
          case 'getState':
            return jsonEncode({
              'engineMode': 'direct',
              'streaming': false,
              'recording': false,
              'studioMode': false,
              'reconnecting': false,
              'hasStreamConfig': true,
              'platform': 'youtube',
              'server': 'rtmps://a.rtmps.youtube.com:443/live2',
              'streamError': currentStreamError,
              'streamErrorSeq': currentStreamErrorSeq,
              'fps': 30.0,
              'baseW': 1920,
              'baseH': 1080,
              'activeScene': 'Escena',
              'previewScene': 'Escena',
              'scenes': ['Escena'],
              'sources': [],
              'audio': [],
              'bugs': [],
              'allVideoSources': [],
            });
          default:
            return null;
        }
      });
      addTearDown(() {
        binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, null);
      });

      await tester.pumpWidget(const ObsMobileStudioApp());
      await tester.pump(const Duration(milliseconds: 200));
      await tester.pump(const Duration(milliseconds: 200));

      expect(find.byKey(const ValueKey('stream-error-dialog')), findsOneWidget);
      expect(find.byKey(const ValueKey('stream-error-banner')), findsOneWidget);
      expect(
        find.textContaining('Clave o canal rechazado por el servidor'),
        findsWidgets,
      );

      await tester.tap(find.text('Cerrar'));
      await tester.pump(const Duration(milliseconds: 200));
      expect(streamErrorCleared, isTrue);
      expect(find.byKey(const ValueKey('stream-error-dialog')), findsNothing);
    },
  );
}
