// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/material.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';
import 'studio_sheets.dart';

String formatDurationHms(int totalSec) {
  final s = totalSec < 0 ? 0 : totalSec;
  final h = s ~/ 3600;
  final m = (s % 3600) ~/ 60;
  final sec = s % 60;
  final mm = m.toString().padLeft(2, '0');
  final ss = sec.toString().padLeft(2, '0');
  if (h > 0) return '${h.toString().padLeft(2, '0')}:$mm:$ss';
  return '$mm:$ss';
}

Widget _proSheetFrame(
  BuildContext ctx, {
  required double maxFraction,
  required Widget child,
}) {
  final mq = MediaQuery.of(ctx);
  final kb = mq.viewInsets.bottom;
  final double maxH = (mq.size.height - kb - mq.viewPadding.top - 12).clamp(
    90.0,
    mq.size.height * maxFraction,
  );
  return Padding(
    padding: EdgeInsets.only(bottom: kb),
    child: SafeArea(
      top: false,
      child: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: maxH),
        child: child,
      ),
    ),
  );
}

// ============================================================================
// 1. REAL-TIME OBS VU METER BAR (60 FPS CustomPainter, Stereo L/R)
// ============================================================================
class ObsVuMeterBar extends StatelessWidget {
  final ObsAudioLevel level;
  final bool muted;
  final double height;

  const ObsVuMeterBar({
    super.key,
    required this.level,
    required this.muted,
    this.height = 11,
  });

  @override
  Widget build(BuildContext context) {
    return ClipRRect(
      borderRadius: BorderRadius.circular(2),
      child: SizedBox(
        height: height,
        width: double.infinity,
        child: CustomPaint(
          painter: _ObsVuMeterPainter(level: level, muted: muted),
        ),
      ),
    );
  }
}

class _ObsVuMeterPainter extends CustomPainter {
  final ObsAudioLevel level;
  final bool muted;

  const _ObsVuMeterPainter({required this.level, required this.muted});

  static double _norm(double db) => ((db + 60.0) / 60.0).clamp(0.0, 1.0);

  @override
  void paint(Canvas canvas, Size size) {
    final bgPaint = Paint()..color = const Color(0xFF0E1117);
    canvas.drawRect(Offset.zero & size, bgPaint);

    final halfH = (size.height - 1.5) / 2.0;
    _drawChannel(
      canvas,
      Rect.fromLTWH(0, 0, size.width, halfH),
      level.magL,
      level.peakL,
    );
    _drawChannel(
      canvas,
      Rect.fromLTWH(0, halfH + 1.5, size.width, halfH),
      level.magR,
      level.peakR,
    );

    // Subtle dB tick marks (-40, -20, -9 dB)
    final tickPaint = Paint()
      ..color = Colors.white.withValues(alpha: 0.16)
      ..strokeWidth = 1;
    for (final db in const [-40.0, -20.0, -9.0]) {
      final x = _norm(db) * size.width;
      canvas.drawLine(Offset(x, 0), Offset(x, size.height), tickPaint);
    }
  }

  void _drawChannel(Canvas canvas, Rect rect, double magDb, double peakDb) {
    final w = rect.width;
    final magFrac = _norm(magDb);
    final peakFrac = _norm(peakDb);

    // Threshold stops: Green (-60..-20 dB => 0..0.667), Yellow (-20..-9 dB => 0.667..0.85), Red (-9..0 dB => 0.85..1.0)
    const double gEnd = 40.0 / 60.0;
    const double yEnd = 51.0 / 60.0;

    final Color cGreen = muted
        ? const Color(0xFF475569)
        : const Color(0xFF22C55E);
    final Color cYellow = muted
        ? const Color(0xFF64748B)
        : const Color(0xFFEAB308);
    final Color cRed = muted
        ? const Color(0xFF94A3B8)
        : const Color(0xFFEF4444);

    if (magFrac > 0.002) {
      final gW = (magFrac.clamp(0.0, gEnd)) * w;
      if (gW > 0) {
        canvas.drawRect(
          Rect.fromLTWH(rect.left, rect.top, gW, rect.height),
          Paint()..color = cGreen,
        );
      }
      if (magFrac > gEnd) {
        final yW = (magFrac.clamp(gEnd, yEnd) - gEnd) * w;
        canvas.drawRect(
          Rect.fromLTWH(rect.left + gEnd * w, rect.top, yW, rect.height),
          Paint()..color = cYellow,
        );
      }
      if (magFrac > yEnd) {
        final rW = (magFrac - yEnd) * w;
        canvas.drawRect(
          Rect.fromLTWH(rect.left + yEnd * w, rect.top, rW, rect.height),
          Paint()..color = cRed,
        );
      }
    }

    if (peakFrac > 0.01) {
      final px = (peakFrac * w).clamp(0.0, w - 2.0);
      final pColor = peakFrac > yEnd
          ? cRed
          : (peakFrac > gEnd ? cYellow : cGreen);
      canvas.drawRect(
        Rect.fromLTWH(rect.left + px, rect.top, 2.0, rect.height),
        Paint()..color = pColor.withValues(alpha: 0.95),
      );
    }
  }

