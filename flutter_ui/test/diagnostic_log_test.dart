// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:obs_flutter_ui/l10n/app_l10n.dart';
import 'package:obs_flutter_ui/services/obs_bridge.dart';
import 'package:obs_flutter_ui/theme/obs_theme.dart';
import 'package:obs_flutter_ui/widgets/mobile_performance.dart';
import 'package:obs_flutter_ui/widgets/studio_pro_widgets.dart';
import 'package:obs_flutter_ui/widgets/tc_general_settings.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('org.obsandroid.port/studio');

  tearDown(() {
    AppLanguageController.instance.setLanguage(AppLanguage.es);
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  testWidgets('General Settings shares and saves diagnostic log via bridge', (
    tester,
  ) async {
    final calls = <String>[];
    final snacks = <String>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call.method);
          switch (call.method) {
            case 'getEncoderCapabilities':
              return '{}';
            case 'getHlsBaseUrl':
              return '';
            case 'getOnDemandModules':
              return '[]';
            case 'shareDiagnosticLog':
              return {
                'ok': true,
                'message': 'Log listo para compartir (128 KB · sin claves privadas).',
              };
            case 'saveDiagnosticLog':
              return {
                'ok': true,
                'message': 'Log de diagnóstico guardado (128 KB, sin claves privadas).',
              };
            default:
              return null;
          }
        });

    tester.view.physicalSize = const Size(960, 800);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(() {
      tester.view.resetPhysicalSize();
      tester.view.resetDevicePixelRatio();
    });

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: TcGeneralSettingsScreen(
            bridge: ObsBridge(),
            initialSettings: ObsDirectSettings(),
            initialUiMode: 'flutter',
            state: const ObsStudioState(connected: true),
            hasDesktopFallback: true,
            operatorDockEnabled: false,
            oneHandEnabled: false,
            onClose: () {},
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
            onSnack: (msg, {bool isError = false}) => snacks.add(msg),
          ),
        ),
      ),
    );
    await tester.pump();

    final shareBtn = find.byKey(const ValueKey('diag-share-log-btn'));
    expect(shareBtn, findsOneWidget);
    await tester.ensureVisible(shareBtn);
    await tester.pump();

    await tester.tap(shareBtn);
    await tester.pump();
    expect(calls, contains('shareDiagnosticLog'));
    expect(snacks.last, contains('128 KB'));

    final saveBtn = find.byKey(const ValueKey('diag-save-log-btn'));
    await tester.ensureVisible(saveBtn);
    await tester.tap(saveBtn);
    await tester.pump();
    expect(calls, contains('saveDiagnosticLog'));
  });

  testWidgets('Stats sheet and MobilePerformanceSheet expose Share Diagnostic Log', (
    tester,
  ) async {
    final calls = <String>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call.method);
          if (call.method == 'mobilePolicy') {
            return '{"selected":"AUTO","effective":"BALANCED","automatic":"BALANCED","ram":8192,"cores":8,"thermal":0,"guard":false,"preview":24,"browser":30,"soc":"TestSoC"}';
          }
          if (call.method == 'shareDiagnosticLog') {
            return {'ok': true, 'message': 'Log listo para compartir.'};
          }
          return null;
        });

    final bridge = ObsBridge();
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: MobilePerformanceSheet(
            bridge: bridge,
            palette: kObsThemes.first,
            oneHand: false,
            onLayout: (_) {},
          ),
        ),
      ),
    );
    await tester.pump();
    final perfBtn = find.byKey(const ValueKey('perf-share-diag-log-btn'));
    await tester.scrollUntilVisible(perfBtn, 300);
    await tester.tap(perfBtn);
    await tester.pump();
    expect(calls, contains('shareDiagnosticLog'));

    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (ctx) => ElevatedButton(
            onPressed: () => showStatsSheet(
              context: ctx,
              palette: kObsThemes.first,
              stateProvider: () => const ObsStudioState(connected: true),
              bridge: bridge,
            ),
            child: const Text('open'),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    final statsBtn = find.byKey(const ValueKey('stats-share-diag-log-btn'));
    expect(statsBtn, findsOneWidget);
    await tester.ensureVisible(statsBtn);
    await tester.tap(statsBtn);
    await tester.pump();
    expect(calls.where((c) => c == 'shareDiagnosticLog').length, 2);
  });
}
