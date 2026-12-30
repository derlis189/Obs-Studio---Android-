// SPDX-License-Identifier: GPL-2.0-or-later

import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';

import '../theme/obs_theme.dart';

import 'studio_sheets.dart';
import 'text_prompt_dialog.dart';
import 'touch_crop_editor.dart';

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
    return SizedBox(
      height: height,
      width: double.infinity,
      child: CustomPaint(
        painter: _ObsVuMeterPainter(level: level, muted: muted),
      ),
    );
  }
}

class _ObsVuMeterPainter extends CustomPainter {
  final ObsAudioLevel level;

  final bool muted;

  const _ObsVuMeterPainter({required this.level, required this.muted});

  static final Paint _bgPaint = Paint()..color = const Color(0xFF0E1117);
  static final Paint _tickPaint = Paint()
    ..color = Colors.white.withValues(alpha: 0.16)
    ..strokeWidth = 1;
  static final Paint _barPaint = Paint();

  static double _norm(double db) => ((db + 60.0) / 60.0).clamp(0.0, 1.0);

  @override
  void paint(Canvas canvas, Size size) {
    canvas.drawRRect(
      RRect.fromRectAndRadius(Offset.zero & size, const Radius.circular(2)),
      _bgPaint,
    );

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
    for (final db in const [-40.0, -20.0, -9.0]) {
      final x = _norm(db) * size.width;
      canvas.drawLine(Offset(x, 0), Offset(x, size.height), _tickPaint);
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
        _barPaint.color = cGreen;
        canvas.drawRect(
          Rect.fromLTWH(rect.left, rect.top, gW, rect.height),
          _barPaint,
        );
      }
      if (magFrac > gEnd) {
        final yW = (magFrac.clamp(gEnd, yEnd) - gEnd) * w;
        _barPaint.color = cYellow;
        canvas.drawRect(
          Rect.fromLTWH(rect.left + gEnd * w, rect.top, yW, rect.height),
          _barPaint,
        );
      }
      if (magFrac > yEnd) {
        final rW = (magFrac - yEnd) * w;
        _barPaint.color = cRed;
        canvas.drawRect(
          Rect.fromLTWH(rect.left + yEnd * w, rect.top, rW, rect.height),
          _barPaint,
        );
      }
    }