  @override
  bool shouldRepaint(covariant _ObsVuMeterPainter old) =>
      old.muted != muted ||
      old.level.magL != level.magL ||
      old.level.magR != level.magR ||
      old.level.peakL != level.peakL ||
      old.level.peakR != level.peakR;
}

// ============================================================================
// 2. DIRECT TOUCH CANVAS TRANSFORM OVERLAY (TAP, DRAG, PINCH-TO-ZOOM)
// ============================================================================
class CanvasTransformOverlay extends StatefulWidget {
  final List<ObsSourceItem> sources;
  final int baseW;
  final int baseH;
  final int? selectedId;
  final ValueChanged<int?> onSelect;
  final Future<void> Function(
    int id,
    double dx,
    double dy,
    double scaleFactor,
    bool save,
  )
  onTransformDelta;

  const CanvasTransformOverlay({
    super.key,
    required this.sources,
    required this.baseW,
    required this.baseH,
    required this.selectedId,
    required this.onSelect,
    required this.onTransformDelta,
  });

  @override
  State<CanvasTransformOverlay> createState() => _CanvasTransformOverlayState();
}

class _CanvasTransformOverlayState extends State<CanvasTransformOverlay> {
  Offset? _lastFocal;
  double _lastScale = 1.0;
  double _pendingDx = 0.0;
  double _pendingDy = 0.0;
  double _pendingScale = 1.0;
  bool _sending = false;
  // Visual preview offset while finger drags so the red box stays glued at 60 FPS
  double _liveDx = 0.0;
  double _liveDy = 0.0;
  double _liveScale = 1.0;

  ObsSourceItem? get _selected {
    if (widget.selectedId == null) return null;
    for (final s in widget.sources) {
      if (s.id == widget.selectedId) return s;
    }
    return null;
  }

  Rect _canvasRectToWidget(ObsSourceItem s, Size size) {
    final bw = widget.baseW > 0 ? widget.baseW.toDouble() : 1920.0;
    final bh = widget.baseH > 0 ? widget.baseH.toDouble() : 1080.0;
    final sx = size.width / bw;
    final sy = size.height / bh;
    final cx = (s.x + s.w * 0.5 + _liveDx) * sx;
    final cy = (s.y + s.h * 0.5 + _liveDy) * sy;
    final rw = (s.w * _liveScale) * sx;
    final rh = (s.h * _liveScale) * sy;
    return Rect.fromCenter(
      center: Offset(cx, cy),
      width: rw.clamp(14.0, size.width * 3),
      height: rh.clamp(14.0, size.height * 3),
    );
  }

  void _handleTap(TapUpDetails details, Size size) {
    final bw = widget.baseW > 0 ? widget.baseW.toDouble() : 1920.0;
    final bh = widget.baseH > 0 ? widget.baseH.toDouble() : 1080.0;
    final cx = (details.localPosition.dx / size.width) * bw;
    final cy = (details.localPosition.dy / size.height) * bh;

    // Hit test from topmost layer to bottommost (OBS list order: last item in enum is topmost!)
    ObsSourceItem? hit;
    for (int i = widget.sources.length - 1; i >= 0; i--) {
      final s = widget.sources[i];
      if (!s.visible || s.w <= 2 || s.h <= 2) continue;
      if (cx >= s.x && cx <= s.x + s.w && cy >= s.y && cy <= s.y + s.h) {
        hit = s;
        break;
      }
    }
    if (hit != null) {
      widget.onSelect(hit.id);
    } else {
      widget.onSelect(null);
    }
  }

  Future<void> _flushDelta({bool save = false}) async {
    final sel = _selected;
    if (sel == null || sel.locked) return;
    if (_sending && !save) return;
    final dx = _pendingDx;
    final dy = _pendingDy;
    final sf = _pendingScale;
    if (!save && dx.abs() < 0.2 && dy.abs() < 0.2 && (sf - 1.0).abs() < 0.002) {
      return;
    }
    _pendingDx = 0;
    _pendingDy = 0;
    _pendingScale = 1.0;
    _sending = true;
    try {
      await widget.onTransformDelta(sel.id, dx, dy, sf, save);
    } finally {
      _sending = false;
    }
  }

