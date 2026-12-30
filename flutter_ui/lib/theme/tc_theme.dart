// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import 'obs_theme.dart';

/// Theme identifiers selectable from General Settings (ported from TC Studio).
enum TcThemeId {
  dark('dark', 'Oscuro'),
  blue('blue', 'Azul oscuro'),
  obsGrey('obs_grey', 'Gris'),
  twitch('twitch', 'Lila'),
  light('light', 'Blanco'),
  green('green', 'Verde'),
  red('red', 'Rojo');

  const TcThemeId(this.id, this.label);

  final String id;
  final String label;

  String get localizedLabel => tr(label);

  static TcThemeId fromId(String? id) {
    if (id == null) return TcThemeId.dark;
    for (final theme in values) {
      if (theme.id == id) return theme;
    }
    return TcThemeId.dark;
  }
}

/// Shared geometry for TC Studio operator controls, panels, and settings.
abstract final class TcUi {
  static const double controlRadius = 10;
  static const double sectionRadius = 12;
  static const double panelRadius = 16;
  static const double controlSize = 40;
  static const double gap = 8;
  static const double padding = 12;
  static const Duration motion = Duration(milliseconds: 160);

  static const controlShape = RoundedRectangleBorder(
    borderRadius: BorderRadius.all(Radius.circular(controlRadius)),
  );
}

/// Resolved color set for a given [TcThemeId].
class TcPalette {
  const TcPalette({
    required this.matteBlack,
    required this.panelBlack,
    required this.panelRaised,
    required this.borderGray,
    required this.textPrimary,
    required this.textSecondary,
    required this.accent,
    required this.accentGhost,
    required this.liveRed,
    required this.recordRed,
    required this.kickGreen,
    required this.statusReady,
    required this.statusWarn,
    required this.meterNormal,
    required this.meterWarn,
    required this.meterPeak,
    required this.dockSurface,
    required this.dockOverlay,
    required this.dockInset,
    required this.dockTabSurface,
    required this.softHighlight,
    required this.softShadow,
    required this.systemOverlay,
  });

  final Color matteBlack;
  final Color panelBlack;
  final Color panelRaised;
  final Color borderGray;
  final Color textPrimary;
  final Color textSecondary;
  final Color accent;
  final Color accentGhost;
  final Color liveRed;
  final Color recordRed;
  final Color kickGreen;
  final Color statusReady;
  final Color statusWarn;
  final Color meterNormal;
  final Color meterWarn;
  final Color meterPeak;
  final Color dockSurface;
  final Color dockOverlay;
  final Color dockInset;
  final Color dockTabSurface;
  final Color softHighlight;
  final Color softShadow;
  final int systemOverlay;

  bool get isLight => matteBlack.computeLuminance() > 0.5;

  /// Adapts this TC Studio palette into an [ObsThemePalette] so every native
  /// OBS sheet and editor matches the active TC Studio visual theme seamlessly.
  ObsThemePalette toObsThemePalette(String id, String label) {
    final primaryAccent = isLight
        ? accent
        : (accent.computeLuminance() > 0.65
              ? const Color(0xFF3D8BFF)
              : accent);
    final primarySolid = Color.alphaBlend(
      primaryAccent.withValues(alpha: 0.78),
      panelBlack,
    );
    return ObsThemePalette(
      id: id,
      label: label,
      isDark: !isLight,
      bgWindow: matteBlack,
      bgBase: panelBlack,
      bgPreview: isLight ? const Color(0xFF14161B) : matteBlack,
      bgButton: panelRaised,
      bgButtonHover: Color.alphaBlend(
        textPrimary.withValues(alpha: 0.08),
        panelRaised,
      ),
      border: borderGray,
      borderStrong: Color.alphaBlend(
        textPrimary.withValues(alpha: 0.14),
        borderGray,
      ),
      primary: primarySolid,
      primaryLight: primaryAccent,
      text: textPrimary,
      textMuted: textSecondary,
      liveRed: liveRed,
      recAmber: statusWarn,
      activeGreen: statusReady,
    );
  }
}

