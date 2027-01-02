// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:math' as math;
import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/tc_theme.dart';
import 'studio_pro_widgets.dart';

/// Converts OBS dBFS level (-60..0 dB) into linear amplitude (0.0..1.0)
/// compatible with TC Studio's calibrated logarithmic VU meters.
double obsDbToLinear(double db) {
  if (!db.isFinite || db <= -60.0) return 0.0;
  if (db >= 0.0) return 1.0;
  return math.pow(10.0, db / 20.0).toDouble().clamp(0.0, 1.0);
}

/// Computes master L/R levels and clipping flag across active OBS audio channels.
({double left, double right, bool clipping, bool hasInput, bool allMuted})
obsMasterAudioSummary(
  List<ObsAudioChannel> channels,
  Map<String, ObsAudioLevel> levels,
) {
  if (channels.isEmpty) {
    return (
      left: 0.0,
      right: 0.0,
      clipping: false,
      hasInput: false,
      allMuted: false,
    );
  }
  double maxL = 0.0;
  double maxR = 0.0;
  bool anyUnmuted = false;
  for (final ch in channels) {
    if (ch.muted) continue;
    anyUnmuted = true;
    final lv = levels[ch.name];
    if (lv != null) {
      final l = obsDbToLinear(math.max(lv.magL, lv.peakL));
      final r = obsDbToLinear(math.max(lv.magR, lv.peakR));
      if (l > maxL) maxL = l;
      if (r > maxR) maxR = r;
    }
  }
  return (
    left: maxL,
    right: maxR,
    clipping: maxL >= 0.98 || maxR >= 0.98,
    hasInput: true,
    allMuted: !anyUnmuted,
  );
}

double tcAudioMeterScale(double level) {
  final safe = level.clamp(0.0, 1.0);
  if (safe <= 0.001) return 0.0;
  final decibels = 20 * math.log(safe) / math.ln10;
  return ((decibels + 60) / 60).clamp(0.0, 1.0);
}

/// Paints the matte surrounding the centered Program canvas without covering it.
class ProductionConsoleMattePainter extends CustomPainter {
  const ProductionConsoleMattePainter({
    required this.programFrame,
    required this.color,
  });

  final Rect programFrame;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()..color = color;
    final top = programFrame.top.clamp(0.0, size.height);
    final bottom = programFrame.bottom.clamp(0.0, size.height);
    final left = programFrame.left.clamp(0.0, size.width);
    final right = programFrame.right.clamp(0.0, size.width);
    if (top > 0) canvas.drawRect(Rect.fromLTRB(0, 0, size.width, top), paint);
    if (bottom < size.height) {
      canvas.drawRect(Rect.fromLTRB(0, bottom, size.width, size.height), paint);
    }
    if (left > 0 && bottom > top) {
      canvas.drawRect(Rect.fromLTRB(0, top, left, bottom), paint);
    }
    if (right < size.width && bottom > top) {
      canvas.drawRect(Rect.fromLTRB(right, top, size.width, bottom), paint);
    }
  }

  @override
  bool shouldRepaint(ProductionConsoleMattePainter oldDelegate) =>
      oldDelegate.programFrame != programFrame || oldDelegate.color != color;
}

/// Floating top-left menu control matching TC Studio's production console.
class TcFloatingCircleButton extends StatelessWidget {
  const TcFloatingCircleButton({
    super.key,
    required this.tooltip,
    required this.icon,
    required this.onPressed,
    this.active = false,
  });

  final String tooltip;
  final IconData icon;
  final VoidCallback onPressed;
  final bool active;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return Tooltip(
      message: tooltip,
      child: Material(
        color: active
            ? Color.alphaBlend(
                palette.accent.withValues(alpha: 0.18),
                palette.panelBlack,
              )
            : palette.panelBlack,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(TcUi.controlRadius),
          side: BorderSide(
            color: active
                ? palette.accent.withValues(alpha: 0.7)
                : palette.borderGray,
          ),
        ),
        elevation: 2,
        shadowColor: Colors.black.withValues(alpha: .48),
        child: InkResponse(
          onTap: onPressed,
          radius: 24,
          child: SizedBox(
            width: 42,
            height: 42,
            child: Icon(
              icon,
              color: active ? palette.accent : palette.textPrimary,
              size: 24,
            ),
          ),
        ),
      ),
    );
  }
}

/// Common toolbar icon button used on the TC Studio control rail.
class TcToolButton extends StatelessWidget {
  const TcToolButton({
    super.key,
    required this.tooltip,
    required this.icon,
    required this.onPressed,
    this.selected = false,
    this.tone,
    this.label,
    this.badge,
  });

  final String tooltip;
  final IconData icon;
  final VoidCallback? onPressed;
  final bool selected;
  final Color? tone;
  final String? label;
  final String? badge;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final accent = tone ?? scheme.primary;
    return Padding(
      padding: const EdgeInsets.all(3),
      child: Stack(
        clipBehavior: Clip.none,
        children: [
          IconButton(
            isSelected: selected,
            tooltip: tooltip,
            onPressed: onPressed,
            style: ButtonStyle(
              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
              minimumSize: const WidgetStatePropertyAll(
                Size.square(TcUi.controlSize),
              ),
              maximumSize: const WidgetStatePropertyAll(
                Size.square(TcUi.controlSize),
              ),
              padding: const WidgetStatePropertyAll(EdgeInsets.zero),
              shape: const WidgetStatePropertyAll(TcUi.controlShape),
              backgroundColor: WidgetStateProperty.resolveWith(
                (states) => !states.contains(WidgetState.disabled) && selected
                    ? Color.alphaBlend(
                        accent.withValues(alpha: .16),
                        scheme.surface,
                      )
                    : scheme.surfaceContainerHigh,
              ),
              foregroundColor: WidgetStateProperty.resolveWith(
                (states) => states.contains(WidgetState.disabled)
                    ? scheme.onSurface.withValues(alpha: .38)
                    : selected
                    ? accent
                    : scheme.onSurface,
              ),
              side: WidgetStateProperty.resolveWith(
                (states) => BorderSide(
                  color: states.contains(WidgetState.focused)
                      ? accent
                      : selected && !states.contains(WidgetState.disabled)
                      ? accent.withValues(alpha: .65)
                      : scheme.outlineVariant,
                  width: states.contains(WidgetState.focused) ? 2 : 1,
                ),
              ),
            ),
            icon: label == null
                ? Icon(icon, size: 20)
                : Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(icon, size: 17),
                      Text(
                        label!,
                        maxLines: 1,
                        textScaler: TextScaler.noScaling,
                        style: const TextStyle(
                          fontSize: 7,
                          height: 1.2,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ],
                  ),
          ),
          if (badge != null && badge!.isNotEmpty)
            Positioned(
              right: -2,
              top: -2,
              child: IgnorePointer(
                child: Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 4,
                    vertical: 1,
                  ),
                  decoration: BoxDecoration(
                    color: accent,
                    borderRadius: BorderRadius.circular(99),
                  ),
                  child: Text(
                    badge!,
                    textScaler: TextScaler.noScaling,
                    style: TextStyle(
                      color: foregroundOn(accent),
                      fontSize: 8,
                      fontWeight: FontWeight.w900,
                    ),
                  ),
                ),
              ),
            ),
        ],
      ),
    );
  }
}