  @override
  Widget build(BuildContext context) {
    final sel = _selected;
    return LayoutBuilder(
      builder: (ctx, box) {
        final size = box.biggest;
        return GestureDetector(
          behavior: HitTestBehavior.translucent,
          onTapUp: (d) => _handleTap(d, size),
          onScaleStart: sel == null || sel.locked
              ? null
              : (d) {
                  _lastFocal = d.localFocalPoint;
                  _lastScale = 1.0;
                  _liveDx = 0;
                  _liveDy = 0;
                  _liveScale = 1.0;
                },
          onScaleUpdate: sel == null || sel.locked
              ? null
              : (d) {
                  final prev = _lastFocal ?? d.localFocalPoint;
                  final delta = d.localFocalPoint - prev;
                  _lastFocal = d.localFocalPoint;
                  final bw = widget.baseW > 0
                      ? widget.baseW.toDouble()
                      : 1920.0;
                  final bh = widget.baseH > 0
                      ? widget.baseH.toDouble()
                      : 1080.0;
                  final cdx = (delta.dx / size.width) * bw;
                  final cdy = (delta.dy / size.height) * bh;
                  final stepScale = d.pointerCount >= 2
                      ? (d.scale / _lastScale).clamp(0.7, 1.4)
                      : 1.0;
                  _lastScale = d.scale;

                  _pendingDx += cdx;
                  _pendingDy += cdy;
                  _pendingScale *= stepScale;
                  setState(() {
                    _liveDx += cdx;
                    _liveDy += cdy;
                    _liveScale = (_liveScale * stepScale).clamp(0.1, 8.0);
                  });
                  unawaited(_flushDelta(save: false));
                },
          onScaleEnd: sel == null || sel.locked
              ? null
              : (_) async {
                  await _flushDelta(save: true);
                  if (mounted) {
                    setState(() {
                      _liveDx = 0;
                      _liveDy = 0;
                      _liveScale = 1.0;
                    });
                  }
                },
          child: CustomPaint(
            size: size,
            painter: sel != null && sel.visible && sel.w > 1 && sel.h > 1
                ? _ObsSelectionPainter(
                    rect: _canvasRectToWidget(sel, size),
                    locked: sel.locked,
                  )
                : null,
          ),
        );
      },
    );
  }
}

class _ObsSelectionPainter extends CustomPainter {
  final Rect rect;
  final bool locked;

  const _ObsSelectionPainter({required this.rect, required this.locked});

  @override
  void paint(Canvas canvas, Size size) {
    final Color accent = locked
        ? const Color(0xFFF59E0B)
        : const Color(0xFFEF4444);
    final border = Paint()
      ..color = accent
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2.0;
    canvas.drawRect(rect, border);

    // Classic OBS corner & midpoint handles
    final handlePaint = Paint()..color = accent;
    final handleStroke = Paint()
      ..color = Colors.white
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.0;
    const double r = 4.2;
    final pts = <Offset>[
      rect.topLeft,
      rect.topCenter,
      rect.topRight,
      rect.centerRight,
      rect.bottomRight,
      rect.bottomCenter,
      rect.bottomLeft,
      rect.centerLeft,
    ];
    for (final p in pts) {
      final hr = Rect.fromCenter(center: p, width: r * 2, height: r * 2);
      canvas.drawRect(hr, handlePaint);
      canvas.drawRect(hr, handleStroke);
    }
  }

  @override
  bool shouldRepaint(covariant _ObsSelectionPainter old) =>
      old.rect != rect || old.locked != locked;
}

// ============================================================================
// 3. COMPACT CANVAS TRANSFORM TOOLBAR (SHOWN WHEN A SOURCE IS SELECTED)
// ============================================================================
class CanvasTransformToolbar extends StatelessWidget {
  final ObsSourceItem source;
  final ObsThemePalette palette;
  final VoidCallback onToggleLock;
  final ValueChanged<String> onPreset;
  final VoidCallback onFineTune;
  final VoidCallback onClose;