const paletteDark = TcPalette(
  matteBlack: Color(0xFF000000),
  panelBlack: Color(0xFF050505),
  panelRaised: Color(0xFF0B0B0B),
  borderGray: Color(0xFF222222),
  textPrimary: Color(0xFFF2F2F2),
  textSecondary: Color(0xFFB7B7B7),
  accent: Color(0xFFE0E0E0),
  accentGhost: Color(0x14FFFFFF),
  liveRed: Color(0xFFE53935),
  recordRed: Color(0xFFC62828),
  kickGreen: Color(0xFF53FC18),
  statusReady: Color(0xFF66BB6A),
  statusWarn: Color(0xFFFFA726),
  meterNormal: Color(0xFF00E676),
  meterWarn: Color(0xFFFFD600),
  meterPeak: Color(0xFFFF1744),
  dockSurface: Color(0xF5050505),
  dockOverlay: Color(0xF2000000),
  dockInset: Color(0xE6000000),
  dockTabSurface: Color(0x22000000),
  softHighlight: Color(0x1FFFFFFF),
  softShadow: Color(0xAA000000),
  systemOverlay: 0xFF000000,
);

const paletteObsGrey = TcPalette(
  matteBlack: Color(0xFF1E1E1E),
  panelBlack: Color(0xFF252525),
  panelRaised: Color(0xFF2D2D2D),
  borderGray: Color(0xFF3C3C3C),
  textPrimary: Color(0xFFE8E8E8),
  textSecondary: Color(0xFFB0B0B0),
  accent: Color(0xFF3D8BFF),
  accentGhost: Color(0x143D8BFF),
  liveRed: Color(0xFFE53935),
  recordRed: Color(0xFFC62828),
  kickGreen: Color(0xFF53FC18),
  statusReady: Color(0xFF66BB6A),
  statusWarn: Color(0xFFFFA726),
  meterNormal: Color(0xFF4CAF50),
  meterWarn: Color(0xFFFFEB3B),
  meterPeak: Color(0xFFF44336),
  dockSurface: Color(0xE62D2D2D),
  dockOverlay: Color(0xCC1E1E1E),
  dockInset: Color(0xAA252525),
  dockTabSurface: Color(0x331E1E1E),
  softHighlight: Color(0x1FFFFFFF),
  softShadow: Color(0xAA000000),
  systemOverlay: 0xFF1E1E1E,
);

const paletteBlue = TcPalette(
  matteBlack: Color(0xFF080D16),
  panelBlack: Color(0xFF0D1420),
  panelRaised: Color(0xFF141F30),
  borderGray: Color(0xFF26364D),
  textPrimary: Color(0xFFF1F5FB),
  textSecondary: Color(0xFFABB8CA),
  accent: Color(0xFF64AFFF),
  accentGhost: Color(0x1464AFFF),
  liveRed: Color(0xFFE53935),
  recordRed: Color(0xFFC62828),
  kickGreen: Color(0xFF53FC18),
  statusReady: Color(0xFF66BB6A),
  statusWarn: Color(0xFFFFA726),
  meterNormal: Color(0xFF42A5F5),
  meterWarn: Color(0xFFFFD600),
  meterPeak: Color(0xFFFF1744),
  dockSurface: Color(0xF5141F30),
  dockOverlay: Color(0xF2080D16),
  dockInset: Color(0xE60D1420),
  dockTabSurface: Color(0x33080D16),
  softHighlight: Color(0x1FFFFFFF),
  softShadow: Color(0xAA000000),
  systemOverlay: 0xFF080D16,
);

const paletteTwitch = TcPalette(
  matteBlack: Color(0xFF0E0E10),
  panelBlack: Color(0xFF18181B),
  panelRaised: Color(0xFF1F1F23),
  borderGray: Color(0xFF2F2F35),
  textPrimary: Color(0xFFEFEFF1),
  textSecondary: Color(0xFFADADB8),
  accent: Color(0xFF9146FF),
  accentGhost: Color(0x149146FF),
  liveRed: Color(0xFFE91916),
  recordRed: Color(0xFFC81E1B),
  kickGreen: Color(0xFF53FC18),
  statusReady: Color(0xFF00C853),
  statusWarn: Color(0xFFFFA726),
  meterNormal: Color(0xFF9146FF),
  meterWarn: Color(0xFFE0B0FF),
  meterPeak: Color(0xFFFF2A85),
  dockSurface: Color(0xE61F1F23),
  dockOverlay: Color(0xCC0E0E10),
  dockInset: Color(0xAA18181B),
  dockTabSurface: Color(0x330E0E10),
  softHighlight: Color(0x1FFFFFFF),
  softShadow: Color(0xAA000000),
  systemOverlay: 0xFF0E0E10,
);