/// Lightweight loading placeholder matching TC Studio while libobs boots.
class TcProgramLoadingSkeleton extends StatefulWidget {
  const TcProgramLoadingSkeleton({super.key, this.message});

  final String? message;

  @override
  State<TcProgramLoadingSkeleton> createState() =>
      _TcProgramLoadingSkeletonState();
}

class _TcProgramLoadingSkeletonState extends State<TcProgramLoadingSkeleton>
    with SingleTickerProviderStateMixin {
  late final AnimationController _shimmer = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1400),
  )..repeat();

  @override
  void dispose() {
    _shimmer.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return RepaintBoundary(
      child: IgnorePointer(
        child: ColoredBox(
        color: const Color(0xFF080808),
        child: LayoutBuilder(
          builder: (context, constraints) {
            final width = constraints.maxWidth;
            final height = constraints.maxHeight;
            return Stack(
              children: [
                Positioned(
                  left: width * 0.06,
                  top: height * 0.08,
                  child: _skeleton(width * 0.24, height * 0.035),
                ),
                Positioned(
                  left: width * 0.34,
                  top: height * 0.08,
                  child: _skeleton(width * 0.32, height * 0.035),
                ),
                Center(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      ClipRRect(
                        borderRadius: BorderRadius.circular(10),
                        child: Image.asset(
                          'assets/obs_logo.png',
                          width: 40,
                          height: 40,
                          fit: BoxFit.contain,
                        ),
                      ),
                      const SizedBox(height: 10),
                      const SizedBox(
                        width: 22,
                        height: 22,
                        child: CircularProgressIndicator(strokeWidth: 2.2),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        widget.message != null
                            ? tr(widget.message!)
                            : tr('Cargando motor libobs directo...'),
                        style: const TextStyle(
                          color: Color(0xFFB7B7B7),
                          fontSize: 12,
                          fontWeight: FontWeight.w600,
                        ),
                      ),
                    ],
                  ),
                ),
                Positioned.fill(
                  child: AnimatedBuilder(
                    animation: _shimmer,
                    builder: (context, _) {
                      final start = -1.4 + (_shimmer.value * 2.8);
                      return DecoratedBox(
                        decoration: BoxDecoration(
                          gradient: LinearGradient(
                            begin: Alignment(start - 0.35, 0),
                            end: Alignment(start + 0.35, 0),
                            colors: const [
                              Colors.transparent,
                              Color(0x12FFFFFF),
                              Colors.transparent,
                            ],
                          ),
                        ),
                      );
                    },
                  ),
                ),
              ],
            );
          },
        ),
      ),
    ),
    );
  }

  Widget _skeleton(double width, double height) => DecoratedBox(
    decoration: BoxDecoration(
      color: const Color(0x13FFFFFF),
      borderRadius: BorderRadius.circular(8),
    ),
    child: SizedBox(width: width, height: height),
  );
}

/// Top broadcast telemetry overlay pill matching TC Studio's `_StreamStatusOverlay`.
class TcStreamStatusOverlay extends StatelessWidget {
  const TcStreamStatusOverlay({
    super.key,
    required this.state,
    required this.extraActiveStreams,
    required this.onTapStats,
    this.cameraZoom,
    this.zoomAdjusting = false,
    this.onTapZoom,
    this.activeCamera,
    this.cameraProBarOpen = false,
    this.onToggleCameraProBar,
    this.onCameraQuickControl,
    this.onResetAutoFocus,
  });

  final ObsStudioState state;
  final int extraActiveStreams;
  final VoidCallback onTapStats;
  final double? cameraZoom;
  final bool zoomAdjusting;
  final VoidCallback? onTapZoom;
  final ObsSourceItem? activeCamera;
  final bool cameraProBarOpen;
  final VoidCallback? onToggleCameraProBar;
  final void Function(Map<String, dynamic> patch)? onCameraQuickControl;
  final VoidCallback? onResetAutoFocus;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    final totalLive = (state.streaming ? 1 : 0) + extraActiveStreams;
    final anyLive = totalLive > 0;
    final statusColor = anyLive
        ? palette.liveRed
        : (state.pcRemoteMode
              ? palette.statusReady
              : (state.connected ? palette.accent : palette.statusWarn));
    final status = state.reconnecting
        ? tr('RECONECTANDO')
        : anyLive
        ? (totalLive > 1
              ? tr('EN VIVO ×{count}', {'count': totalLive})
              : tr('EN VIVO'))
        : state.pcRemoteMode
        ? tr('OBS PC · {host}', {'host': state.pcRemoteHost})
        : state.connected
        ? 'OBS STUDIO'
        : tr('INICIANDO LIBOBS...');
    final resLabel = '${state.baseW}×${state.baseH}';
    final fpsLabel = '${state.fps.toStringAsFixed(0)} FPS';