  const CanvasTransformToolbar({
    super.key,
    required this.source,
    required this.palette,
    required this.onToggleLock,
    required this.onPreset,
    required this.onFineTune,
    required this.onClose,
  });

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 3),
      decoration: BoxDecoration(
        color: palette.bgBase,
        borderRadius: BorderRadius.circular(4),
        border: Border.all(
          color: source.locked ? const Color(0xFFF59E0B) : palette.liveRed,
        ),
      ),
      child: Row(
        children: [
          Icon(
            source.locked ? Icons.lock_rounded : Icons.open_with_rounded,
            size: 14,
            color: source.locked ? const Color(0xFFF59E0B) : palette.liveRed,
          ),
          const SizedBox(width: 5),
          ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 96),
            child: Text(
              source.name,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(
                fontSize: 11,
                fontWeight: FontWeight.w700,
                color: palette.text,
              ),
            ),
          ),
          const SizedBox(width: 6),
          Expanded(
            child: SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Row(
                children: [
                  _toolBtn(
                    icon: source.locked
                        ? Icons.lock_open_rounded
                        : Icons.lock_outline_rounded,
                    tip: source.locked ? 'Desbloquear' : 'Bloquear',
                    onTap: onToggleLock,
                  ),
                  _toolBtn(
                    icon: Icons.fit_screen_rounded,
                    tip: 'Ajustar',
                    onTap: () => onPreset('fit'),
                  ),
                  _toolBtn(
                    icon: Icons.filter_center_focus_rounded,
                    tip: 'Centrar',
                    onTap: () => onPreset('center'),
                  ),
                  _toolBtn(
                    icon: Icons.aspect_ratio_rounded,
                    tip: 'Estirar',
                    onTap: () => onPreset('stretch'),
                  ),
                  _toolBtn(
                    icon: Icons.flip_rounded,
                    tip: 'Espejo H',
                    onTap: () => onPreset('flip_h'),
                  ),
                  _toolBtn(
                    icon: Icons.flip_camera_android_rounded,
                    tip: 'Espejo V',
                    onTap: () => onPreset('flip_v'),
                  ),
                  _toolBtn(
                    icon: Icons.rotate_right_rounded,
                    tip: 'Rotar 90°',
                    onTap: () => onPreset('rot90'),
                  ),
                  _toolBtn(
                    icon: Icons.crop_rounded,
                    tip: 'Recorte / Precisión',
                    onTap: onFineTune,
                  ),
                  _toolBtn(
                    icon: Icons.restart_alt_rounded,
                    tip: 'Restablecer',
                    onTap: () => onPreset('reset'),
                  ),
                ],
              ),
            ),
          ),
          IconButton(
            padding: EdgeInsets.zero,
            constraints: const BoxConstraints(minWidth: 26, minHeight: 26),
            tooltip: 'Deseleccionar',
            onPressed: onClose,
            icon: Icon(Icons.close_rounded, size: 16, color: palette.textMuted),
          ),
        ],
      ),
    );
  }

  Widget _toolBtn({
    required IconData icon,
    required String tip,
    required VoidCallback onTap,
  }) {
    return Tooltip(
      message: tip,
      child: InkWell(
        borderRadius: BorderRadius.circular(4),
        onTap: onTap,
        child: Container(
          margin: const EdgeInsets.symmetric(horizontal: 2),
          padding: const EdgeInsets.all(5),
          decoration: BoxDecoration(
            color: palette.bgButton,
            borderRadius: BorderRadius.circular(4),
            border: Border.all(color: palette.borderStrong),
          ),
          child: Icon(icon, size: 15, color: palette.text),
        ),
      ),
    );
  }
}

// ============================================================================
// 4. FINE-TUNE TRANSFORM & CROP SHEET
// ============================================================================
Future<void> showTransformEditorSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsSourceItem source,
  required Future<void> Function() onUpdated,
}) async {
  double rot = source.rot.clamp(0, 360);
  double cropL = source.cropLeft.toDouble().clamp(0, 1000);
  double cropR = source.cropRight.toDouble().clamp(0, 1000);
  double cropT = source.cropTop.toDouble().clamp(0, 1000);
  double cropB = source.cropBottom.toDouble().clamp(0, 1000);
  final maxCropX = (source.srcW > 40 ? source.srcW * 0.45 : 400.0).clamp(
    100.0,
    1600.0,
  );
  final maxCropY = (source.srcH > 40 ? source.srcH * 0.45 : 400.0).clamp(
    100.0,
    1600.0,
  );

  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setSheet) {
        Future<void> push(bool save) async {
          await bridge.sceneSourceAction({
            'action': 'transform_set',
            'id': source.id,
            'rot': rot,
            'cropLeft': cropL.round(),
            'cropRight': cropR.round(),
            'cropTop': cropT.round(),
            'cropBottom': cropB.round(),
            'save': save,
          });
          if (save) await onUpdated();
        }

        Widget sliderRow(
          String label,
          double val,
          double max,
          String unit,
          ValueChanged<double> onChanged,
        ) {
          return Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Text(
                    label,
                    style: TextStyle(fontSize: 12, color: palette.text),
                  ),
                  const Spacer(),
                  Text(
                    '${val.round()}$unit',
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w700,
                      color: palette.primaryLight,
                    ),
                  ),
                ],
              ),
              Slider(
                value: val.clamp(0, max),
                min: 0,
                max: max,
                onChanged: (v) {
                  setSheet(() => onChanged(v));
                  unawaited(push(false));
                },
                onChangeEnd: (_) => push(true),
              ),
            ],
          );
        }

        return _proSheetFrame(
          ctx,
          maxFraction: 0.82,
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(14, 12, 14, 14),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(
                      Icons.crop_rotate_rounded,
                      color: palette.primaryLight,
                      size: 19,
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        'Transformación y recorte · ${source.name}',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          fontSize: 14.5,
                          fontWeight: FontWeight.w800,
                          color: palette.text,
                        ),
                      ),
                    ),
                    IconButton(
                      visualDensity: VisualDensity.compact,
                      onPressed: () => Navigator.pop(ctx),
                      icon: Icon(Icons.close_rounded, color: palette.textMuted),
                    ),
                  ],
                ),
                const Divider(height: 12),
                sliderRow('Rotación', rot, 360, '°', (v) => rot = v),
                sliderRow(
                  'Recorte Izquierda',
                  cropL,
                  maxCropX,
                  ' px',
                  (v) => cropL = v,
                ),
                sliderRow(
                  'Recorte Derecha',
                  cropR,
                  maxCropX,
                  ' px',
                  (v) => cropR = v,
                ),
                sliderRow(
                  'Recorte Arriba',
                  cropT,
                  maxCropY,
                  ' px',
                  (v) => cropT = v,
                ),
                sliderRow(
                  'Recorte Abajo',
                  cropB,
                  maxCropY,
                  ' px',
                  (v) => cropB = v,
                ),
                const SizedBox(height: 8),
                Row(
                  children: [
                    Expanded(
                      child: OutlinedButton(
                        onPressed: () async {
                          await bridge.sceneSourceAction({
                            'action': 'transform_preset',
                            'id': source.id,
                            'preset': 'reset',
                          });
                          await onUpdated();
                          if (ctx.mounted) Navigator.pop(ctx);
                        },
                        child: const Text('Restablecer'),
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: FilledButton(
                        onPressed: () async {
                          await push(true);
                          if (ctx.mounted) Navigator.pop(ctx);
                        },
                        child: const Text('Listo'),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        );
      },
    ),
  );
}

