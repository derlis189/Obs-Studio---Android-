// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';

import 'l10n_en_us.dart';
import 'l10n_pt_br.dart';

/// Supported UI languages synchronized with OBS Studio (`user.ini` `[General] Language`)
/// and Android `obs_android_prefs` across both Flutter (Mobile) and Qt (Desktop).
enum AppLanguage {
  es('es-ES', 'Español', Locale('es', 'ES')),
  ptBr('pt-BR', 'Português (Brasil)', Locale('pt', 'BR')),
  en('en-US', 'English', Locale('en', 'US'));

  const AppLanguage(this.code, this.nativeName, this.locale);

  final String code;
  final String nativeName;
  final Locale locale;

  static AppLanguage fromCode(String? raw) {
    if (raw == null || raw.trim().isEmpty) return AppLanguage.es;
    final clean = raw.trim().replaceAll('_', '-').toLowerCase();
    if (clean.startsWith('pt')) return AppLanguage.ptBr;
    if (clean.startsWith('en')) return AppLanguage.en;
    return AppLanguage.es;
  }
}

/// Global reactive language controller (mirrors [TcThemeController]).
/// Defaults to Spanish (`es-ES`) to preserve existing behavior and widget tests.
class AppLanguageController extends ValueNotifier<AppLanguage> {
  AppLanguageController._() : super(AppLanguage.es);

  static final AppLanguageController instance = AppLanguageController._();

  /// Hook invoked whenever the user selects a new language in Flutter UI so
  /// the Android host can persist it to both `SharedPreferences` and `user.ini`.
  ValueChanged<AppLanguage>? onLanguageChanged;

  AppLanguage get current => value;

  void setLanguage(AppLanguage next) {
    if (value == next) return;
    value = next;
    onLanguageChanged?.call(next);
  }

  /// Applies the persisted language loaded from Android/OBS `user.ini`
  /// without echoing a redundant write back to native.
  void applyFromNative(String? code) {
    final next = AppLanguage.fromCode(code);
    if (value != next) {
      value = next;
    }
  }

  /// Resets to default Spanish (for unit/widget test isolation).
  void resetForTest() {
    onLanguageChanged = null;
    value = AppLanguage.es;
  }
}

/// InheritedNotifier scope placed in `MaterialApp.builder` so any descendant
/// depending on [AppL10nScope.of] rebuilds automatically on language changes.
class AppL10nScope extends InheritedNotifier<AppLanguageController> {
  const AppL10nScope({
    super.key,
    required AppLanguageController controller,
    required super.child,
  }) : super(notifier: controller);

  static AppLanguage of(BuildContext context) {
    final scope = context.dependOnInheritedWidgetOfExactType<AppL10nScope>();
    return scope?.notifier?.value ?? AppLanguageController.instance.value;
  }
}

/// Translates a Spanish source string [es] into the currently active
/// [AppLanguage] (`es-ES`, `pt-BR`, or `en-US`) and optionally interpolates
/// `{key}` placeholders from [params].
String tr(String es, [Map<String, Object?>? params]) {
  final lang = AppLanguageController.instance.value;
  String resolved;
  switch (lang) {
    case AppLanguage.es:
      resolved = es;
    case AppLanguage.ptBr:
      resolved = kStringsPtBr[es] ?? es;
    case AppLanguage.en:
      resolved = kStringsEnUs[es] ?? es;
  }
  if (params != null && params.isNotEmpty) {
    for (final entry in params.entries) {
      resolved = resolved.replaceAll('{${entry.key}}', '${entry.value ?? ''}');
    }
  }
  return resolved;
}

/// Convenience helper for translating already-formatted or dynamic messages
/// (for instance, native status/error strings) via exact lookup or fallback.
String trDynamic(String raw) {
  final lang = AppLanguageController.instance.value;
  if (lang == AppLanguage.es || raw.isEmpty) return raw;
  final map = lang == AppLanguage.ptBr ? kStringsPtBr : kStringsEnUs;
  final exact = map[raw];
  if (exact != null) return exact;
  return raw;
}