    return Positioned(
      left: 8,
      right: 8,
      top: 6,
      child: RepaintBoundary(
        child: Column(
          mainAxisSize: MainAxisSize.min,
        children: [
          Center(
            child: FittedBox(
              fit: BoxFit.scaleDown,
              child: Material(
                color: Colors.transparent,
                child: InkWell(
                  key: const ValueKey('stream-status-overlay'),
                  borderRadius: BorderRadius.circular(20),
                  onTap: state.connected ? onTapStats : null,
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      color: palette.dockOverlay,
                      border: Border.all(
                        color: anyLive
                            ? palette.liveRed.withValues(alpha: 0.7)
                            : palette.accent.withValues(alpha: .35),
                      ),
                      borderRadius: BorderRadius.circular(20),
                    ),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 11,
                        vertical: 5,
                      ),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          ClipRRect(
                            borderRadius: BorderRadius.circular(3),
                            child: Image.asset(
                              'assets/obs_logo.png',
                              width: 13,
                              height: 13,
                              fit: BoxFit.contain,
                            ),
                          ),
                          const SizedBox(width: 5),
                          Container(
                            width: 6,
                            height: 6,
                            decoration: BoxDecoration(
                              color: statusColor,
                              shape: BoxShape.circle,
                            ),
                          ),
                          const SizedBox(width: 5),
                          Text(
                            status,
                            style: TextStyle(
                              color: statusColor,
                              fontSize: 9.5,
                              fontWeight: FontWeight.w800,
                            ),
                          ),
                          if (state.connected) ...[
                            _sep(palette),
                            Text(
                              resLabel,
                              style: TextStyle(
                                color: palette.textPrimary.withValues(
                                  alpha: .78,
                                ),
                                fontSize: 9.5,
                                fontWeight: FontWeight.w800,
                              ),
                            ),
                            _sep(palette),
                            Text(
                              fpsLabel,
                              style: TextStyle(
                                color: palette.textPrimary.withValues(
                                  alpha: .78,
                                ),
                                fontSize: 9.5,
                                fontWeight: FontWeight.w800,
                              ),
                            ),
                            if (state.streaming &&
                                state.streamBitrateKbps > 0) ...[
                              _sep(palette),
                              Container(
                                width: 6,
                                height: 6,
                                decoration: BoxDecoration(
                                  shape: BoxShape.circle,
                                  color: state.streamHealth >= 2
                                      ? palette.liveRed
                                      : (state.streamHealth == 1
                                            ? palette.statusWarn
                                            : palette.statusReady),
                                ),
                              ),
                              const SizedBox(width: 4),
                              Text(
                                state.adaptiveBitrateKbps > 0 &&
                                        state.adaptiveBitrateKbps <
                                            state.streamBitrateKbps.round() -
                                                300
                                    ? '${state.streamBitrateKbps.toStringAsFixed(0)}k (AIMD ${state.adaptiveBitrateKbps}k)'
                                    : '${state.streamBitrateKbps.toStringAsFixed(0)} kbps',
                                style: TextStyle(
                                  color: state.streamHealth >= 2
                                      ? palette.liveRed
                                      : (state.streamHealth == 1
                                            ? palette.statusWarn
                                            : palette.statusReady),
                                  fontSize: 9.5,
                                  fontWeight: FontWeight.w800,
                                ),
                              ),
                              if (state.droppedFrames > 0 ||
                                  state.streamCongestion >= 0.30) ...[
                                const SizedBox(width: 5),
                                Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 4,
                                    vertical: 1,
                                  ),
                                  decoration: BoxDecoration(
                                    color:
                                        (state.streamHealth >= 2
                                                ? palette.liveRed
                                                : palette.statusWarn)
                                            .withValues(alpha: 0.22),
                                    borderRadius: BorderRadius.circular(4),
                                  ),
                                  child: Text(
                                    state.droppedFrames > 0
                                        ? tr('{count} drop', {
                                            'count': state.droppedFrames,
                                          })
                                        : tr('Red {percent}%', {
                                            'percent':
                                                (state.streamCongestion * 100)
                                                    .round(),
                                          }),
                                    style: TextStyle(
                                      color: state.streamHealth >= 2
                                          ? palette.liveRed
                                          : palette.statusWarn,
                                      fontSize: 8.5,
                                      fontWeight: FontWeight.w900,
                                    ),
                                  ),
                                ),
                              ],
                            ],
                            if (state.streaming && state.streamSec > 0) ...[
                              _sep(palette),
                              Text(
                                formatDurationHms(state.streamSec),
                                style: TextStyle(
                                  color: palette.liveRed,
                                  fontSize: 9.5,
                                  fontWeight: FontWeight.w900,
                                ),
                              ),
                            ],
                            if (state.recording) ...[
                              const SizedBox(width: 7),
                              Container(
                                key: const ValueKey('status-rec-pill'),
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 4,
                                  vertical: 1,
                                ),
                                decoration: BoxDecoration(
                                  color:
                                      (state.recordingPaused
                                              ? palette.statusWarn
                                              : palette.recordRed)
                                          .withValues(alpha: 0.3),
                                  borderRadius: BorderRadius.circular(4),
                                ),
                                child: Text(
                                  state.recordingPaused
                                      ? (state.recSec > 0
                                            ? tr('PAUSA {time}', {
                                                'time': formatDurationHms(
                                                  state.recSec,
                                                ),
                                              })
                                            : tr('PAUSA'))
                                      : (state.recSec > 0
                                            ? tr('REC {time}', {
                                                'time': formatDurationHms(
                                                  state.recSec,
                                                ),
                                              })
                                            : tr('REC')),
                                  style: TextStyle(
                                    color: state.recordingPaused
                                        ? palette.statusWarn
                                        : palette.recordRed,
                                    fontSize: 8.5,
                                    fontWeight: FontWeight.w900,
                                  ),
                                ),
                              ),
                            ],
                            if (state.replayActive) ...[
                              const SizedBox(width: 6),
                              Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 4,
                                  vertical: 1,
                                ),
                                decoration: BoxDecoration(
                                  color: palette.statusReady.withValues(
                                    alpha: 0.22,
                                  ),
                                  borderRadius: BorderRadius.circular(4),
                                ),
                                child: Text(
                                  tr('REPLAY'),
                                  style: TextStyle(
                                    color: palette.statusReady,
                                    fontSize: 8.5,
                                    fontWeight: FontWeight.w900,
                                  ),
                                ),
                              ),
                            ],
                            if (state.tempC > 0) ...[
                              _sep(palette),
                              Text(
                                '${state.tempC.toStringAsFixed(0)}°C',
                                style: TextStyle(
                                  color: state.tempC >= 42
                                      ? palette.statusWarn
                                      : palette.textPrimary.withValues(
                                          alpha: .72,
                                        ),
                                  fontSize: 9,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                            ],
                          ],
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
          if (!state.studioMode && cameraZoom != null) ...[
            const SizedBox(height: 4),
            Center(
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Material(
                    color: Colors.transparent,
                    child: InkWell(
                      key: const ValueKey('camera-zoom-indicator'),
                      borderRadius: BorderRadius.circular(14),
                      onTap: onTapZoom,
                      child: AnimatedContainer(
                        duration: const Duration(milliseconds: 140),
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 3,
                        ),
                        decoration: BoxDecoration(
                          color: zoomAdjusting
                              ? const Color(0xE00F172A)
                              : palette.dockOverlay,
                          borderRadius: BorderRadius.circular(14),
                          border: Border.all(
                            color: zoomAdjusting
                                ? const Color(0xFFF59E0B)
                                : palette.accent.withValues(alpha: 0.45),
                            width: zoomAdjusting ? 1.2 : 1.0,
                          ),
                        ),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Icon(
                              Icons.zoom_in_rounded,
                              size: 12,
                              color: zoomAdjusting
                                  ? const Color(0xFFF59E0B)
                                  : palette.accent,
                            ),
                            const SizedBox(width: 4),
                            Text(
                              tr('Zoom {zoom}x', {
                                'zoom': cameraZoom!.toStringAsFixed(1),
                              }),
                              style: TextStyle(
                                color: zoomAdjusting
                                    ? const Color(0xFFF8FAFC)
                                    : palette.textPrimary,
                                fontSize: 10,
                                fontWeight: FontWeight.w800,
                                fontFeatures: const [
                                  FontFeature.tabularFigures(),
                                ],
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                  if (activeCamera != null && onToggleCameraProBar != null) ...[
                    const SizedBox(width: 5),
                    Material(
                      color: Colors.transparent,
                      child: InkWell(
                        key: const ValueKey('camera-pro-toggle'),
                        borderRadius: BorderRadius.circular(14),
                        onTap: onToggleCameraProBar,
                        child: Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 8,
                            vertical: 3,
                          ),
                          decoration: BoxDecoration(
                            color: cameraProBarOpen
                                ? palette.accent.withValues(alpha: 0.24)
                                : palette.dockOverlay,
                            borderRadius: BorderRadius.circular(14),
                            border: Border.all(
                              color: cameraProBarOpen
                                  ? palette.accent
                                  : palette.accent.withValues(alpha: 0.45),
                            ),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(
                                Icons.camera_alt_rounded,
                                size: 11,
                                color: cameraProBarOpen
                                    ? palette.accent
                                    : palette.textPrimary,
                              ),
                              const SizedBox(width: 3),
                              Text(
                                tr('PRO'),
                                style: TextStyle(
                                  color: cameraProBarOpen
                                      ? palette.accent
                                      : palette.textPrimary,
                                  fontSize: 9.5,
                                  fontWeight: FontWeight.w900,
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ],
                ],
              ),
            ),
            if (cameraProBarOpen &&
                activeCamera != null &&
                onCameraQuickControl != null) ...[
              const SizedBox(height: 5),
              Center(
                child: FittedBox(
                  fit: BoxFit.scaleDown,
                  child: Container(
                    key: const ValueKey('camera-pro-quick-bar'),
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 4,
                    ),
                    decoration: BoxDecoration(
                      color: palette.dockOverlay,
                      borderRadius: BorderRadius.circular(14),
                      border: Border.all(
                        color: palette.accent.withValues(alpha: 0.45),
                      ),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        for (final z in const [0.6, 1.0, 2.0, 3.0]) ...[
                          _camChip(
                            palette,
                            label: '${z == z.roundToDouble() ? z.toInt() : z}x',
                            active: (cameraZoom! - z).abs() < 0.09,
                            onTap: () => onCameraQuickControl!({'zoom': z}),
                          ),
                          const SizedBox(width: 4),
                        ],
                        _sep(palette),
                        _camChip(
                          palette,
                          label: 'EV-',
                          active: activeCamera!.cameraEv < 0,
                          onTap: () => onCameraQuickControl!({
                            'ev': (activeCamera!.cameraEv - 1).clamp(-6, 6),
                          }),
                        ),
                        Padding(
                          padding: const EdgeInsets.symmetric(horizontal: 4),
                          child: Text(
                            activeCamera!.cameraEv == 0
                                ? '0EV'
                                : '${activeCamera!.cameraEv > 0 ? '+' : ''}${activeCamera!.cameraEv}',
                            style: TextStyle(
                              color: palette.textPrimary,
                              fontSize: 9.5,
                              fontWeight: FontWeight.w800,
                            ),
                          ),
                        ),
                        _camChip(
                          palette,
                          label: 'EV+',
                          active: activeCamera!.cameraEv > 0,
                          onTap: () => onCameraQuickControl!({
                            'ev': (activeCamera!.cameraEv + 1).clamp(-6, 6),
                          }),
                        ),
                        _sep(palette),
                        _camChip(
                          palette,
                          label: tr('AE Lock'),
                          active: activeCamera!.cameraAeLock,
                          activeColor: palette.statusWarn,
                          onTap: () => onCameraQuickControl!({
                            'aeLock': !activeCamera!.cameraAeLock,
                          }),
                        ),
                        const SizedBox(width: 4),
                        _camChip(
                          palette,
                          label: tr('Estab'),
                          active: activeCamera!.cameraStab,
                          activeColor: palette.statusReady,
                          onTap: () => onCameraQuickControl!({
                            'stabilization': !activeCamera!.cameraStab,
                          }),
                        ),
                        const SizedBox(width: 4),
                        _camChip(
                          palette,
                          label: tr('Luz'),
                          active: activeCamera!.cameraTorch,
                          activeColor: const Color(0xFFFACC15),
                          onTap: () => onCameraQuickControl!({
                            'torch': !activeCamera!.cameraTorch,
                          }),
                        ),
                        if (onResetAutoFocus != null) ...[
                          const SizedBox(width: 4),
                          _camChip(
                            palette,
                            label: tr('AF'),
                            active: false,
                            onTap: onResetAutoFocus!,
                          ),
                        ],
                      ],
                    ),
                  ),
                ),
              ),
            ],
          ],
        ],
      ),
      ),
    );
  }

  Widget _camChip(
    TcPalette palette, {
    required String label,
    required bool active,
    Color? activeColor,
    required VoidCallback onTap,
  }) {
    final tone = activeColor ?? palette.accent;
    return Material(
      color: Colors.transparent,
      child: InkWell(
        borderRadius: BorderRadius.circular(8),
        onTap: onTap,
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 3),
          decoration: BoxDecoration(
            color: active
                ? tone.withValues(alpha: 0.24)
                : palette.panelBlack.withValues(alpha: 0.72),
            borderRadius: BorderRadius.circular(8),
            border: Border.all(
              color: active ? tone : palette.borderGray,
            ),
          ),
          child: Text(
            label,
            style: TextStyle(
              color: active ? tone : palette.textPrimary,
              fontSize: 9.5,
              fontWeight: FontWeight.w800,
            ),
          ),
        ),
      ),
    );
  }