const paletteLight = TcPalette(
  matteBlack: Color(0xFFECEEF2),
  panelBlack: Color(0xFFFFFFFF),
  panelRaised: Color(0xFFF5F6F8),
  borderGray: Color(0xFFD3D8DF),
  textPrimary: Color(0xFF15181E),
  textSecondary: Color(0xFF5A6270),
  accent: Color(0xFF1D5FD3),
  accentGhost: Color(0x141D5FD3),
  liveRed: Color(0xFFD32F2F),
  recordRed: Color(0xFFB71C1C),
  kickGreen: Color(0xFF2FA90A),
  statusReady: Color(0xFF2E7D32),
  statusWarn: Color(0xFFE68A00),
  meterNormal: Color(0xFF0288D1),
  meterWarn: Color(0xFFF57C00),
  meterPeak: Color(0xFFD32F2F),
  dockSurface: Color(0xFFFFFFFF),
  dockOverlay: Color(0xFFF0F2F5),
  dockInset: Color(0xFFECEEF2),
  dockTabSurface: Color(0x14000000),
  softHighlight: Color(0x14000000),
  softShadow: Color(0x33000000),
  systemOverlay: 0xFFECEEF2,
);

const paletteGreen = TcPalette(
  matteBlack: Color(0xFF09130D),
  panelBlack: Color(0xFF101C14),
  panelRaised: Color(0xFF17281B),
  borderGray: Color(0xFF2D4532),
  textPrimary: Color(0xFFEDFAF0),
  textSecondary: Color(0xFFA9C4AD),
  accent: Color(0xFF53FC18),
  accentGhost: Color(0x1453FC18),
  liveRed: Color(0xFFEF5350),
  recordRed: Color(0xFFE53935),
  kickGreen: Color(0xFF53FC18),
  statusReady: Color(0xFF66BB6A),
  statusWarn: Color(0xFFFFA726),
  meterNormal: Color(0xFF53FC18),
  meterWarn: Color(0xFFFFD600),
  meterPeak: Color(0xFFFF5252),
  dockSurface: Color(0xE617281B),
  dockOverlay: Color(0xCC09130D),
  dockInset: Color(0xAA101C14),
  dockTabSurface: Color(0x3309130D),
  softHighlight: Color(0x1FFFFFFF),
  softShadow: Color(0xAA000000),
  systemOverlay: 0xFF09130D,
);

const paletteRed = TcPalette(
  matteBlack: Color(0xFF160E0F),
  panelBlack: Color(0xFF211517),
  panelRaised: Color(0xFF2D1B1D),
  borderGray: Color(0xFF4A2C30),
  textPrimary: Color(0xFFFFF2F3),
  textSecondary: Color(0xFFD7B0B5),
  accent: Color(0xFFFF3B3B),
  accentGhost: Color(0x14FF3B3B),
  liveRed: Color(0xFFEF5350),
  recordRed: Color(0xFFE53935),
  kickGreen: Color(0xFF53FC18),
  statusReady: Color(0xFF66BB6A),
  statusWarn: Color(0xFFFFA726),
  meterNormal: Color(0xFF00E676),
  meterWarn: Color(0xFFFFD600),
  meterPeak: Color(0xFFFF5252),
  dockSurface: Color(0xE62D1B1D),
  dockOverlay: Color(0xCC160E0F),
  dockInset: Color(0xAA211517),
  dockTabSurface: Color(0x33160E0F),
  softHighlight: Color(0x1FFFFFFF),
  softShadow: Color(0xAA000000),
  systemOverlay: 0xFF160E0F,
);

const Map<TcThemeId, TcPalette> tcPalettes = {
  TcThemeId.dark: paletteDark,
  TcThemeId.blue: paletteBlue,
  TcThemeId.obsGrey: paletteObsGrey,
  TcThemeId.twitch: paletteTwitch,
  TcThemeId.light: paletteLight,
  TcThemeId.green: paletteGreen,
  TcThemeId.red: paletteRed,
};

