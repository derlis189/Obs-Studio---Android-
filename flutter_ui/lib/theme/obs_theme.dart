import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';

/// Exact color tokens extracted from OBS Studio's official Yami.obt & Yami_*.ovt themes.
class ObsThemePalette {
  final String id;
  final String label;
  final bool isDark;
  final Color bgWindow;
  final Color bgBase;
  final Color bgPreview;
  final Color bgButton;
  final Color bgButtonHover;
  final Color border;
  final Color borderStrong;
  final Color primary;
  final Color primaryLight;
  final Color text;
  final Color textMuted;
  final Color liveRed;
  final Color recAmber;
  final Color activeGreen;

  const ObsThemePalette({
    required this.id,
    required this.label,
    required this.isDark,
    required this.bgWindow,
    required this.bgBase,
    required this.bgPreview,
    required this.bgButton,
    required this.bgButtonHover,
    required this.border,
    required this.borderStrong,
    required this.primary,
    required this.primaryLight,
    required this.text,
    required this.textMuted,
    this.liveRed = const Color(0xFFC01C37),
    this.recAmber = const Color(0xFFB88A16),
    this.activeGreen = const Color(0xFF1E8528),
  });

  String get localizedLabel => tr(label);

  ThemeData toMaterialTheme() {
    final brightness = isDark ? Brightness.dark : Brightness.light;
    const radius = 5.0;
    return ThemeData(
      useMaterial3: true,
      brightness: brightness,
      scaffoldBackgroundColor: bgWindow,
      canvasColor: bgBase,
      dividerColor: border,
      colorScheme: ColorScheme(
        brightness: brightness,
        primary: primaryLight,
        onPrimary: Colors.white,
        secondary: primary,
        onSecondary: Colors.white,
        error: liveRed,
        onError: Colors.white,
        surface: bgBase,
        onSurface: text,
        outline: borderStrong,
      ),
      appBarTheme: AppBarTheme(
        backgroundColor: bgBase,
        foregroundColor: text,
        elevation: 0,
        surfaceTintColor: Colors.transparent,
      ),
      dialogTheme: DialogThemeData(
        backgroundColor: bgBase,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(6),
          side: BorderSide(color: borderStrong),
        ),
      ),
      bottomSheetTheme: BottomSheetThemeData(
        backgroundColor: bgBase,
        shape: RoundedRectangleBorder(
          borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
          side: BorderSide(color: borderStrong),
        ),
      ),
      filledButtonTheme: FilledButtonThemeData(
        style: FilledButton.styleFrom(
          backgroundColor: primary,
          foregroundColor: Colors.white,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(radius),
            side: BorderSide(color: primaryLight.withValues(alpha: 0.55)),
          ),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
        ),
      ),
      outlinedButtonTheme: OutlinedButtonThemeData(
        style: OutlinedButton.styleFrom(
          backgroundColor: bgButton,
          foregroundColor: text,
          side: BorderSide(color: borderStrong),
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(radius),
          ),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
        ),
      ),
      textButtonTheme: TextButtonThemeData(
        style: TextButton.styleFrom(
          foregroundColor: primaryLight,
          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(radius)),
        ),
      ),
      chipTheme: ChipThemeData(
        backgroundColor: bgButton,
        selectedColor: primary,
        side: BorderSide(color: borderStrong),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(4)),
        labelStyle: TextStyle(color: text, fontSize: 12, fontWeight: FontWeight.w600),
      ),
      segmentedButtonTheme: SegmentedButtonThemeData(
        style: ButtonStyle(
          shape: WidgetStatePropertyAll(
            RoundedRectangleBorder(borderRadius: BorderRadius.circular(4)),
          ),
          side: WidgetStatePropertyAll(BorderSide(color: borderStrong)),
          backgroundColor: WidgetStateProperty.resolveWith((states) {
            if (states.contains(WidgetState.selected)) return primary;
            return bgButton;
          }),
          foregroundColor: WidgetStateProperty.resolveWith((states) {
            if (states.contains(WidgetState.selected)) return Colors.white;
            return text;
          }),
        ),
      ),
      inputDecorationTheme: InputDecorationTheme(
        filled: true,
        fillColor: bgPreview,
        isDense: true,
        border: OutlineInputBorder(
          borderRadius: BorderRadius.circular(4),
          borderSide: BorderSide(color: borderStrong),
        ),
        enabledBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(4),
          borderSide: BorderSide(color: borderStrong),
        ),
        focusedBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(4),
          borderSide: BorderSide(color: primaryLight, width: 1.5),
        ),
      ),
      sliderTheme: SliderThemeData(
        activeTrackColor: primaryLight,
        inactiveTrackColor: borderStrong,
        thumbColor: text,
        overlayColor: primaryLight.withValues(alpha: 0.2),
        trackHeight: 4,
        thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 7),
      ),
      switchTheme: SwitchThemeData(
        thumbColor: WidgetStateProperty.resolveWith((states) =>
            states.contains(WidgetState.selected) ? Colors.white : textMuted),
        trackColor: WidgetStateProperty.resolveWith((states) =>
            states.contains(WidgetState.selected) ? primaryLight : bgButton),
      ),
      snackBarTheme: SnackBarThemeData(
        backgroundColor: bgButton,
        contentTextStyle: TextStyle(color: text),
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(5),
          side: BorderSide(color: borderStrong),
        ),
      ),
    );
  }
}