  Widget _sep(TcPalette palette) => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 6),
    child: Text(
      '|',
      style: TextStyle(
        color: palette.textPrimary.withValues(alpha: .42),
        fontSize: 8.5,
      ),
    ),
  );
}

/// Bottom quick scene operator strip ported from TC Studio's `QuickSceneStrip`.
class ObsQuickSceneStrip extends StatelessWidget {
  const ObsQuickSceneStrip({
    super.key,
    required this.state,
    required this.onScene,
    required this.onOperate,
    this.onAddScene,
  });

  final ObsStudioState state;
  final ValueChanged<String> onScene;
  final VoidCallback onOperate;
  final VoidCallback? onAddScene;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return Material(
      key: const ValueKey('quick-scene-strip'),
      color: palette.dockSurface.withValues(alpha: .72),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(11),
        side: BorderSide(color: palette.borderGray.withValues(alpha: .55)),
      ),
      clipBehavior: Clip.antiAlias,
      child: SizedBox(
        height: 32,
        child: Row(
          children: [
            TextButton.icon(
              key: const ValueKey('production-quick-operar'),
              onPressed: onOperate,
              icon: const Icon(Icons.bolt_rounded, size: 13),
              label: Text(tr('Operar'), style: const TextStyle(fontSize: 10)),
              style: TextButton.styleFrom(
                foregroundColor: palette.textSecondary,
                minimumSize: const Size(0, 26),
                padding: const EdgeInsets.symmetric(horizontal: 7),
                tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                visualDensity: VisualDensity.compact,
              ),
            ),
            Container(
              width: 1,
              height: 14,
              color: palette.borderGray.withValues(alpha: .4),
            ),
            Expanded(
              child: state.scenes.isEmpty
                  ? Center(
                      child: Text(
                        state.connected
                            ? tr('Sin escenas')
                            : tr('Cargando escenas...'),
                        style: TextStyle(
                          fontSize: 10,
                          color: palette.textSecondary,
                        ),
                      ),
                    )
                  : ListView.separated(
                      key: const ValueKey('quick-scene-scroll'),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 4,
                        vertical: 3,
                      ),
                      scrollDirection: Axis.horizontal,
                      itemCount: state.scenes.length,
                      separatorBuilder: (_, _) => const SizedBox(width: 4),
                      itemBuilder: (context, index) {
                        final scene = state.scenes[index];
                        final program = scene == state.activeScene;
                        final preview =
                            state.studioMode && scene == state.previewScene;
                        final color = preview
                            ? palette.statusReady
                            : program
                            ? palette.liveRed
                            : palette.borderGray;
                        return Tooltip(
                          message: state.studioMode
                              ? tr('{scene} · Preview → TAKE', {'scene': scene})
                              : tr('{scene} · Program', {'scene': scene}),
                          child: ConstrainedBox(
                            constraints: const BoxConstraints(maxWidth: 112),
                            child: OutlinedButton(
                              key: ValueKey('quick-scene-$scene'),
                              onPressed: () => onScene(scene),
                              style: OutlinedButton.styleFrom(
                                foregroundColor: palette.textPrimary,
                                backgroundColor: color.withValues(
                                  alpha: program || preview ? .18 : .05,
                                ),
                                side: BorderSide(
                                  color: color.withValues(alpha: .78),
                                ),
                                minimumSize: const Size(0, 24),
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 7,
                                ),
                                tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                                visualDensity: VisualDensity.compact,
                                shape: RoundedRectangleBorder(
                                  borderRadius: BorderRadius.circular(7),
                                ),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  if (program) ...[
                                    Icon(
                                      Icons.circle,
                                      color: palette.liveRed,
                                      size: 5,
                                    ),
                                    const SizedBox(width: 3),
                                  ],
                                  Flexible(
                                    child: Text(
                                      scene,
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: const TextStyle(
                                        fontSize: 10,
                                        fontWeight: FontWeight.w600,
                                      ),
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        );
                      },
                    ),
            ),
            if (onAddScene != null)
              IconButton(
                key: const ValueKey('studio-add-scene'),
                tooltip: tr('Nueva escena'),
                onPressed: onAddScene,
                icon: const Icon(Icons.add_rounded, size: 15),
                color: palette.textSecondary,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints.tightFor(
                  width: 28,
                  height: 28,
                ),
                style: IconButton.styleFrom(
                  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                ),
              ),
          ],
        ),
      ),
    );
  }
}

/// Rounded settings card matching TC Studio's `_SettingsSection`.
class TcSettingsSection extends StatelessWidget {
  const TcSettingsSection({
    super.key,
    required this.title,
    required this.children,
    this.trailing,
  });