    if (peakFrac > 0.01) {
      final px = (peakFrac * w).clamp(0.0, w - 2.0);
      final pColor = peakFrac > yEnd
          ? cRed
          : (peakFrac > gEnd ? cYellow : cGreen);
      _barPaint.color = pColor.withValues(alpha: 0.95);
      canvas.drawRect(
        Rect.fromLTWH(rect.left + px, rect.top, 2.0, rect.height),
        _barPaint,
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

  final Future<void> Function(int id, double zoom, bool save)? onCameraZoom;

  final Future<void> Function(int id, double normX, double normY)?
  onCameraFocus;

  final ValueChanged<double?>? onZoomBadgeChanged;

  final bool showInternalZoomBadge;

  const CanvasTransformOverlay({
    super.key,

    required this.sources,

    required this.baseW,

    required this.baseH,

    required this.selectedId,

    required this.onSelect,

    required this.onTransformDelta,

    this.onCameraZoom,

    this.onCameraFocus,

    this.onZoomBadgeChanged,

    this.showInternalZoomBadge = true,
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

  // Locked Android camera pinch-to-zoom state
  int? _zoomCameraId;
  double _zoomStart = 1.0;
  double _zoomBaseScale = 1.0;
  double _zoomLive = 1.0;
  double? _zoomBadgeValue;
  double? _pendingCameraZoom;
  bool _pendingCameraZoomSave = false;
  bool _sendingCameraZoom = false;
  Timer? _zoomBadgeTimer;

  // Tap-to-focus reticle overlay on locked Android camera
  Offset? _focusPoint;
  Timer? _focusReticleTimer;

  @override
  void dispose() {
    _zoomBadgeTimer?.cancel();
    _focusReticleTimer?.cancel();
    super.dispose();
  }

  bool get _hasLockedCamera => widget.sources.any(
    (s) => s.visible && s.locked && s.kind == 'android_camera',
  );

  ObsSourceItem? _findLockedCameraAt(Offset localPos, Size size) {
    final sel = _selected;
    if (sel != null &&
        sel.visible &&
        sel.locked &&
        sel.kind == 'android_camera') {
      return sel;
    }
    final bw = widget.baseW > 0 ? widget.baseW.toDouble() : 1920.0;
    final bh = widget.baseH > 0 ? widget.baseH.toDouble() : 1080.0;
    final cx = size.width > 0 ? (localPos.dx / size.width) * bw : 0.0;
    final cy = size.height > 0 ? (localPos.dy / size.height) * bh : 0.0;
    for (int i = widget.sources.length - 1; i >= 0; i--) {
      final s = widget.sources[i];
      if (!s.visible || !s.locked || s.kind != 'android_camera') continue;
      if (s.w <= 2 || s.h <= 2) continue;
      if (cx >= s.x && cx <= s.x + s.w && cy >= s.y && cy <= s.y + s.h) {
        return s;
      }
    }
    return null;
  }

  Future<void> _flushCameraZoom({bool save = false}) async {
    final cb = widget.onCameraZoom;
    final camId = _zoomCameraId;
    if (cb == null || camId == null) return;
    if (save) _pendingCameraZoomSave = true;
    if (_sendingCameraZoom) return;
    _sendingCameraZoom = true;
    try {
      while (true) {
        final nextZ = _pendingCameraZoom;
        final doSave = _pendingCameraZoomSave;
        _pendingCameraZoom = null;
        _pendingCameraZoomSave = false;
        if (nextZ != null) {
          await cb(camId, nextZ, doSave);
        } else if (doSave) {
          await cb(camId, _zoomLive, true);
        }
        if (_pendingCameraZoom == null && !_pendingCameraZoomSave) break;
      }
    } finally {
      _sendingCameraZoom = false;
    }
  }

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
      if (hit.locked &&
          hit.kind == 'android_camera' &&
          widget.onCameraFocus != null &&
          hit.w > 2 &&
          hit.h > 2) {
        final normX = ((cx - hit.x) / hit.w).clamp(0.02, 0.98);
        final normY = ((cy - hit.y) / hit.h).clamp(0.02, 0.98);
        _focusReticleTimer?.cancel();
        setState(() => _focusPoint = details.localPosition);
        _focusReticleTimer = Timer(const Duration(milliseconds: 1300), () {
          if (mounted) setState(() => _focusPoint = null);
        });
        unawaited(widget.onCameraFocus!(hit.id, normX, normY));
      }
      widget.onSelect(hit.id);
    } else {
      widget.onSelect(null);
    }
  }

  bool _pendingSave = false;
  Future<void>? _drainFuture;

  Future<void> _flushDelta({bool save = false}) async {
    final sel = _selected;

    if (sel == null || sel.locked) return;

    if (save) _pendingSave = true;

    if (_sending) {
      if (save && _drainFuture != null) {
        await _drainFuture;
      }
      return;
    }

    _sending = true;
    final completer = Completer<void>();
    _drainFuture = completer.future;

    try {
      while (true) {
        final dx = _pendingDx;
        final dy = _pendingDy;
        final sf = _pendingScale;
        final doSave = _pendingSave;

        _pendingDx = 0;
        _pendingDy = 0;
        _pendingScale = 1.0;
        _pendingSave = false;

        final hasDelta =
            dx.abs() >= 0.2 || dy.abs() >= 0.2 || (sf - 1.0).abs() >= 0.002;
        if (hasDelta || doSave) {
          await widget.onTransformDelta(sel.id, dx, dy, sf, doSave);
        }

        final more =
            _pendingDx.abs() >= 0.2 ||
            _pendingDy.abs() >= 0.2 ||
            (_pendingScale - 1.0).abs() >= 0.002 ||
            _pendingSave;
        if (!more) break;
      }
    } finally {
      _sending = false;
      _drainFuture = null;
      completer.complete();
    }
  }

  @override
  Widget build(BuildContext context) {
    final sel = _selected;
    final canTransform = sel != null && !sel.locked;
    final canCameraZoom = widget.onCameraZoom != null && _hasLockedCamera;
    final handleScale = canTransform || canCameraZoom;

    return LayoutBuilder(
      builder: (ctx, box) {
        final size = box.biggest;
        return Stack(
          fit: StackFit.expand,
          children: [
            GestureDetector(
              behavior: HitTestBehavior.translucent,
              onTapUp: (d) => _handleTap(d, size),
              onScaleStart: !handleScale
                  ? null
                  : (d) {
                      _zoomCameraId = null;
                      if (canTransform) {
                        _lastFocal = d.localFocalPoint;
                        _lastScale = 1.0;
                        _liveDx = 0;
                        _liveDy = 0;
                        _liveScale = 1.0;
                      } else if (canCameraZoom && d.pointerCount >= 2) {
                        final cam = _findLockedCameraAt(d.localFocalPoint, size);
                        if (cam != null) {
                          _zoomBadgeTimer?.cancel();
                          _zoomCameraId = cam.id;
                          _zoomStart = cam.cameraZoom.clamp(0.6, 10.0);
                          _zoomBaseScale = 1.0;
                          _zoomLive = _zoomStart;
                          if (widget.showInternalZoomBadge) {
                            setState(() => _zoomBadgeValue = _zoomLive);
                          }
                          widget.onZoomBadgeChanged?.call(_zoomLive);
                        }
                      }
                    },
              onScaleUpdate: !handleScale
                  ? null
                  : (d) {
                      if (canTransform) {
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
                        return;
                      }
                      if (canCameraZoom && d.pointerCount >= 2) {
                        if (_zoomCameraId == null) {
                          final cam = _findLockedCameraAt(
                            d.localFocalPoint,
                            size,
                          );
                          if (cam == null) return;
                          _zoomBadgeTimer?.cancel();
                          _zoomCameraId = cam.id;
                          _zoomStart = cam.cameraZoom.clamp(0.6, 10.0);
                          _zoomBaseScale = d.scale > 0.01 ? d.scale : 1.0;
                          _zoomLive = _zoomStart;
                        }
                        final ratio = d.scale / (_zoomBaseScale > 0.01 ? _zoomBaseScale : 1.0);
                        final rawZoom = (_zoomStart * ratio).clamp(0.6, 10.0);
                        final nextZoom = (rawZoom * 50.0).round() / 50.0;
                        if ((nextZoom - _zoomLive).abs() >= 0.02) {
                          _zoomLive = nextZoom;
                          _pendingCameraZoom = nextZoom;
                          if (widget.showInternalZoomBadge) {
                            setState(() => _zoomBadgeValue = nextZoom);
                          }
                          widget.onZoomBadgeChanged?.call(nextZoom);
                          unawaited(_flushCameraZoom(save: false));
                        }
                      }
                    },
              onScaleEnd: !handleScale
                  ? null
                  : (_) async {
                      if (_zoomCameraId != null) {
                        await _flushCameraZoom(save: true);
                        _zoomCameraId = null;
                        _zoomBadgeTimer?.cancel();
                        _zoomBadgeTimer = Timer(
                          const Duration(milliseconds: 650),
                          () {
                            if (mounted && _zoomCameraId == null) {
                              if (widget.showInternalZoomBadge) {
                                setState(() => _zoomBadgeValue = null);
                              }
                              widget.onZoomBadgeChanged?.call(null);
                            }
                          },
                        );
                        return;
                      }
                      if (!canTransform) return;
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
            ),
            if (_focusPoint != null)
              Positioned(
                left: (_focusPoint!.dx - 26).clamp(0.0, math.max(0.0, size.width - 52)),
                top: (_focusPoint!.dy - 26).clamp(0.0, math.max(0.0, size.height - 52)),
                child: IgnorePointer(
                  child: Container(
                    key: const ValueKey('camera-focus-reticle'),
                    width: 52,
                    height: 52,
                    decoration: BoxDecoration(
                      borderRadius: BorderRadius.circular(10),
                      border: Border.all(
                        color: const Color(0xFFFACC15),
                        width: 2.0,
                      ),
                      boxShadow: const [
                        BoxShadow(color: Color(0x66000000), blurRadius: 6),
                      ],
                    ),
                    child: Center(
                      child: Container(
                        width: 6,
                        height: 6,
                        decoration: const BoxDecoration(
                          color: Color(0xFFFACC15),
                          shape: BoxShape.circle,
                        ),
                      ),
                    ),
                  ),
                ),
              ),
            if (widget.showInternalZoomBadge && _zoomBadgeValue != null)
              Positioned(
                top: 40,
                left: 0,
                right: 0,
                child: IgnorePointer(
                  child: Center(
                    child: Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 4,
                      ),
                      decoration: BoxDecoration(
                        color: const Color(0xD20F172A),
                        borderRadius: BorderRadius.circular(12),
                        border: Border.all(
                          color: const Color(0xCCF59E0B),
                          width: 1,
                        ),
                      ),
                      child: Text(
                        tr('Zoom {zoom}x', {
                          'zoom': _zoomBadgeValue!.toStringAsFixed(1),
                        }),
                        style: const TextStyle(
                          color: Color(0xFFF8FAFC),
                          fontSize: 13,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                  ),
                ),
              ),
          ],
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
  final VoidCallback? onUndo;
  final VoidCallback? onRedo;

  const CanvasTransformToolbar({
    super.key,

    required this.source,

    required this.palette,

    required this.onToggleLock,

    required this.onPreset,

    required this.onFineTune,

    required this.onClose,
    this.onUndo,
    this.onRedo,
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
          TextButton.icon(
            onPressed: onFineTune,
            icon: const Icon(Icons.crop_rounded, size: 18),
            label: Text(tr('Recortar')),
          ),
          Expanded(
            child: SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Row(
                children: [
                  _toolBtn(
                    icon: Icons.undo_rounded,
                    tip: tr('Deshacer edición'),
                    onTap: onUndo,
                  ),
                  _toolBtn(
                    icon: Icons.redo_rounded,
                    tip: tr('Rehacer edición'),
                    onTap: onRedo,
                  ),
                  _toolBtn(
                    icon: source.locked
                        ? Icons.lock_open_rounded
                        : Icons.lock_outline_rounded,
                    tip: source.locked ? tr('Desbloquear') : tr('Bloquear'),
                    onTap: onToggleLock,
                  ),
                  _toolBtn(
                    icon: Icons.fit_screen_rounded,
                    tip: tr('Ajustar'),
                    onTap: () => onPreset('fit'),
                  ),
                  _toolBtn(
                    icon: Icons.filter_center_focus_rounded,
                    tip: tr('Centrar'),
                    onTap: () => onPreset('center'),
                  ),
                  _toolBtn(
                    icon: Icons.aspect_ratio_rounded,
                    tip: tr('Estirar'),
                    onTap: () => onPreset('stretch'),
                  ),
                  _toolBtn(
                    icon: Icons.flip_rounded,
                    tip: tr('Espejo H'),
                    onTap: () => onPreset('flip_h'),
                  ),
                  _toolBtn(
                    icon: Icons.flip_camera_android_rounded,
                    tip: tr('Espejo V'),
                    onTap: () => onPreset('flip_v'),
                  ),
                  _toolBtn(
                    icon: Icons.rotate_right_rounded,
                    tip: tr('Rotar 90°'),
                    onTap: () => onPreset('rot90'),
                  ),
                  _toolBtn(
                    icon: Icons.crop_rounded,
                    tip: tr('Recortar con los dedos'),
                    onTap: onFineTune,
                  ),
                  _toolBtn(
                    icon: Icons.restart_alt_rounded,
                    tip: tr('Restablecer'),
                    onTap: () => onPreset('reset'),
                  ),
                ],
              ),
            ),
          ),
          IconButton(
            padding: EdgeInsets.zero,
            constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
            tooltip: tr('Deseleccionar'),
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

    required VoidCallback? onTap,
  }) {
    return Tooltip(
      message: tip,
      child: Semantics(
        button: true,
        enabled: onTap != null,
        child: InkWell(
          borderRadius: BorderRadius.circular(4),
          onTap: onTap,
          child: Container(
            margin: const EdgeInsets.symmetric(horizontal: 2),
            constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
            alignment: Alignment.center,
            padding: const EdgeInsets.all(8),
            decoration: BoxDecoration(
              color: palette.bgButton,
              borderRadius: BorderRadius.circular(4),
              border: Border.all(color: palette.borderStrong),
            ),
            child: Icon(
              icon,
              size: 18,
              color: onTap != null
                  ? palette.text
                  : palette.textMuted.withValues(alpha: 0.55),
            ),
          ),
        ),
      ),
    );
  }
}

// ============================================================================

// 4. FINE-TUNE TRANSFORM & CROP SHEET

// ============================================================================

Future<void> showTransformEditorSheet({
  required BuildContext context, required ObsBridge bridge,
  required ObsThemePalette palette, required ObsSourceItem source,
  required String scene, required Future<void> Function() onUpdated,
  Widget? preview,
}) => showTouchCropEditor(context: context, bridge: bridge, palette: palette,
  source: source, scene: scene, onUpdated: onUpdated, preview: preview);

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
            'audioMixers': audioMixers,
          });
          await onUpdated();
        }

        final balLabel = (balance - 0.5).abs() < 0.03
            ? tr('Centro')
            : (balance < 0.5
                  ? tr('Izq {pct}%', {'pct': ((0.5 - balance) * 200).round()})
                  : tr('Der {pct}%', {'pct': ((balance - 0.5) * 200).round()}));
        return keyboardSafeSheetFrame(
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
                        tr('Audio avanzado · {name}', {'name': channel.name}),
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
                  tr('Monitoreo de audio'),
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w700,
                    color: palette.textMuted,
                  ),
                ),
                const SizedBox(height: 6),
                Text(
                  tr('La monitorización de audio no está disponible en Android.'),
                ),
                const SizedBox(height: 14),
                Text(
                  tr('Asignar a pistas de audio'),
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
                          tr('Pista {n}', {'n': i + 1}),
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
                  tr(
                    'La emisión directa usa la Pista 1. Las pistas seleccionadas para grabar se configuran en Ajustes > Salida.',
                  ),
                  style: TextStyle(fontSize: 10.5, color: palette.textMuted),
                ),
                const SizedBox(height: 14),
                Row(
                  children: [
                    Text(
                      tr('Retraso de sincronización (Sync Offset)'),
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
                      tr('Balance L / R'),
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
                        label: Text(tr('Filtros de audio')),
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: FilledButton(
                        onPressed: () => Navigator.pop(ctx),
                        child: Text(tr('Listo')),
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

  ObsBridge? bridge,

  SnackCallback? onSnack,
}) async {
  await showModalBottomSheet<void>(
    context: context,

    isScrollControlled: true,

    backgroundColor: palette.bgBase,

    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),

    builder: (ctx) => _LiveStatsSheetBody(
      palette: palette,
      stateProvider: stateProvider,
      bridge: bridge,
      onSnack: onSnack,
    ),
  );
}

class _LiveStatsSheetBody extends StatefulWidget {
  final ObsThemePalette palette;

  final ObsStudioState Function() stateProvider;

  final ObsBridge? bridge;

  final SnackCallback? onSnack;

  const _LiveStatsSheetBody({
    required this.palette,

    required this.stateProvider,

    this.bridge,

    this.onSnack,
  });

  @override
  State<_LiveStatsSheetBody> createState() => _LiveStatsSheetBodyState();
}

class _LiveStatsSheetBodyState extends State<_LiveStatsSheetBody>
    with WidgetsBindingObserver {
  Timer? _t;
  bool _sharingLog = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _startTimer();
  }

  final List<double> _bitrateHistory = <double>[];

  void _recordBitrateSample() {
    final s = widget.stateProvider();
    if (!s.streaming) return;
    _bitrateHistory.add(s.streamBitrateKbps.clamp(0.0, 50000.0));
    if (_bitrateHistory.length > 30) {
      _bitrateHistory.removeAt(0);
    }
  }

  void _startTimer() {
    _recordBitrateSample();
    _t?.cancel();
    _t = Timer.periodic(const Duration(seconds: 1), (_) {
      if (!mounted) return;
      _recordBitrateSample();
      setState(() {});
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _startTimer();
    } else if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.inactive) {
      _t?.cancel();
      _t = null;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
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

    return keyboardSafeSheetFrame(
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
                  tr('Estadísticas de OBS Studio'),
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
            statRow(tr('FPS actuales'), '${s.fps.toStringAsFixed(1)} FPS'),
            statRow(
              tr('Tiempo medio de render'),
              '${s.renderMs.toStringAsFixed(2)} ms',
            ),
            statRow(tr('Lienzo base'), '${s.baseW} × ${s.baseH}'),
            statRow(tr('Colección activa'), s.sceneCollection),
            const Divider(height: 14),
            statRow(
              tr('Emisión en vivo'),
              s.streaming
                  ? tr('EN VIVO · {time}', {
                      'time': formatDurationHms(s.streamSec),
                    })
                  : tr('Inactiva'),
              valueColor: s.streaming ? p.liveRed : p.textMuted,
            ),
            statRow(
              tr('Bitrate real de subida'),
              s.streaming
                  ? '${s.streamBitrateKbps.toStringAsFixed(0)} kbps'
                  : '0 kbps',
              valueColor: s.streaming ? p.primaryLight : p.textMuted,
            ),
            if (s.streaming || _bitrateHistory.isNotEmpty) ...[
              const SizedBox(height: 6),
              _BitrateSparklineCard(
                samples: _bitrateHistory,
                targetKbps: s.adaptiveBitrateKbps,
                congestion: s.streamCongestion,
                healthLevel: s.streamHealth,
                palette: p,
              ),
              const SizedBox(height: 6),
            ],
            statRow(
              tr('Fotogramas perdidos (Red)'),
              '${s.droppedFrames} / ${s.totalStreamFrames} (${dropPct.toStringAsFixed(1)}%)',
              valueColor: netHealth,
            ),
            statRow(
              tr('Fotogramas retrasados (Render)'),
              '${s.laggedFrames} / ${s.totalRenderedFrames} (${lagPct.toStringAsFixed(1)}%)',
            ),
            statRow(
              tr('Fotogramas omitidos (Codif.)'),
              '${s.skippedFrames} / ${s.totalEncodedFrames} (${skipPct.toStringAsFixed(1)}%)',
            ),
            const Divider(height: 14),
            statRow(
              tr('Grabación'),
              s.recording
                  ? (s.recordingPaused
                        ? tr('PAUSADA · {time}', {
                            'time': formatDurationHms(s.recSec),
                          })
                        : tr('REC · {time}', {
                            'time': formatDurationHms(s.recSec),
                          }))
                  : tr('Inactiva'),
              valueColor: s.recording
                  ? (s.recordingPaused ? p.recAmber : p.liveRed)
                  : p.textMuted,
            ),
            statRow(
              tr('Búfer de Repetición (30s)'),
              s.replayActive ? tr('ACTIVO') : tr('Inactivo'),
              valueColor: s.replayActive
                  ? const Color(0xFF22C55E)
                  : p.textMuted,
            ),
            if (s.ramMb > 0 || s.systemRamTotalMb > 0) ...[
              const Divider(height: 14),
              Row(
                children: [
                  Icon(Icons.memory_rounded, size: 16, color: p.primaryLight),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(
                      tr('RAM usada del sistema'),
                      style: TextStyle(fontSize: 12.5, color: p.textMuted),
                    ),
                  ),
                  Text(
                    s.systemRamTotalMb > 0
                        ? '${(100 * s.systemRamUsedMb / s.systemRamTotalMb).round()}% · ${s.systemRamUsedMb}/${s.systemRamTotalMb} MB'
                        : tr('Sin dato'),
                    style: TextStyle(
                      fontSize: 12.5,
                      fontWeight: FontWeight.w800,
                      color: s.lowMemory ? p.liveRed : p.text,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 6),
              ClipRRect(
                borderRadius: BorderRadius.circular(4),
                child: LinearProgressIndicator(
                  minHeight: 7,
                  value: s.systemRamTotalMb > 0
                      ? (s.systemRamUsedMb / s.systemRamTotalMb)
                          .clamp(0.0, 1.0)
                          .toDouble()
                      : null,
                  backgroundColor: p.border,
                  valueColor: AlwaysStoppedAnimation<Color>(
                    s.lowMemory ? p.liveRed : p.primaryLight,
                  ),
                ),
              ),
              const SizedBox(height: 5),
              statRow(
                tr('OBS · memoria PSS del proceso'),
                '${s.ramMb} MB',
                valueColor: s.lowMemory ? p.liveRed : p.text,
              ),
              statRow(
                tr('Heap Java · RAM libre del sistema'),
                '${s.javaHeapUsedMb}/${s.javaHeapMaxMb} MB · ${s.systemRamAvailableMb} MB',
                valueColor: s.lowMemory ? p.liveRed : p.textMuted,
              ),
            ],
            if (s.tempC > 0 || s.battery >= 0) ...[
              const Divider(height: 14),
              Builder(
                builder: (_) {
                  final tempPart = s.tempC > 0
                      ? '${s.tempC.toStringAsFixed(1)}°C · '
                      : '';
                  final batPart = s.battery >= 0
                      ? tr('Bat {pct}%', {'pct': s.battery})
                      : '';
                  return statRow(tr('Dispositivo'), '$tempPart$batPart');
                },
              ),
            ],
            if (widget.bridge != null) ...[
              const Divider(height: 16),
              Text(
                tr(
                  'Incluye errores, cámaras, consumo, RAM, térmica y logcat sin claves privadas.',
                ),
                style: TextStyle(fontSize: 11.5, color: p.textMuted),
              ),
              const SizedBox(height: 8),
              SizedBox(
                width: double.infinity,
                child: FilledButton.tonalIcon(
                  key: const ValueKey('stats-share-diag-log-btn'),
                  onPressed: _sharingLog
                      ? null
                      : () async {
                          setState(() => _sharingLog = true);
                          final res = await widget.bridge!.shareDiagnosticLog();
                          if (!mounted) return;
                          setState(() => _sharingLog = false);
                          widget.onSnack?.call(res.message, isError: !res.ok);
                        },
                  icon: Icon(
                    _sharingLog ? Icons.hourglass_top_rounded : Icons.share_rounded,
                    size: 18,
                  ),
                  label: Text(
                    _sharingLog
                        ? tr('Generando log...')
                        : tr('Compartir log de diagnóstico'),
                  ),
                ),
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
  var creating = false;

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
        return keyboardSafeSheetFrame(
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
                        tr('Colecciones de escenas'),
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
                      onPressed: creating ? null : () async {
                        final empty = (
                          id: '',
                          name: tr('Colección vacía'),
                          description: '',
                        );
                        final chosen = data.templates.isEmpty
                            ? empty
                            : await showDialog<ObsSceneTemplate>(
                                context: ctx,
                                builder: (dialog) => SimpleDialog(
                                  title: Text(tr('Elegir plantilla')),
                                  children: [
                                    for (final option in [empty, ...data.templates])
                                      SimpleDialogOption(
                                        onPressed: () => Navigator.pop(dialog, option),
                                        child: Column(
                                          crossAxisAlignment: CrossAxisAlignment.start,
                                          children: [
                                            Text(
                                              trDynamic(option.name),
                                              style: const TextStyle(fontWeight: FontWeight.w600),
                                            ),
                                            if (option.description.isNotEmpty)
                                              Text(
                                                trDynamic(option.description),
                                                style: Theme.of(dialog).textTheme.bodySmall,
                                              ),
                                          ],
                                        ),
                                      ),
                                  ],
                                ),
                              );
                        if (!ctx.mounted || chosen == null) return;
                        final input = await showDialog<String>(
                          context: ctx,
                          builder: (_) => ObsTextPromptDialog(
                            title: tr('Nueva colección de escenas'),
                            labelText: tr('Nombre de la colección'),
                            initialValue: chosen.id.isEmpty ? '' : chosen.name,
                            confirmLabel: tr('Crear'),
                          ),
                        );
                        final created = input?.trim() ?? '';
                        if (!ctx.mounted || created.isEmpty) return;
                        setSheet(() => creating = true);
                        final res = await bridge.sceneSourceAction({
                          'action': 'create_collection',
                          'name': created,
                          'template': chosen.id,
                        });
                        if (res['ok'] == true) {
                          await onSwitched();
                          if (ctx.mounted) Navigator.pop(ctx);
                          onSnack(
                            tr('Colección "{name}" creada', {'name': created}),
                          );
                        } else {
                          if (ctx.mounted) setSheet(() => creating = false);
                          final err = res['error'] as String?;
                          onSnack(
                            err != null
                                ? trDynamic(err)
                                : tr('No se pudo crear'),
                            isError: true,
                          );
                        }
                      },
                      icon: const Icon(Icons.add_rounded, size: 15),
                      label: Text(
                        tr('Nueva'),
                        style: const TextStyle(fontSize: 11.5),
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
                      color: col.id == data.current
                          ? palette.primary.withValues(alpha: 0.25)
                          : palette.bgButton,
                      borderRadius: BorderRadius.circular(4),
                      border: Border.all(
                        color: col.id == data.current
                            ? palette.primaryLight
                            : palette.borderStrong,
                      ),
                    ),
                    child: ListTile(
                      dense: true,
                      leading: Icon(
                        col.id == data.current
                            ? Icons.check_circle_rounded
                            : Icons.video_library_rounded,
                        size: 18,
                        color: col.id == data.current
                            ? palette.primaryLight
                            : palette.textMuted,
                      ),
                      title: Text(
                        col.name,
                        style: TextStyle(
                          fontSize: 13,
                          fontWeight: FontWeight.w700,
                          color: palette.text,
                        ),
                      ),
                      trailing: IconButton(
                        visualDensity: VisualDensity.compact,
                        tooltip: tr('Renombrar colección'),
                        icon: Icon(
                          Icons.drive_file_rename_outline_rounded,
                          size: 18,
                          color: palette.textMuted,
                        ),
                        onPressed: () async {
                          final renamed = await showDialog<String>(
                            context: ctx,
                            builder: (_) => ObsTextPromptDialog(
                              title: tr('Renombrar colección'),
                              labelText: tr('Nombre de la colección'),
                              initialValue: col.name,
                              confirmLabel: tr('Guardar'),
                            ),
                          );
                          if (renamed == null || renamed.trim().isEmpty) return;
                          final res = await bridge.sceneSourceAction({
                            'action': 'rename_collection',
                            'oldName': col.id,
                            'name': renamed.trim(),
                          });
                          if (res['ok'] == true) {
                            data = await bridge.getCollections();
                            await onSwitched();
                            if (ctx.mounted) setSheet(() {});
                            onSnack(
                              tr('Colección renombrada a "{name}"', {
                                'name': renamed,
                              }),
                            );
                          } else {
                            final err = res['error'] as String?;
                            onSnack(
                              err != null
                                  ? trDynamic(err)
                                  : tr('No se pudo renombrar la colección'),
                              isError: true,
                            );
                          }
                        },
                      ),
                      onTap: col.id == data.current
                          ? null
                          : () async {
                              final res = await bridge.sceneSourceAction({
                                'action': 'switch_collection',
                                'name': col.id,
                              });
                              if (res['ok'] == true) {
                                await onSwitched();
                                if (ctx.mounted) Navigator.pop(ctx);
                                onSnack(
                                  tr('Colección activa: {name}', {
                                    'name': col.name,
                                  }),
                                );
                              } else {
                                final err = res['error'] as String?;
                                onSnack(
                                  err != null
                                      ? trDynamic(err)
                                      : tr('Error al cambiar colección'),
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

class _BitrateSparklineCard extends StatelessWidget {
  const _BitrateSparklineCard({
    required this.samples,
    required this.targetKbps,
    required this.congestion,
    required this.healthLevel,
    required this.palette,
  });

  final List<double> samples;
  final int targetKbps;
  final double congestion;
  final int healthLevel;
  final ObsThemePalette palette;

  @override
  Widget build(BuildContext context) {
    final Color lineColor = healthLevel >= 2
        ? palette.liveRed
        : (healthLevel == 1 ? palette.recAmber : const Color(0xFF22C55E));
    final healthLabel = healthLevel >= 2
        ? tr('Red crítica')
        : (healthLevel == 1
              ? tr('Red inestable')
              : tr('Conexión estable'));
    return Container(
      key: const ValueKey('stats-bitrate-sparkline'),
      padding: const EdgeInsets.fromLTRB(10, 8, 10, 8),
      decoration: BoxDecoration(
        color: palette.bgButton,
        borderRadius: BorderRadius.circular(8),
        border: Border.all(color: palette.borderStrong),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Text(
                tr('Bitrate en vivo (30s)'),
                style: TextStyle(
                  fontSize: 11,
                  fontWeight: FontWeight.w700,
                  color: palette.textMuted,
                ),
              ),
              const Spacer(),
              Text(
                tr('{status} · Congestión {pct}%', {
                  'status': healthLabel,
                  'pct': (congestion * 100).round(),
                }),
                style: TextStyle(
                  fontSize: 10.5,
                  fontWeight: FontWeight.w800,
                  color: lineColor,
                ),
              ),
            ],
          ),
          const SizedBox(height: 6),
          SizedBox(
            height: 46,
            child: CustomPaint(
              painter: _BitrateSparklinePainter(
                samples: samples,
                targetKbps: targetKbps.toDouble(),
                lineColor: lineColor,
                gridColor: palette.border,
              ),
            ),
          ),
          if (targetKbps > 0) ...[
            const SizedBox(height: 4),
            Text(
              tr('Objetivo AIMD: {kbps} kbps', {'kbps': targetKbps}),
              style: TextStyle(fontSize: 10, color: palette.textMuted),
            ),
          ],
        ],
      ),
    );
  }
}

class _BitrateSparklinePainter extends CustomPainter {
  const _BitrateSparklinePainter({
    required this.samples,
    required this.targetKbps,
    required this.lineColor,
    required this.gridColor,
  });

  final List<double> samples;
  final double targetKbps;
  final Color lineColor;
  final Color gridColor;

  @override
  void paint(Canvas canvas, Size size) {
    final gridPaint = Paint()
      ..color = gridColor
      ..strokeWidth = 1;
    canvas.drawLine(
      Offset(0, size.height * 0.5),
      Offset(size.width, size.height * 0.5),
      gridPaint,
    );
    canvas.drawLine(
      Offset(0, size.height - 0.5),
      Offset(size.width, size.height - 0.5),
      gridPaint,
    );

    if (samples.isEmpty) return;
    double maxVal = math.max(targetKbps * 1.2, 1000.0);
    for (final v in samples) {
      if (v > maxVal) maxVal = v * 1.15;
    }

    if (targetKbps > 0) {
      final ty =
          size.height - (targetKbps / maxVal).clamp(0.0, 1.0) * size.height;
      final targetPaint = Paint()
        ..color = Colors.white.withValues(alpha: 0.25)
        ..strokeWidth = 1;
      canvas.drawLine(Offset(0, ty), Offset(size.width, ty), targetPaint);
    }

    final path = Path();
    final fillPath = Path();
    final int count = samples.length;
    final double stepX = count > 1 ? size.width / (count - 1) : size.width;
    for (int i = 0; i < count; i++) {
      final x = count == 1 ? size.width : i * stepX;
      final y =
          size.height -
          (samples[i] / maxVal).clamp(0.0, 1.0) * (size.height - 4) -
          2;
      if (i == 0) {
        path.moveTo(x, y);
        fillPath.moveTo(x, size.height);
        fillPath.lineTo(x, y);
      } else {
        path.lineTo(x, y);
        fillPath.lineTo(x, y);
      }
    }
    fillPath.lineTo(count == 1 ? size.width : (count - 1) * stepX, size.height);
    fillPath.close();

    canvas.drawPath(fillPath, Paint()..color = lineColor.withValues(alpha: 0.16));
    canvas.drawPath(
      path,
      Paint()
        ..color = lineColor
        ..strokeWidth = 2.0
        ..style = PaintingStyle.stroke
        ..strokeCap = StrokeCap.round
        ..strokeJoin = StrokeJoin.round,
    );
  }

  @override
  bool shouldRepaint(covariant _BitrateSparklinePainter old) => true;
}