// ============================================================================
// 5. ADVANCED AUDIO PROPERTIES SHEET (MONITORING, SYNC OFFSET, BALANCE, FILTERS)
// ============================================================================
Future<void> showAdvancedAudioSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsAudioChannel channel,
  required Future<void> Function() onUpdated,
}) async {
  double balance = channel.balance.clamp(0.0, 1.0);
  int syncMs = channel.syncOffsetMs.clamp(-950, 2000);
  int monitoring = channel.monitoring.clamp(0, 2);
  int audioMixers = channel.audioMixers & 0x3F;

  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setSheet) {
        Future<void> apply() async {
          await bridge.executeAction({
            'action': 'set_audio_advanced',
            'source': channel.name,
            'balance': balance,
            'syncOffsetMs': syncMs,
            'monitoring': monitoring,
            'audioMixers': audioMixers,
          });
          await onUpdated();
        }

        final balLabel = (balance - 0.5).abs() < 0.03
            ? 'Centro'
            : (balance < 0.5
                  ? 'Izq ${((0.5 - balance) * 200).round()}%'
                  : 'Der ${((balance - 0.5) * 200).round()}%');

        return _proSheetFrame(
          ctx,
          maxFraction: 0.82,
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(14, 12, 14, 14),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(
                      Icons.graphic_eq_rounded,
                      color: palette.primaryLight,
                      size: 19,
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        'Audio avanzado · ${channel.name}',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          fontSize: 14.5,
                          fontWeight: FontWeight.w800,
                          color: palette.text,
                        ),
                      ),
                    ),
                    IconButton(
                      visualDensity: VisualDensity.compact,
                      onPressed: () => Navigator.pop(ctx),
                      icon: Icon(Icons.close_rounded, color: palette.textMuted),
                    ),
                  ],
                ),
                const Divider(height: 12),
                Text(
                  'Monitoreo de audio',
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w700,
                    color: palette.textMuted,
                  ),
                ),
                const SizedBox(height: 6),
                SegmentedButton<int>(
                  segments: const [
                    ButtonSegment(
                      value: 0,
                      label: Text('Off', style: TextStyle(fontSize: 11.5)),
                    ),
                    ButtonSegment(
                      value: 1,
                      label: Text(
                        'Solo monitor',
                        style: TextStyle(fontSize: 11.5),
                      ),
                    ),
                    ButtonSegment(
                      value: 2,
                      label: Text(
                        'Monitor + Salida',
                        style: TextStyle(fontSize: 11.5),
                      ),
                    ),
                  ],
                  selected: {monitoring},
                  onSelectionChanged: (s) {
                    setSheet(() => monitoring = s.first);
                    unawaited(apply());
                  },
                ),
                const SizedBox(height: 14),
                Text(
                  'Asignar a pistas de audio',
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w700,
                    color: palette.textMuted,
                  ),
                ),
                const SizedBox(height: 6),
                Wrap(
                  spacing: 6,
                  runSpacing: 4,
                  children: [
                    for (int i = 0; i < 6; i++)
                      FilterChip(
                        visualDensity: VisualDensity.compact,
                        label: Text(
                          'Pista \${i + 1}',
                          style: const TextStyle(fontSize: 11),
                        ),
                        selected: (audioMixers & (1 << i)) != 0,
                        onSelected: (selected) {
                          setSheet(() {
                            if (selected) {
                              audioMixers |= 1 << i;
                            } else {
                              audioMixers &= ~(1 << i);
                            }
                          });
                          unawaited(apply());
                        },
                      ),
                  ],
                ),
                const SizedBox(height: 5),
                Text(
                  'La emisión directa usa la Pista 1. Las pistas seleccionadas para grabar se configuran en Ajustes > Salida.',
                  style: TextStyle(fontSize: 10.5, color: palette.textMuted),
                ),
                const SizedBox(height: 14),
                Row(
                  children: [
                    Text(
                      'Retraso de sincronización (Sync Offset)',
                      style: TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w700,
                        color: palette.text,
                      ),
                    ),
                    const Spacer(),
                    Text(
                      '$syncMs ms',
                      style: TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w800,
                        color: palette.primaryLight,
                      ),
                    ),
                  ],
                ),
                Slider(
                  value: syncMs.toDouble().clamp(-500, 2000),
                  min: -500,
                  max: 2000,
                  divisions: 100,
                  onChanged: (v) =>
                      setSheet(() => syncMs = (v / 25).round() * 25),
                  onChangeEnd: (_) => apply(),
                ),
                Wrap(
                  spacing: 6,
                  children: [
                    for (final preset in const [-100, 0, 100, 250, 500])
                      ActionChip(
                        visualDensity: VisualDensity.compact,
                        label: Text(
                          '${preset}ms',
                          style: const TextStyle(fontSize: 11),
                        ),
                        onPressed: () {
                          setSheet(() => syncMs = preset);
                          unawaited(apply());
                        },
                      ),
                  ],
                ),
                const SizedBox(height: 12),
                Row(
                  children: [
                    Text(
                      'Balance L / R',
                      style: TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w700,
                        color: palette.text,
                      ),
                    ),
                    const Spacer(),
                    Text(
                      balLabel,
                      style: TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w700,
                        color: palette.primaryLight,
                      ),
                    ),
                  ],
                ),
                Slider(
                  value: balance,
                  min: 0.0,
                  max: 1.0,
                  onChanged: (v) => setSheet(() => balance = v),
                  onChangeEnd: (_) => apply(),
                ),
                const SizedBox(height: 10),
                Row(
                  children: [
                    Expanded(
                      child: OutlinedButton.icon(
                        onPressed: () async {
                          Navigator.pop(ctx);
                          await showSourceFiltersSheet(
                            context: context,
                            bridge: bridge,
                            palette: palette,
                            sourceName: channel.name,
                            audioOnly: true,
                          );
                        },
                        icon: Icon(
                          Icons.auto_fix_high_rounded,
                          size: 17,
                          color: palette.primaryLight,
                        ),
                        label: const Text('Filtros de audio'),
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: FilledButton(
                        onPressed: () => Navigator.pop(ctx),
                        child: const Text('Listo'),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        );
      },
    ),
  );
}