  final String title;
  final List<Widget> children;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Material(
        color: palette.panelBlack,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(TcUi.sectionRadius),
          side: BorderSide(color: palette.borderGray),
        ),
        clipBehavior: Clip.antiAlias,
        child: Padding(
          padding: const EdgeInsets.all(TcUi.padding),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      title,
                      style: TextStyle(
                        fontWeight: FontWeight.w700,
                        fontSize: 13.5,
                        color: palette.textPrimary,
                      ),
                    ),
                  ),
                  ?trailing,
                ],
              ),
              const SizedBox(height: 8),
              ...children,
            ],
          ),
        ),
      ),
    );
  }
}

/// Panel header icon + title matching TC Studio's `_PanelTitle`.
class TcPanelTitle extends StatelessWidget {
  const TcPanelTitle({super.key, required this.title, required this.icon});

  final String title;
  final IconData icon;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 4, 4, 4),
      child: Row(
        children: [
          Container(
            width: 26,
            height: 26,
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(7),
              color: palette.accent.withValues(alpha: 0.14),
              border: Border.all(color: palette.accent.withValues(alpha: 0.35)),
            ),
            child: Icon(icon, size: 15, color: palette.accent),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              title,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: Theme.of(context).textTheme.titleMedium,
            ),
          ),
        ],
      ),
    );
  }
}

/// Outlined TC Studio dark action button.
class TcDarkButton extends StatelessWidget {
  const TcDarkButton({
    super.key,
    required this.label,
    required this.icon,
    this.active = false,
    this.activeColor,
    this.onPressed,
    this.tooltip,
  });

  final String label;
  final IconData icon;
  final bool active;
  final Color? activeColor;
  final VoidCallback? onPressed;
  final String? tooltip;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    final accent = activeColor ?? palette.accent;
    return Tooltip(
      message: tooltip ?? label,
      child: OutlinedButton.icon(
        onPressed: onPressed,
        style: OutlinedButton.styleFrom(
          foregroundColor: active ? accent : palette.textPrimary,
          iconColor: active ? accent : palette.textSecondary,
          backgroundColor: active
              ? accent.withValues(alpha: 0.14)
              : palette.panelRaised,
          side: BorderSide(
            color: active ? accent : palette.borderGray,
            width: active ? 1.5 : 1.0,
          ),
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(TcUi.controlRadius),
          ),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
        ),
        icon: Icon(icon, size: 16),
        label: Text(
          label,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
        ),
      ),
    );
  }
}

/// Theme selector chip matching TC Studio's `_ThemeOptionChip`.
class TcThemeOptionChip extends StatelessWidget {
  const TcThemeOptionChip({
    super.key,
    required this.theme,
    required this.selected,
    required this.onTap,
  });

