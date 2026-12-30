// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:obs_flutter_ui/l10n/app_l10n.dart';
import 'package:obs_flutter_ui/l10n/l10n_en_us.dart';
import 'package:obs_flutter_ui/l10n/l10n_pt_br.dart';
import 'package:obs_flutter_ui/main.dart';
import 'package:obs_flutter_ui/theme/tc_theme.dart';

/// Extracts every literal string passed as the first argument to `tr(...)`
/// across `lib/` (excluding `lib/l10n/`).
Set<String> _extractLiteralTrKeys(Directory libDir) {
  final keys = <String>{};

  String unescape(String body, bool isRaw) {
    if (isRaw) return body;
    final out = StringBuffer();
    var i = 0;
    while (i < body.length) {
      final c = body[i];
      if (c == r'\' && i + 1 < body.length) {
        final nxt = body[i + 1];
        switch (nxt) {
          case 'n':
            out.write('\n');
            i += 2;
          case 'r':
            out.write('\r');
            i += 2;
          case 't':
            out.write('\t');
            i += 2;
          case r'\':
            out.write(r'\');
            i += 2;
          case "'":
            out.write("'");
            i += 2;
          case '"':
            out.write('"');
            i += 2;
          case r'$':
            out.write(r'$');
            i += 2;
          default:
            out.write(nxt);
            i += 2;
        }
      } else {
        out.write(c);
        i += 1;
      }
    }
    return out.toString();
  }

  (String?, int) readString(String src, int pos) {
    var p = pos;
    var isRaw = false;
    if (p < src.length &&
        src[p] == 'r' &&
        p + 1 < src.length &&
        (src[p + 1] == "'" || src[p + 1] == '"')) {
      isRaw = true;
      p++;
    }
    if (p >= src.length || (src[p] != "'" && src[p] != '"')) {
      return (null, pos);
    }
    final q = src[p];
    final triple = p + 2 < src.length && src.substring(p, p + 3) == '$q$q$q';
    final delim = triple ? '$q$q$q' : q;
    p += delim.length;
    final start = p;
    while (p < src.length) {
      if (!isRaw && src[p] == r'\') {
        p += 2;
        continue;
      }
      if (p + delim.length <= src.length &&
          src.substring(p, p + delim.length) == delim) {
        return (unescape(src.substring(start, p), isRaw), p + delim.length);
      }
      p++;
    }
    return (null, pos);
  }

  int skipWs(String src, int pos) {
    var p = pos;
    while (p < src.length) {
      final code = src.codeUnitAt(p);
      if (code == 32 || code == 9 || code == 10 || code == 13) {
        p++;
      } else if (p + 1 < src.length && src[p] == '/' && src[p + 1] == '/') {
        final nl = src.indexOf('\n', p);
        p = nl == -1 ? src.length : nl + 1;
      } else if (p + 1 < src.length && src[p] == '/' && src[p + 1] == '*') {
        final end = src.indexOf('*/', p + 2);
        p = end == -1 ? src.length : end + 2;
      } else {
        break;
      }
    }
    return p;
  }

  (String?, int) readConcat(String src, int pos) {
    var cur = skipWs(src, pos);
    final (first, nxt) = readString(src, cur);
    if (first == null) return (null, pos);
    final buf = StringBuffer(first);
    cur = nxt;
    while (true) {
      final peek = skipWs(src, cur);
      final (part, nxt2) = readString(src, peek);
      if (part != null) {
        buf.write(part);
        cur = nxt2;
        continue;
      }
      if (peek < src.length && src[peek] == '+') {
        final peek2 = skipWs(src, peek + 1);
        final (part3, nxt3) = readString(src, peek2);
        if (part3 != null) {
          buf.write(part3);
          cur = nxt3;
          continue;
        }
      }
      break;
    }
    return (buf.toString(), cur);
  }

  bool isIdentChar(int c) =>
      (c >= 48 && c <= 57) ||
      (c >= 65 && c <= 90) ||
      (c >= 97 && c <= 122) ||
      c == 95 ||
      c == 36 ||
      c == 46;

  for (final entity in libDir.listSync(recursive: true)) {
    if (entity is! File || !entity.path.endsWith('.dart')) continue;
    final normPath = entity.path.replaceAll(r'\', '/');
    if (normPath.contains('/l10n/')) continue;
    final src = entity.readAsStringSync();
    var i = 0;
    while (i < src.length) {
      if (i + 1 < src.length && src[i] == '/' && src[i + 1] == '/') {
        final nl = src.indexOf('\n', i);
        i = nl == -1 ? src.length : nl + 1;
        continue;
      }
      if (i + 1 < src.length && src[i] == '/' && src[i + 1] == '*') {
        final end = src.indexOf('*/', i + 2);
        i = end == -1 ? src.length : end + 2;
        continue;
      }
      if (src[i] == "'" ||
          src[i] == '"' ||
          (src[i] == 'r' &&
              i + 1 < src.length &&
              (src[i + 1] == "'" || src[i + 1] == '"'))) {
        final (s, nxt) = readString(src, i);
        if (s != null) {
          i = nxt;
          continue;
        }
      }
      if (i + 3 <= src.length &&
          src.substring(i, i + 3) == 'tr(' &&
          (i == 0 || !isIdentChar(src.codeUnitAt(i - 1)))) {
        final (val, endPos) = readConcat(src, i + 3);
        if (val != null) {
          final after = skipWs(src, endPos);
          if (after < src.length && (src[after] == ',' || src[after] == ')')) {
            keys.add(val);
          }
        }
        i += 3;
        continue;
      }
      i++;
    }
  }
  return keys;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('org.obsandroid.port/studio');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  setUp(() {
    TcThemeController.instance.applyFromNative('dark');
    AppLanguageController.instance.resetForTest();
  });

  tearDown(() {
    AppLanguageController.instance.resetForTest();
    messenger.setMockMethodCallHandler(channel, null);
  });

  group('AppLanguage & catalog integrity', () {
    test('AppLanguage.fromCode normalizes locale variants and defaults to es-ES', () {
      expect(AppLanguage.fromCode(null), AppLanguage.es);
      expect(AppLanguage.fromCode(''), AppLanguage.es);
      expect(AppLanguage.fromCode('es'), AppLanguage.es);
      expect(AppLanguage.fromCode('es-ES'), AppLanguage.es);
      expect(AppLanguage.fromCode('es_PY'), AppLanguage.es);
      expect(AppLanguage.fromCode('pt'), AppLanguage.ptBr);
      expect(AppLanguage.fromCode('pt-BR'), AppLanguage.ptBr);
      expect(AppLanguage.fromCode('pt_br'), AppLanguage.ptBr);
      expect(AppLanguage.fromCode('pt-PT'), AppLanguage.ptBr);
      expect(AppLanguage.fromCode('en'), AppLanguage.en);
      expect(AppLanguage.fromCode('en-US'), AppLanguage.en);
      expect(AppLanguage.fromCode('en_GB'), AppLanguage.en);
      expect(AppLanguage.fromCode('fr-FR'), AppLanguage.es);
    });

    test('pt-BR and en-US catalogs have full key parity, non-empty values, and matching placeholders', () {
      expect(kStringsPtBr, isNotEmpty);
      expect(kStringsEnUs, isNotEmpty);
      expect(kStringsPtBr.keys.toSet(), equals(kStringsEnUs.keys.toSet()));

      final phRe = RegExp(r'\{[a-zA-Z0-9_]+\}');
      for (final key in kStringsPtBr.keys) {
        final pt = kStringsPtBr[key]!;
        final en = kStringsEnUs[key]!;
        expect(pt.trim(), isNotEmpty, reason: 'Empty pt-BR for "$key"');
        expect(en.trim(), isNotEmpty, reason: 'Empty en-US for "$key"');

        final keyPh = phRe.allMatches(key).map((m) => m.group(0)!).toList()
          ..sort();
        final ptPh = phRe.allMatches(pt).map((m) => m.group(0)!).toList()
          ..sort();
        final enPh = phRe.allMatches(en).map((m) => m.group(0)!).toList()
          ..sort();
        expect(ptPh, equals(keyPh), reason: 'pt-BR placeholder mismatch: "$key" -> "$pt"');
        expect(enPh, equals(keyPh), reason: 'en-US placeholder mismatch: "$key" -> "$en"');
      }
    });

    test('every literal tr(...) call in lib/ exists in both pt-BR and en-US catalogs', () {
      final libDir = Directory('lib');
      expect(libDir.existsSync(), isTrue);
      final usedKeys = _extractLiteralTrKeys(libDir);
      expect(usedKeys.length, greaterThan(500));

      final missingPt = usedKeys.where((k) => !kStringsPtBr.containsKey(k)).toList();
      final missingEn = usedKeys.where((k) => !kStringsEnUs.containsKey(k)).toList();
      expect(missingPt, isEmpty, reason: 'Missing pt-BR keys: ${missingPt.take(10)}');
      expect(missingEn, isEmpty, reason: 'Missing en-US keys: ${missingEn.take(10)}');
    });

    test('tr() interpolates placeholders in all three languages', () {
      AppLanguageController.instance.applyFromNative('es-ES');
      expect(
        tr('Escenas ({count})', {'count': 4}),
        equals('Escenas (4)'),
      );
      AppLanguageController.instance.applyFromNative('pt-BR');
      expect(
        tr('Escenas ({count})', {'count': 4}),
        contains('4'),
      );
      expect(
        tr('Escenas ({count})', {'count': 4}),
        isNot(equals('Escenas (4)')),
      );
      AppLanguageController.instance.applyFromNative('en-US');
      expect(
        tr('Escenas ({count})', {'count': 4}),
        equals('Scenes (4)'),
      );
    });
  });

  group('General Settings language selector & Qt<->Flutter sync', () {
    void installMockHost({
      required String initialLanguage,
      required List<String> setLanguageCalls,
    }) {
      var persistedLanguage = initialLanguage;
      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'getState':
            return jsonEncode({
              'connected': true,
              'baseW': 1920,
              'baseH': 1080,
              'fps': 30.0,
              'activeScene': 'Escena 1',
              'previewScene': 'Escena 2',
              'scenes': ['Escena 1', 'Escena 2'],
              'sources': [
                {'id': 1, 'name': 'Cámara', 'visible': true},
              ],
              'audio': [
                {'name': 'Micrófono', 'volume': 0.85, 'muted': false},
              ],
              'studioMode': false,
            });
          case 'getSettings':
            return jsonEncode({
              'platform': 'youtube',
              'vBitrate': 6000,
              'baseW': 1920,
              'baseH': 1080,
              'outW': 1920,
              'outH': 1080,
              'fps': 30,
              'language': persistedLanguage,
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
          case 'getLanguage':
            return persistedLanguage;
          case 'setLanguage':
            final lang = call.arguments['language'] as String;
            persistedLanguage = lang;
            setLanguageCalls.add(lang);
            return lang;
          case 'uiPrefs':
            final args = call.arguments as Map?;
            if (args?['language'] is String) {
              persistedLanguage = args!['language'] as String;
            }
            return {
              'tcTheme': 'dark',
              'operatorDock': true,
              'language': persistedLanguage,
            };
          case 'getOnDemandModules':
            return '[]';
          case 'getHlsUrl':
            return '';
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
    }

    testWidgets(
      'switching Español -> Português (Brasil) -> English -> Español updates General Settings and main shell live and persists via bridge',
      (WidgetTester tester) async {
        tester.view.physicalSize = const Size(840, 480);
        tester.view.devicePixelRatio = 1;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        final setLangCalls = <String>[];
        installMockHost(
          initialLanguage: 'es-ES',
          setLanguageCalls: setLangCalls,
        );

        await tester.pumpWidget(const ObsMobileStudioApp());
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 150));

        expect(AppLanguageController.instance.value, AppLanguage.es);

        // Open General Settings
        final settingsBtn = find.byKey(const ValueKey('open-general-settings'));
        await tester.ensureVisible(settingsBtn);
        await tester.pump();
        await tester.tap(settingsBtn);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));

        expect(find.byKey(const ValueKey('general-settings-screen')), findsOneWidget);
        expect(find.byKey(const ValueKey('settings-language-section')), findsOneWidget);
        expect(find.byKey(const ValueKey('settings-language-selector')), findsOneWidget);
        expect(find.text('Ajustes generales'), findsOneWidget);
        expect(find.text('Español'), findsOneWidget);
        expect(find.text('Português (Brasil)'), findsOneWidget);
        expect(find.text('English'), findsOneWidget);

        // Switch to Brazilian Portuguese
        await tester.ensureVisible(find.text('Português (Brasil)'));
        await tester.pump();
        await tester.tap(find.text('Português (Brasil)'));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));

        expect(AppLanguageController.instance.value, AppLanguage.ptBr);
        expect(setLangCalls, contains('pt-BR'));
        expect(find.text(kStringsPtBr['Ajustes generales']!), findsOneWidget);
        expect(find.text('Ajustes generales'), findsNothing);

        // Switch to English
        await tester.tap(find.text('English'));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));

        expect(AppLanguageController.instance.value, AppLanguage.en);
        expect(setLangCalls, contains('en-US'));
        expect(find.text(kStringsEnUs['Ajustes generales']!), findsOneWidget);
        expect(find.text(kStringsEnUs['Idioma']!), findsOneWidget);

        // Close Settings and verify Production drawer tabs are in English
        await tester.tap(find.byKey(const ValueKey('settings-close-button')));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));

        await tester.tap(find.byKey(const ValueKey('production-menu-button')));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 200));
        expect(find.text(kStringsEnUs['Escenas']!), findsWidgets);
        expect(find.text(kStringsEnUs['Fuentes']!), findsWidgets);

        // Switch back to Spanish
        AppLanguageController.instance.setLanguage(AppLanguage.es);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));
        expect(setLangCalls.last, 'es-ES');
        expect(find.text('Escenas'), findsWidgets);
        expect(find.text('Fuentes'), findsWidgets);
      },
    );

    testWidgets(
      'boots directly into pt-BR when persisted by Qt (uiPrefs language = pt-BR)',
      (WidgetTester tester) async {
        tester.view.physicalSize = const Size(390, 840);
        tester.view.devicePixelRatio = 1;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        final setLangCalls = <String>[];
        installMockHost(
          initialLanguage: 'pt-BR',
          setLanguageCalls: setLangCalls,
        );

        await tester.pumpWidget(const ObsMobileStudioApp());
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 150));

        expect(AppLanguageController.instance.value, AppLanguage.ptBr);
        // applyFromNative must NOT echo a redundant setLanguage write on startup
        expect(setLangCalls, isEmpty);

        final settingsBtn = find.byKey(const ValueKey('open-general-settings'));
        await tester.ensureVisible(settingsBtn);
        await tester.pump();
        await tester.tap(settingsBtn);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));
        expect(find.text(kStringsPtBr['Ajustes generales']!), findsOneWidget);
        expect(find.byKey(const ValueKey('settings-language-selector')), findsOneWidget);
      },
    );

    testWidgets(
      'boots directly into en-US when persisted by Qt (uiPrefs language = en-US)',
      (WidgetTester tester) async {
        tester.view.physicalSize = const Size(840, 480);
        tester.view.devicePixelRatio = 1;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        final setLangCalls = <String>[];
        installMockHost(
          initialLanguage: 'en-US',
          setLanguageCalls: setLangCalls,
        );

        await tester.pumpWidget(const ObsMobileStudioApp());
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 150));

        expect(AppLanguageController.instance.value, AppLanguage.en);
        expect(setLangCalls, isEmpty);

        final settingsBtn = find.byKey(const ValueKey('open-general-settings'));
        await tester.ensureVisible(settingsBtn);
        await tester.pump();
        await tester.tap(settingsBtn);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 250));
        expect(find.text(kStringsEnUs['Ajustes generales']!), findsOneWidget);
      },
    );
  });
}