// ============================================================================
// 6. LIVE OBS BROADCAST STATS SHEET
// ============================================================================
Future<void> showStatsSheet({
  required BuildContext context,
  required ObsThemePalette palette,
  required ObsStudioState Function() stateProvider,
}) async {
  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) =>
        _LiveStatsSheetBody(palette: palette, stateProvider: stateProvider),
  );
}

class _LiveStatsSheetBody extends StatefulWidget {
  final ObsThemePalette palette;
  final ObsStudioState Function() stateProvider;
  const _LiveStatsSheetBody({
    required this.palette,
    required this.stateProvider,
  });

  @override
  State<_LiveStatsSheetBody> createState() => _LiveStatsSheetBodyState();
}

class _LiveStatsSheetBodyState extends State<_LiveStatsSheetBody> {
  Timer? _t;

  @override
  void initState() {
    super.initState();
    _t = Timer.periodic(const Duration(milliseconds: 500), (_) {
      if (mounted) setState(() {});
    });
  }

  @override
  void dispose() {
    _t?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final s = widget.stateProvider();
    final p = widget.palette;
    final dropPct = s.totalStreamFrames > 0
        ? (s.droppedFrames * 100.0 / s.totalStreamFrames)
        : 0.0;
    final lagPct = s.totalRenderedFrames > 0
        ? (s.laggedFrames * 100.0 / s.totalRenderedFrames)
        : 0.0;
    final skipPct = s.totalEncodedFrames > 0
        ? (s.skippedFrames * 100.0 / s.totalEncodedFrames)
        : 0.0;
    final Color netHealth = dropPct >= 5.0
        ? p.liveRed
        : (dropPct >= 1.0 ? p.recAmber : const Color(0xFF22C55E));

    Widget statRow(String label, String value, {Color? valueColor}) {
      return Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Row(
          children: [
            Expanded(
              child: Text(
                label,
                style: TextStyle(fontSize: 12.5, color: p.textMuted),
              ),
            ),
            Text(
              value,
              style: TextStyle(
                fontSize: 12.5,
                fontWeight: FontWeight.w800,
                color: valueColor ?? p.text,
              ),
            ),
          ],
        ),
      );
    }