  final TcThemeId theme;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final activePalette = TcThemeController.instance.palette;
    final swatch = tcPalettes[theme]!;
    return Material(
      color: Colors.transparent,
      child: InkWell(
        key: ValueKey('theme-option-${theme.id}'),
        borderRadius: BorderRadius.circular(10),
        onTap: onTap,
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          decoration: BoxDecoration(
            color: selected
                ? activePalette.accent.withValues(alpha: 0.16)
                : activePalette.panelRaised,
            borderRadius: BorderRadius.circular(10),
            border: Border.all(
              color: selected ? activePalette.accent : activePalette.borderGray,
              width: selected ? 1.5 : 1,
            ),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Container(
                width: 16,
                height: 16,
                decoration: BoxDecoration(
                  borderRadius: BorderRadius.circular(4),
                  border: Border.all(color: activePalette.borderGray),
                  gradient: LinearGradient(
                    begin: Alignment.topLeft,
                    end: Alignment.bottomRight,
                    colors: [swatch.panelBlack, swatch.accent],
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Text(
                tr(theme.label),
                style: TextStyle(
                  fontSize: 12,
                  fontWeight: selected ? FontWeight.bold : FontWeight.w600,
                  color: selected
                      ? activePalette.textPrimary
                      : activePalette.textSecondary,
                ),
              ),
              if (selected) ...[
                const SizedBox(width: 6),
                Icon(
                  Icons.check_circle_rounded,
                  size: 15,
                  color: activePalette.accent,
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}

/// Broadcast-grade stereo live audio level meter (VU Meter) with peak-hold,
/// ported directly from TC Studio.
class TcAudioLevelIndicator extends StatefulWidget {
  const TcAudioLevelIndicator({
    super.key,
    required this.level,
    this.levelL,
    this.levelR,
    this.isClipping = false,
    this.isLiveOrRecording = false,
    required this.hasInput,
    this.muted = false,
    this.onTapMute,
    this.onTapMixer,
    this.vertical = false,
  });

  final double level;
  final double? levelL;
  final double? levelR;
  final bool isClipping;
  final bool isLiveOrRecording;
  final bool hasInput;
  final bool muted;
  final VoidCallback? onTapMute;
  final VoidCallback? onTapMixer;
  final bool vertical;

  @override
  State<TcAudioLevelIndicator> createState() => _TcAudioLevelIndicatorState();
}

class _TcAudioLevelIndicatorState extends State<TcAudioLevelIndicator> {
  final Stopwatch _clock = Stopwatch()..start();
  double _peakL = 0.0;
  double _peakR = 0.0;
  int _holdUntilL = 0;
  int _holdUntilR = 0;
  int? _silenceStartMs;
  bool _silenceAlert = false;

  static const _green = Color(0xFF00E676);
  static const _amber = Color(0xFFFFB300);
  static const _red = Color(0xFFFF334B);

  @override
  void didUpdateWidget(TcAudioLevelIndicator oldWidget) {
    super.didUpdateWidget(oldWidget);
    final nowMs = _clock.elapsedMilliseconds;
    final rawL = (widget.levelL ?? widget.level).clamp(0.0, 1.0).toDouble();
    final rawR = (widget.levelR ?? widget.level).clamp(0.0, 1.0).toDouble();

    if (rawL >= _peakL) {
      _peakL = rawL;
      _holdUntilL = nowMs + 1400;
    } else if (nowMs >= _holdUntilL) {
      _peakL = math.max(rawL, _peakL - 0.035);
    }

    if (rawR >= _peakR) {
      _peakR = rawR;
      _holdUntilR = nowMs + 1400;
    } else if (nowMs >= _holdUntilR) {
      _peakR = math.max(rawR, _peakR - 0.035);
    }

    if (widget.isLiveOrRecording && !widget.muted && widget.hasInput) {
      if (rawL < 0.005 && rawR < 0.005) {
        _silenceStartMs ??= nowMs;
        if (nowMs - _silenceStartMs! >= 5000) {
          _silenceAlert = true;
        }
      } else {
        _silenceStartMs = null;
        _silenceAlert = false;
      }
    } else {
      _silenceStartMs = null;
      _silenceAlert = false;
    }
  }

  Color _levelColor(double val) {
    if (val >= 0.88) return _red;
    if (val >= 0.70) return _amber;
    return _green;
  }

  @override
  Widget build(BuildContext context) {
    final rawL = (widget.levelL ?? widget.level).clamp(0.0, 1.0).toDouble();
    final rawR = (widget.levelR ?? widget.level).clamp(0.0, 1.0).toDouble();
    final maxLvl = math.max(rawL, rawR);
    final active = widget.hasInput && maxLvl > 0.001 && !widget.muted;
    final clipping = (widget.isClipping || maxLvl >= 0.98) && !widget.muted;
    final meterL = tcAudioMeterScale(rawL);
    final meterR = tcAudioMeterScale(rawR);
    final meterPeakL = tcAudioMeterScale(_peakL);
    final meterPeakR = tcAudioMeterScale(_peakR);

    final IconData icon;
    final Color iconColor;
    if (widget.muted || !widget.hasInput) {
      icon = Icons.mic_off_rounded;
      iconColor = widget.muted ? _red : const Color(0xFF6B7280);
    } else if (_silenceAlert) {
      icon = Icons.mic_off_rounded;
      iconColor = _amber;
    } else if (!active) {
      icon = Icons.mic_none_rounded;
      iconColor = const Color(0xFF8B949E);
    } else {
      icon = Icons.mic_rounded;
      iconColor = clipping ? _red : _levelColor(maxLvl);
    }

    final palette = TcThemeController.instance.palette;
    final borderColor = clipping
        ? _red
        : _silenceAlert
        ? _amber
        : widget.muted
        ? _red.withValues(alpha: 0.6)
        : palette.borderGray.withValues(alpha: 0.45);

    final tooltip = widget.muted
        ? tr('Audio silenciado · Toca para activar · Mantén para Mezclador')
        : tr('VU Estéreo · Toca para silenciar · Mantén para Mezclador');

    return RepaintBoundary(
      child: Tooltip(
        message: tooltip,
        child: GestureDetector(
          onTap: widget.onTapMute,
          onLongPress: widget.onTapMixer,
          onDoubleTap: widget.onTapMixer,
          child: Container(
            key: const ValueKey('audio-level-indicator'),
            width: widget.vertical ? 34 : 112,
            height: widget.vertical ? 148 : 28,
          padding: widget.vertical
              ? const EdgeInsets.symmetric(horizontal: 3, vertical: 5)
              : const EdgeInsets.symmetric(horizontal: 5, vertical: 2),
          decoration: BoxDecoration(
            color: Colors.black,
            borderRadius: BorderRadius.circular(widget.vertical ? 10 : 999),
            border: Border.all(
              color: borderColor,
              width: clipping || _silenceAlert ? 1.4 : 0.9,
            ),
          ),
          child: widget.vertical
              ? LayoutBuilder(
                  builder: (context, constraints) {
                    final compact = constraints.maxHeight < 64;
                    return Column(
                      children: [
                        if (!compact)
                          Text(
                            clipping
                                ? tr('CLIP')
                                : (widget.muted
                                      ? tr('MUTE')
                                      : (widget.hasInput ? tr('IN') : '--')),
                            textScaler: TextScaler.noScaling,
                            style: TextStyle(
                              color: clipping || widget.muted
                                  ? _red
                                  : Colors.white,
                              fontSize: 6.5,
                              fontWeight: FontWeight.w900,
                            ),
                          ),
                        if (!compact) const SizedBox(height: 3),
                        Expanded(
                          child: ClipRect(
                            child: SizedBox(
                              width: double.infinity,
                              child: CustomPaint(
                                painter: _TcStereoVuPainter(
                                  levelL: widget.hasInput && !widget.muted
                                      ? meterL
                                      : 0,
                                  levelR: widget.hasInput && !widget.muted
                                      ? meterR
                                      : 0,
                                  peakL: widget.hasInput && !widget.muted
                                      ? meterPeakL
                                      : 0,
                                  peakR: widget.hasInput && !widget.muted
                                      ? meterPeakR
                                      : 0,
                                  active: active,
                                  vertical: true,
                                  troughColor: palette.panelRaised.withValues(
                                    alpha: 0.5,
                                  ),
                                  unlitColor: palette.borderGray.withValues(
                                    alpha: 0.48,
                                  ),
                                ),
                              ),
                            ),
                          ),
                        ),
                        if (!compact) const SizedBox(height: 2),
                        if (!compact)
                          const Text(
                            'L R',
                            textScaler: TextScaler.noScaling,
                            style: TextStyle(
                              fontSize: 8,
                              fontWeight: FontWeight.w900,
                              color: Colors.white,
                            ),
                          ),
                      ],
                    );
                  },
                )
              : Row(
                  children: [
                    Icon(icon, size: 14, color: iconColor),
                    const SizedBox(width: 4),
                    Expanded(
                      child: SizedBox(
                        height: 18,
                        child: CustomPaint(
                          painter: _TcStereoVuPainter(
                            levelL: widget.hasInput && !widget.muted
                                ? meterL
                                : 0,
                            levelR: widget.hasInput && !widget.muted
                                ? meterR
                                : 0,
                            peakL: widget.hasInput && !widget.muted
                                ? meterPeakL
                                : 0,
                            peakR: widget.hasInput && !widget.muted
                                ? meterPeakR
                                : 0,
                            active: active,
                            vertical: false,
                            troughColor: palette.panelRaised.withValues(
                              alpha: 0.5,
                            ),
                            unlitColor: palette.borderGray.withValues(
                              alpha: 0.25,
                            ),
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
          ),
        ),
      ),
    );
  }
}

class _TcStereoVuPainter extends CustomPainter {
  const _TcStereoVuPainter({
    required this.levelL,
    required this.levelR,
    required this.peakL,
    required this.peakR,
    required this.active,
    this.vertical = false,
    this.troughColor,
    this.unlitColor,
  });

  final double levelL;
  final double levelR;
  final double peakL;
  final double peakR;
  final bool active;
  final bool vertical;
  final Color? troughColor;
  final Color? unlitColor;

  static const _green = Color(0xFF00E676);
  static const _amber = Color(0xFFFFB300);
  static const _red = Color(0xFFFF334B);
  static final Paint _troughPaint = Paint();
  static final Paint _litPaint = Paint();
  static final Paint _unlitPaint = Paint();
  static final Paint _peakPaint = Paint();

  Color _meterColor(double val) {
    if (val >= 0.88) return _red;
    if (val >= 0.70) return _amber;
    return _green;
  }

  @override
  void paint(Canvas canvas, Size size) {
    if (size.width <= 0 || size.height <= 0) return;
    if (vertical) {
      _paintVertical(canvas, size);
    } else {
      _paintHorizontal(canvas, size);
    }
  }

  void _paintHorizontal(Canvas canvas, Size size) {
    const barCount = 18;
    const gap = 1.3;
    final barWidth = math.max(
      1.0,
      (size.width - gap * (barCount - 1)) / barCount,
    );
    const channelHeight = 5.0;
    final topOffset = math.max(0.0, (size.height - (channelHeight * 2 + 2)) / 2);
    _troughPaint.color = troughColor ?? const Color(0x801B1D26);
    _unlitPaint.color = unlitColor ?? const Color(0x40303642);

    canvas.drawRRect(
      RRect.fromRectAndRadius(
        Rect.fromLTWH(0, topOffset, size.width, channelHeight),
        const Radius.circular(2),
      ),
      _troughPaint,
    );
    canvas.drawRRect(
      RRect.fromRectAndRadius(
        Rect.fromLTWH(0, topOffset + channelHeight + 2, size.width, channelHeight),
        const Radius.circular(2),
      ),
      _troughPaint,
    );
    _drawHBar(canvas, topOffset, channelHeight, levelL, peakL, barCount, barWidth, gap);
    _drawHBar(canvas, topOffset + channelHeight + 2, channelHeight, levelR, peakR, barCount, barWidth, gap);
  }

  void _drawHBar(
    Canvas canvas,
    double top,
    double height,
    double level,
    double peak,
    int barCount,
    double barWidth,
    double gap,
  ) {
    _litPaint.color = _meterColor(level);
    for (var i = 0; i < barCount; i++) {
      final threshold = (i + 1) / barCount;
      final x = i * (barWidth + gap);
      canvas.drawRect(
        Rect.fromLTWH(x, top, barWidth, height),
        active && level >= threshold ? _litPaint : _unlitPaint,
      );
    }
    if (active && peak > 0.05) {
      final totalW = barCount * (barWidth + gap) - gap;
      final peakX = (peak.clamp(0.0, 1.0) * totalW)
          .clamp(0.0, math.max(0.0, totalW - 1.2))
          .toDouble();
      _peakPaint.color = peak >= 0.88 ? _red : (peak >= 0.70 ? _amber : Colors.white);
      canvas.drawRect(Rect.fromLTWH(peakX, top, 1.2, height), _peakPaint);
    }
  }

  void _paintVertical(Canvas canvas, Size size) {
    const barCount = 18;
    final gap = math.min(1.5, size.height / (barCount * 5));
    const centerGap = 3.5;
    const channelWidth = 5.5;
    final leftOffset = math.max(0.0, (size.width - (channelWidth * 2 + centerGap)) / 2);
    final segH = math.max(0.5, (size.height - gap * (barCount - 1)) / barCount);
    _troughPaint.color = troughColor ?? const Color(0x801B1D26);
    _unlitPaint.color = unlitColor ?? const Color(0x60303642);

    canvas.drawRRect(
      RRect.fromRectAndRadius(
        Rect.fromLTWH(leftOffset, 0, channelWidth, size.height),
        const Radius.circular(2.5),
      ),
      _troughPaint,
    );
    canvas.drawRRect(
      RRect.fromRectAndRadius(
        Rect.fromLTWH(leftOffset + channelWidth + centerGap, 0, channelWidth, size.height),
        const Radius.circular(2.5),
      ),
      _troughPaint,
    );
    _drawVBar(canvas, leftOffset, channelWidth, levelL, peakL, barCount, segH, gap, size.height);
    _drawVBar(canvas, leftOffset + channelWidth + centerGap, channelWidth, levelR, peakR, barCount, segH, gap, size.height);
  }

  void _drawVBar(
    Canvas canvas,
    double left,
    double width,
    double level,
    double peak,
    int barCount,
    double segH,
    double gap,
    double totalH,
  ) {
    _litPaint.color = _meterColor(level);
    for (var i = 0; i < barCount; i++) {
      final threshold = (i + 1) / barCount;
      final y = (totalH - segH - i * (segH + gap))
          .clamp(0.0, math.max(0.0, totalH - segH))
          .toDouble();
      canvas.drawRect(
        Rect.fromLTWH(left, y, width, segH),
        active && level >= threshold ? _litPaint : _unlitPaint,
      );
    }
    if (active && peak > 0.05) {
      final peakY = (totalH - (peak.clamp(0.0, 1.0) * totalH))
          .clamp(0.0, math.max(0.0, totalH - 1.2))
          .toDouble();
      _peakPaint.color = peak >= 0.88 ? _red : (peak >= 0.70 ? _amber : Colors.white);
      canvas.drawRect(Rect.fromLTWH(left, peakY, width, 1.2), _peakPaint);
    }
  }

  @override
  bool shouldRepaint(_TcStereoVuPainter oldDelegate) =>
      oldDelegate.levelL != levelL ||
      oldDelegate.levelR != levelR ||
      oldDelegate.peakL != peakL ||
      oldDelegate.peakR != peakR ||
      oldDelegate.active != active ||
      oldDelegate.vertical != vertical;
}

/// Broadcast-grade stereo VU meter with dBFS scale for Studio Mode & Mixer header.
class TcStudioStereoVuMeter extends StatefulWidget {
  const TcStudioStereoVuMeter({
    super.key,
    required this.levelL,
    required this.levelR,
    required this.clipping,
    required this.muted,
    required this.outputActive,
    this.onTapMixer,
  });

  final double levelL;
  final double levelR;
  final bool clipping;
  final bool muted;
  final bool outputActive;
  final VoidCallback? onTapMixer;

  @override
  State<TcStudioStereoVuMeter> createState() => _TcStudioStereoVuMeterState();
}

class _TcStudioStereoVuMeterState extends State<TcStudioStereoVuMeter> {
  double _peakL = 0.0;
  double _peakR = 0.0;
  DateTime _holdL = DateTime.now();
  DateTime _holdR = DateTime.now();

  static const _red = Color(0xFFFF334B);
  static const _green = Color(0xFF00E676);
  static const _amber = Color(0xFFFFB300);

  @override
  void didUpdateWidget(TcStudioStereoVuMeter oldWidget) {
    super.didUpdateWidget(oldWidget);
    final now = DateTime.now();
    final rawL = widget.levelL.clamp(0.0, 1.0);
    final rawR = widget.levelR.clamp(0.0, 1.0);
    if (rawL >= _peakL) {
      _peakL = rawL;
      _holdL = now.add(const Duration(milliseconds: 1400));
    } else if (now.isAfter(_holdL)) {
      _peakL = math.max(rawL, _peakL - 0.035);
    }
    if (rawR >= _peakR) {
      _peakR = rawR;
      _holdR = now.add(const Duration(milliseconds: 1400));
    } else if (now.isAfter(_holdR)) {
      _peakR = math.max(rawR, _peakR - 0.035);
    }
  }

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    final rawL = widget.muted ? 0.0 : widget.levelL.clamp(0.0, 1.0);
    final rawR = widget.muted ? 0.0 : widget.levelR.clamp(0.0, 1.0);
    final maxLvl = math.max(rawL, rawR);
    final isClip = (widget.clipping || maxLvl >= 0.98) && !widget.muted;
    final db = maxLvl > 0.001
        ? (20 * math.log(maxLvl) / math.ln10).round()
        : -60;
    return InkWell(
      onTap: widget.onTapMixer,
      borderRadius: BorderRadius.circular(8),
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
        decoration: BoxDecoration(
          color: palette.panelBlack,
          borderRadius: BorderRadius.circular(8),
          border: Border.all(
            color: isClip
                ? _red
                : widget.muted
                ? _red.withValues(alpha: 0.45)
                : palette.borderGray.withValues(alpha: 0.6),
          ),
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 4,
                    vertical: 1,
                  ),
                  decoration: BoxDecoration(
                    color: widget.outputActive
                        ? const Color(0xFF1E3A8A)
                        : palette.panelRaised,
                    borderRadius: BorderRadius.circular(3),
                  ),
                  child: Text(
                    widget.outputActive ? tr('SALIDA') : tr('MEZCLA'),
                    style: TextStyle(
                      fontSize: 8,
                      fontWeight: FontWeight.w900,
                      color: widget.outputActive
                          ? const Color(0xFF93C5FD)
                          : palette.textSecondary,
                    ),
                  ),
                ),
                const Spacer(),
                Text(
                  widget.muted
                      ? tr('MUTE')
                      : (isClip ? tr('CLIP!') : '$db dB'),
                  style: TextStyle(
                    fontSize: 8.5,
                    fontWeight: FontWeight.w800,
                    color: widget.muted || isClip
                        ? _red
                        : (maxLvl >= 0.70 ? _amber : _green),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 4),
            _channelRow('L', tcAudioMeterScale(rawL), tcAudioMeterScale(_peakL), palette),
            const SizedBox(height: 3),
            _channelRow('R', tcAudioMeterScale(rawR), tcAudioMeterScale(_peakR), palette),
          ],
        ),
      ),
    );
  }

  Widget _channelRow(String label, double lvl, double pk, TcPalette palette) {
    return Row(
      children: [
        SizedBox(
          width: 11,
          child: Text(
            label,
            style: TextStyle(
              fontSize: 8,
              fontWeight: FontWeight.w900,
              color: palette.textSecondary,
            ),
          ),
        ),
        const SizedBox(width: 4),
        Expanded(
          child: SizedBox(
            height: 5,
            child: CustomPaint(
              painter: _SingleLedBarPainter(
                level: lvl,
                peak: pk,
                muted: widget.muted,
                trough: palette.panelRaised.withValues(alpha: 0.55),
                unlit: palette.borderGray.withValues(alpha: 0.35),
              ),
            ),
          ),
        ),
      ],
    );
  }
}

class _SingleLedBarPainter extends CustomPainter {
  const _SingleLedBarPainter({
    required this.level,
    required this.peak,
    required this.muted,
    required this.trough,
    required this.unlit,
  });

  final double level;
  final double peak;
  final bool muted;
  final Color trough;
  final Color unlit;

  static const _green = Color(0xFF00E676);
  static const _amber = Color(0xFFFFB300);
  static const _red = Color(0xFFFF334B);
  static final Paint _troughPaint = Paint();
  static final Paint _litPaint = Paint();
  static final Paint _unlitPaint = Paint();
  static final Paint _peakPaint = Paint();

  @override
  void paint(Canvas canvas, Size size) {
    if (size.width < 10) return;
    final barCount = size.width < 100 ? 18 : 26;
    const gap = 1.2;
    final barW = math.max(1.0, (size.width - gap * (barCount - 1)) / barCount);
    _troughPaint.color = trough;
    _unlitPaint.color = unlit;
    canvas.drawRRect(
      RRect.fromRectAndRadius(Offset.zero & size, const Radius.circular(1.6)),
      _troughPaint,
    );
    _litPaint.color = level >= 0.88
        ? _red
        : (level >= 0.70 ? _amber : _green);
    for (var i = 0; i < barCount; i++) {
      final threshold = (i + 1) / barCount;
      final x = i * (barW + gap);
      canvas.drawRect(
        Rect.fromLTWH(x, 0, barW, size.height),
        !muted && level >= threshold ? _litPaint : _unlitPaint,
      );
    }
    if (!muted && peak > 0.05) {
      final totalW = barCount * (barW + gap) - gap;
      final peakX = (peak.clamp(0.0, 1.0) * totalW)
          .clamp(0.0, math.max(0.0, totalW - 1.2))
          .toDouble();
      _peakPaint.color = peak >= 0.88 ? _red : (peak >= 0.70 ? _amber : Colors.white);
      canvas.drawRect(Rect.fromLTWH(peakX, 0, 1.2, size.height), _peakPaint);
    }
  }

  @override
  bool shouldRepaint(_SingleLedBarPainter oldDelegate) =>
      oldDelegate.level != level ||
      oldDelegate.peak != peak ||
      oldDelegate.muted != muted;
}