/// Reactive holder for the active TC Studio UI theme.
class TcThemeController extends ValueNotifier<TcThemeId> {
  TcThemeController() : super(TcThemeId.dark);

  static final TcThemeController instance = TcThemeController();

  void Function(TcThemeId theme)? onThemeChanged;

  TcPalette get palette => tcPalettes[value] ?? paletteDark;

  ObsThemePalette get obsPalette =>
      palette.toObsThemePalette('tc.${value.id}', value.localizedLabel);

  bool get isLight => value == TcThemeId.light;

  void setTheme(TcThemeId theme) {
    if (value == theme) return;
    value = theme;
    onThemeChanged?.call(theme);
  }

  void applyFromNative(String? id) {
    final theme = TcThemeId.fromId(id);
    if (value != theme) value = theme;
  }
}

/// Keeps solid action labels readable in every selectable TC Studio palette.
Color foregroundOn(Color background) =>
    background.computeLuminance() > .179 ? Colors.black : Colors.white;

/// Builds the Material 3 theme matching TC Studio's exact control defaults.
ThemeData buildTcTheme(TcThemeId id) {
  final p = tcPalettes[id]!;
  final brightness = id == TcThemeId.light ? Brightness.light : Brightness.dark;
  final scheme =
      ColorScheme.fromSeed(
        seedColor: p.accent,
        brightness: brightness,
      ).copyWith(
        primary: p.accent,
        onPrimary: foregroundOn(p.accent),
        primaryContainer: Color.alphaBlend(
          p.accent.withValues(alpha: .16),
          p.panelBlack,
        ),
        onPrimaryContainer: p.textPrimary,
        secondary: p.accent,
        onSecondary: foregroundOn(p.accent),
        secondaryContainer: Color.alphaBlend(
          p.accent.withValues(alpha: .16),
          p.panelBlack,
        ),
        onSecondaryContainer: p.textPrimary,
        surface: p.panelBlack,
        surfaceContainerLowest: p.matteBlack,
        surfaceContainerLow: p.panelBlack,
        surfaceContainer: p.panelRaised,
        surfaceContainerHigh: p.panelRaised,
        surfaceContainerHighest: p.panelRaised,
        onSurface: p.textPrimary,
        onSurfaceVariant: p.textSecondary,
        outline: p.borderGray,
        outlineVariant: p.borderGray,
        error: p.liveRed,
        onError: foregroundOn(p.liveRed),
        surfaceTint: Colors.transparent,
      );
  final base = ThemeData(useMaterial3: true, colorScheme: scheme);
  final text = base.textTheme
      .apply(bodyColor: p.textPrimary, displayColor: p.textPrimary)
      .copyWith(
        titleLarge: TextStyle(
          fontSize: 18,
          fontWeight: FontWeight.w700,
          color: p.textPrimary,
        ),
        titleMedium: TextStyle(
          fontSize: 15,
          fontWeight: FontWeight.w700,
          color: p.textPrimary,
        ),
        titleSmall: TextStyle(
          fontSize: 13,
          fontWeight: FontWeight.w600,
          color: p.textPrimary,
        ),
        bodyLarge: TextStyle(fontSize: 14, color: p.textPrimary),
        bodyMedium: TextStyle(fontSize: 13, color: p.textPrimary),
        bodySmall: TextStyle(fontSize: 12, color: p.textSecondary),
        labelLarge: TextStyle(
          fontSize: 12,
          fontWeight: FontWeight.w600,
          color: p.textPrimary,
        ),
        labelMedium: TextStyle(
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: p.textSecondary,
        ),
      );
  OutlineInputBorder fieldBorder(Color color, [double width = 1]) =>
      OutlineInputBorder(
        borderRadius: BorderRadius.circular(TcUi.controlRadius),
        borderSide: BorderSide(color: color, width: width),
      );
  final button = ButtonStyle(
    minimumSize: const WidgetStatePropertyAll(Size(40, 40)),
    padding: const WidgetStatePropertyAll(
      EdgeInsets.symmetric(horizontal: 12, vertical: 8),
    ),
    shape: const WidgetStatePropertyAll(TcUi.controlShape),
    textStyle: WidgetStatePropertyAll(text.labelLarge),
    elevation: const WidgetStatePropertyAll(0),
  );
  return base.copyWith(
    scaffoldBackgroundColor: p.matteBlack,
    textTheme: text,
    iconTheme: IconThemeData(color: p.textSecondary, size: 20),
    dividerColor: p.borderGray,
    disabledColor: p.textSecondary.withValues(alpha: .38),
    appBarTheme: AppBarTheme(
      backgroundColor: p.panelBlack,
      foregroundColor: p.textPrimary,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      titleTextStyle: text.titleMedium,
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: p.panelRaised,
      isDense: true,
      contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 12),
      labelStyle: text.bodySmall,
      hintStyle: text.bodySmall,
      border: fieldBorder(p.borderGray),
      enabledBorder: fieldBorder(p.borderGray),
      disabledBorder: fieldBorder(p.borderGray.withValues(alpha: .5)),
      focusedBorder: fieldBorder(p.accent, 2),
      errorBorder: fieldBorder(p.liveRed),
      focusedErrorBorder: fieldBorder(p.liveRed, 2),
    ),
    filledButtonTheme: FilledButtonThemeData(style: button),
    elevatedButtonTheme: ElevatedButtonThemeData(
      style: button.copyWith(
        backgroundColor: WidgetStateProperty.resolveWith(
          (states) =>
              states.contains(WidgetState.disabled) ? p.panelRaised : p.accent,
        ),
        foregroundColor: WidgetStateProperty.resolveWith(
          (states) => states.contains(WidgetState.disabled)
              ? p.textSecondary.withValues(alpha: .38)
              : scheme.onPrimary,
        ),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: button.copyWith(
        foregroundColor: WidgetStateProperty.resolveWith(
          (states) => states.contains(WidgetState.disabled)
              ? p.textSecondary.withValues(alpha: .38)
              : p.textPrimary,
        ),
        side: WidgetStateProperty.resolveWith(
          (states) => BorderSide(
            color: states.contains(WidgetState.focused)
                ? p.accent
                : p.borderGray,
          ),
        ),
      ),
    ),
    textButtonTheme: TextButtonThemeData(style: button),
    iconButtonTheme: IconButtonThemeData(
      style: IconButton.styleFrom(
        shape: TcUi.controlShape,
        foregroundColor: p.textSecondary,
        disabledForegroundColor: p.textSecondary.withValues(alpha: .38),
      ),
    ),
    chipTheme: base.chipTheme.copyWith(
      backgroundColor: p.panelRaised,
      selectedColor: scheme.primaryContainer,
      checkmarkColor: p.accent,
      labelStyle: text.labelLarge,
      secondaryLabelStyle: text.labelLarge,
      side: BorderSide(color: p.borderGray),
      shape: TcUi.controlShape,
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
    ),
    dialogTheme: DialogThemeData(
      backgroundColor: p.panelBlack,
      surfaceTintColor: Colors.transparent,
      titleTextStyle: text.titleLarge,
      contentTextStyle: text.bodyMedium,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(TcUi.panelRadius),
        side: BorderSide(color: p.borderGray),
      ),
    ),
    bottomSheetTheme: BottomSheetThemeData(
      backgroundColor: p.panelBlack,
      surfaceTintColor: Colors.transparent,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(
          top: Radius.circular(TcUi.panelRadius),
        ),
      ),
    ),
    popupMenuTheme: PopupMenuThemeData(
      color: p.panelRaised,
      surfaceTintColor: Colors.transparent,
      textStyle: text.bodyMedium,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(TcUi.sectionRadius),
        side: BorderSide(color: p.borderGray),
      ),
    ),
    sliderTheme: base.sliderTheme.copyWith(
      activeTrackColor: p.accent,
      inactiveTrackColor: p.borderGray,
      thumbColor: p.accent,
      overlayColor: p.accent.withValues(alpha: .12),
      trackHeight: 3,
    ),
    snackBarTheme: SnackBarThemeData(
      backgroundColor: p.panelRaised,
      contentTextStyle: TextStyle(color: p.textPrimary),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(TcUi.controlRadius),
        side: BorderSide(color: p.borderGray),
      ),
    ),
  );
}