    return _proSheetFrame(
      context,
      maxFraction: 0.82,
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(16, 12, 16, 16),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.analytics_rounded, color: p.primaryLight, size: 20),
                const SizedBox(width: 8),
                Text(
                  'Estadísticas de OBS Studio',
                  style: TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.w800,
                    color: p.text,
                  ),
                ),
                const Spacer(),
                Container(
                  width: 10,
                  height: 10,
                  decoration: BoxDecoration(
                    color: netHealth,
                    shape: BoxShape.circle,
                  ),
                ),
                const SizedBox(width: 6),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  onPressed: () => Navigator.pop(context),
                  icon: Icon(Icons.close_rounded, color: p.textMuted),
                ),
              ],
            ),
            const Divider(height: 12),
            statRow('FPS actuales', '${s.fps.toStringAsFixed(1)} FPS'),
            statRow(
              'Tiempo medio de render',
              '${s.renderMs.toStringAsFixed(2)} ms',
            ),
            statRow('Lienzo base', '${s.baseW} × ${s.baseH}'),
            statRow('Colección activa', s.sceneCollection),
            const Divider(height: 14),
            statRow(
              'Emisión en vivo',
              s.streaming
                  ? 'EN VIVO · ${formatDurationHms(s.streamSec)}'
                  : 'Inactiva',
              valueColor: s.streaming ? p.liveRed : p.textMuted,
            ),
            statRow(
              'Bitrate real de subida',
              s.streaming
                  ? '${s.streamBitrateKbps.toStringAsFixed(0)} kbps'
                  : '0 kbps',
              valueColor: s.streaming ? p.primaryLight : p.textMuted,
            ),
            statRow(
              'Fotogramas perdidos (Red)',
              '${s.droppedFrames} / ${s.totalStreamFrames} (${dropPct.toStringAsFixed(1)}%)',
              valueColor: netHealth,
            ),
            statRow(
              'Fotogramas retrasados (Render)',
              '${s.laggedFrames} / ${s.totalRenderedFrames} (${lagPct.toStringAsFixed(1)}%)',
            ),
            statRow(
              'Fotogramas omitidos (Codif.)',
              '${s.skippedFrames} / ${s.totalEncodedFrames} (${skipPct.toStringAsFixed(1)}%)',
            ),
            const Divider(height: 14),
            statRow(
              'Grabación',
              s.recording ? 'REC · ${formatDurationHms(s.recSec)}' : 'Inactiva',
              valueColor: s.recording ? p.recAmber : p.textMuted,
            ),
            statRow(
              'Búfer de Repetición (30s)',
              s.replayActive ? 'ACTIVO' : 'Inactivo',
              valueColor: s.replayActive
                  ? const Color(0xFF22C55E)
                  : p.textMuted,
            ),
            if (s.tempC > 0 || s.ramMb > 0 || s.battery >= 0) ...[
              const Divider(height: 14),
              statRow(
                'Dispositivo',
                '${s.tempC > 0 ? "${s.tempC.toStringAsFixed(1)}°C · " : ""}'
                    '${s.battery >= 0 ? "Bat ${s.battery}% · " : ""}'
                    '${s.ramMb > 0 ? "${s.ramMb} MB RAM" : ""}',
              ),
            ],
          ],
        ),
      ),
    );
  }
}