const List<ObsThemePalette> kObsThemes = [
  ObsThemePalette(
    id: 'com.obsproject.Yami.Default',
    label: 'Yami (OBS)',
    isDark: true,
    bgWindow: Color(0xFF1D1F26),
    bgBase: Color(0xFF272A33),
    bgPreview: Color(0xFF13141A),
    bgButton: Color(0xFF323540),
    bgButtonHover: Color(0xFF3C404D),
    border: Color(0xFF3C404D),
    borderStrong: Color(0xFF4E5566),
    primary: Color(0xFF284CB8),
    primaryLight: Color(0xFF476BD7),
    text: Color(0xFFFFFFFF),
    textMuted: Color(0xFFB4B4B4),
  ),
  ObsThemePalette(
    id: 'com.obsproject.Yami.Acri',
    label: 'Acri',
    isDark: true,
    bgWindow: Color(0xFF101010),
    bgBase: Color(0xFF181819),
    bgPreview: Color(0xFF090909),
    bgButton: Color(0xFF28282A),
    bgButtonHover: Color(0xFF3D3D3F),
    border: Color(0xFF28282A),
    borderStrong: Color(0xFF3D3D3F),
    primary: Color(0xFF162458),
    primaryLight: Color(0xFF2A3A75),
    text: Color(0xFFFFFFFF),
    textMuted: Color(0xFFA0A0A4),
  ),
  ObsThemePalette(
    id: 'com.obsproject.Yami.Grey',
    label: 'Grey',
    isDark: true,
    bgWindow: Color(0xFF212121),
    bgBase: Color(0xFF2F2F2F),
    bgPreview: Color(0xFF151515),
    bgButton: Color(0xFF393939),
    bgButtonHover: Color(0xFF434343),
    border: Color(0xFF434343),
    borderStrong: Color(0xFF575757),
    primary: Color(0xFF284CB8),
    primaryLight: Color(0xFF476BD7),
    text: Color(0xFFFFFFFF),
    textMuted: Color(0xFFB4B4B4),
  ),
  ObsThemePalette(
    id: 'com.obsproject.Yami.Classic',
    label: 'Classic',
    isDark: true,
    bgWindow: Color(0xFF3A393A),
    bgBase: Color(0xFF1F1E1F),
    bgPreview: Color(0xFF2E2D2E),
    bgButton: Color(0xFF464546),
    bgButtonHover: Color(0xFF4C4C4C),
    border: Color(0xFF4C4C4C),
    borderStrong: Color(0xFF616161),
    primary: Color(0xFF19344C),
    primaryLight: Color(0xFF21476D),
    text: Color(0xFFFFFFFF),
    textMuted: Color(0xFFC0C0C0),
  ),
  ObsThemePalette(
    id: 'com.obsproject.Yami.Rachni',
    label: 'Rachni',
    isDark: true,
    bgWindow: Color(0xFF31363B),
    bgBase: Color(0xFF232629),
    bgPreview: Color(0xFF151617),
    bgButton: Color(0xFF2A2E32),
    bgButtonHover: Color(0xFF3B4147),
    border: Color(0xFF3B4147),
    borderStrong: Color(0xFF596068),
    primary: Color(0xFF914C67),
    primaryLight: Color(0xFF00BCD4),
    text: Color(0xFFFFFFFF),
    textMuted: Color(0xFFB8BDC2),
  ),
  ObsThemePalette(
    id: 'com.obsproject.Yami.Light',
    label: 'Light',
    isDark: false,
    bgWindow: Color(0xFFD3D3D3),
    bgBase: Color(0xFFE5E5E5),
    bgPreview: Color(0xFFC1C1C1),
    bgButton: Color(0xFFF5F5F5),
    bgButtonHover: Color(0xFFFEFEFE),
    border: Color(0xFFBDBDBD),
    borderStrong: Color(0xFF8C8C8C),
    primary: Color(0xFF284CB8),
    primaryLight: Color(0xFF476BD7),
    text: Color(0xFF0A0A0A),
    textMuted: Color(0xFF4F4F4F),
  ),
];

ObsThemePalette obsThemeForId(String rawId) {
  final norm = rawId.trim().toLowerCase();
  for (final t in kObsThemes) {
    if (t.id.toLowerCase() == norm) return t;
  }
  if (norm.contains('acri')) return kObsThemes[1];
  if (norm.contains('grey') || norm.contains('gray')) return kObsThemes[2];
  if (norm.contains('classic') || norm.contains('dark')) return kObsThemes[3];
  if (norm.contains('rachni')) return kObsThemes[4];
  if (norm.contains('light')) return kObsThemes[5];
  return kObsThemes[0];
}