// ============================================================================
// 7. SCENE COLLECTIONS SWITCHER & CREATOR SHEET
// ============================================================================
Future<void> showCollectionsSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required Future<void> Function() onSwitched,
  required SnackCallback onSnack,
}) async {
  var data = await bridge.getCollections();
  if (!context.mounted) return;

  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setSheet) {
        return _proSheetFrame(
          ctx,
          maxFraction: 0.72,
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(14, 12, 14, 14),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(
                      Icons.folder_special_rounded,
                      color: palette.primaryLight,
                      size: 20,
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        'Colecciones de escenas',
                        style: TextStyle(
                          fontSize: 15,
                          fontWeight: FontWeight.w800,
                          color: palette.text,
                        ),
                      ),
                    ),
                    OutlinedButton.icon(
                      style: OutlinedButton.styleFrom(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 8,
                          vertical: 4,
                        ),
                        minimumSize: const Size(0, 30),
                      ),
                      onPressed: () async {
                        final created = await showDialog<String>(
                          context: ctx,
                          builder: (_) => const _NewCollectionDialog(),
                        );
                        if (created != null && created.isNotEmpty) {
                          final res = await bridge.sceneSourceAction({
                            'action': 'create_collection',
                            'name': created,
                          });
                          if (res['ok'] == true) {
                            await onSwitched();
                            if (ctx.mounted) Navigator.pop(ctx);
                            onSnack('Colección "$created" creada');
                          } else {
                            onSnack(
                              (res['error'] as String?) ?? 'No se pudo crear',
                              isError: true,
                            );
                          }
                        }
                      },
                      icon: const Icon(Icons.add_rounded, size: 15),
                      label: const Text(
                        'Nueva',
                        style: TextStyle(fontSize: 11.5),
                      ),
                    ),
                    IconButton(
                      visualDensity: VisualDensity.compact,
                      onPressed: () => Navigator.pop(ctx),
                      icon: Icon(Icons.close_rounded, color: palette.textMuted),
                    ),
                  ],
                ),
                const Divider(height: 12),
                for (final col in data.collections)
                  Container(
                    margin: const EdgeInsets.only(bottom: 6),
                    decoration: BoxDecoration(
                      color: col == data.current
                          ? palette.primary.withValues(alpha: 0.25)
                          : palette.bgButton,
                      borderRadius: BorderRadius.circular(4),
                      border: Border.all(
                        color: col == data.current
                            ? palette.primaryLight
                            : palette.borderStrong,
                      ),
                    ),
                    child: ListTile(
                      dense: true,
                      leading: Icon(
                        col == data.current
                            ? Icons.check_circle_rounded
                            : Icons.video_library_rounded,
                        size: 18,
                        color: col == data.current
                            ? palette.primaryLight
                            : palette.textMuted,
                      ),
                      title: Text(
                        col,
                        style: TextStyle(
                          fontSize: 13,
                          fontWeight: FontWeight.w700,
                          color: palette.text,
                        ),
                      ),
                      trailing: IconButton(
                        visualDensity: VisualDensity.compact,
                        tooltip: 'Renombrar colección',
                        icon: Icon(
                          Icons.drive_file_rename_outline_rounded,
                          size: 18,
                          color: palette.textMuted,
                        ),
                        onPressed: () async {
                          final renamed = await showDialog<String>(
                            context: ctx,
                            builder: (_) => _CollectionNameDialog(
                              title: 'Renombrar colección',
                              initialName: col,
                              actionLabel: 'Guardar',
                            ),
                          );
                          if (renamed == null || renamed.trim().isEmpty) return;
                          final res = await bridge.sceneSourceAction({
                            'action': 'rename_collection',
                            'oldName': col,
                            'name': renamed.trim(),
                          });
                          if (res['ok'] == true) {
                            data = await bridge.getCollections();
                            await onSwitched();
                            if (ctx.mounted) setSheet(() {});
                            onSnack('Colección renombrada a "$renamed"');
                          } else {
                            onSnack(
                              (res['error'] as String?) ??
                                  'No se pudo renombrar la colección',
                              isError: true,
                            );
                          }
                        },
                      ),
                      onTap: col == data.current
                          ? null
                          : () async {
                              final res = await bridge.sceneSourceAction({
                                'action': 'switch_collection',
                                'name': col,
                              });
                              if (res['ok'] == true) {
                                await onSwitched();
                                if (ctx.mounted) Navigator.pop(ctx);
                                onSnack('Colección activa: $col');
                              } else {
                                onSnack(
                                  (res['error'] as String?) ??
                                      'Error al cambiar colección',
                                  isError: true,
                                );
                              }
                            },
                    ),
                  ),
              ],
            ),
          ),
        );
      },
    ),
  );
}

class _NewCollectionDialog extends StatefulWidget {
  const _NewCollectionDialog();

  @override
  State<_NewCollectionDialog> createState() => _NewCollectionDialogState();
}

class _NewCollectionDialogState extends State<_NewCollectionDialog> {
  final _ctrl = TextEditingController();

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  void _submit() => Navigator.pop(context, _ctrl.text.trim());

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      scrollable: true,
      insetPadding: const EdgeInsets.symmetric(horizontal: 20, vertical: 12),
      title: const Text(
        'Nueva colección de escenas',
        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
      ),
      content: TextField(
        controller: _ctrl,
        autofocus: true,
        textInputAction: TextInputAction.done,
        onSubmitted: (_) => _submit(),
        decoration: const InputDecoration(
          labelText: 'Nombre (ej. Iglesia, Gaming, Podcast)',
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('Cancelar'),
        ),
        FilledButton(onPressed: _submit, child: const Text('Crear')),
      ],
    );
  }
}

class _CollectionNameDialog extends StatefulWidget {
  final String title;
  final String initialName;
  final String actionLabel;

  const _CollectionNameDialog({
    required this.title,
    required this.initialName,
    required this.actionLabel,
  });

  @override
  State<_CollectionNameDialog> createState() => _CollectionNameDialogState();
}

class _CollectionNameDialogState extends State<_CollectionNameDialog> {
  late final TextEditingController _ctrl = TextEditingController(
    text: widget.initialName,
  );

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  void _submit() {
    final name = _ctrl.text.trim();
    if (name.isNotEmpty) Navigator.pop(context, name);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      scrollable: true,
      insetPadding: const EdgeInsets.symmetric(horizontal: 20, vertical: 12),
      title: Text(
        widget.title,
        style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
      ),
      content: TextField(
        controller: _ctrl,
        autofocus: true,
        textInputAction: TextInputAction.done,
        onSubmitted: (_) => _submit(),
        decoration: const InputDecoration(labelText: 'Nombre de la colección'),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('Cancelar'),
        ),
        FilledButton(onPressed: _submit, child: Text(widget.actionLabel)),
      ],
    );
  }
}
