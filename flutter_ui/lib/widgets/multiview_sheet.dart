// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/tc_theme.dart';
import 'studio_pro_widgets.dart';

/// Computes the Multiview grid dimensions matching native `attachFlutterMultiview`
/// in `obs-flutter-engine.cpp`:
/// - 1..2 scenes -> 2x1
/// - 3..4 scenes -> 2x2
/// - 5..6 scenes -> 3x2
/// - 7..9 scenes -> 3x3
({int cols, int rows}) multiviewGridDimensions(int sceneCount) {
  final n = sceneCount.clamp(1, 9);
  final cols = n <= 4 ? 2 : 3;
  final rows = n <= 2 ? 1 : (n <= 6 ? 2 : 3);
  return (cols: cols, rows: rows);
}

/// Fullscreen live GPU Multiview switcher (up to 9 simultaneous live scenes).
/// Renders all visible scenes in a single native `obs_display_t` SurfaceTexture
/// and overlays crisp AL AIRE / PREVIO tally borders and 1-tap scene switching.
class MultiviewLiveOverlay extends StatefulWidget {
  const MultiviewLiveOverlay({
    super.key,
    required this.bridge,
    required this.state,
    required this.extraActiveStreams,
    required this.onSelectScene,
    required this.onCutScene,
    required this.onTake,
    required this.onToggleStudioMode,
    required this.onClose,
  });

  final ObsBridge bridge;
  final ObsStudioState state;
  final int extraActiveStreams;
  final Future<void> Function(String scene) onSelectScene;
  final Future<void> Function(String scene) onCutScene;
  final Future<void> Function() onTake;
  final Future<void> Function() onToggleStudioMode;
  final VoidCallback onClose;

  @override
  State<MultiviewLiveOverlay> createState() => _MultiviewLiveOverlayState();
}

class _MultiviewLiveOverlayState extends State<MultiviewLiveOverlay> {
  int? _textureId;
  bool _attaching = false;
  List<String> _attachedScenes = const [];

  List<String> get _visibleScenes => widget.state.scenes.take(9).toList();

  @override
  void initState() {
    super.initState();
    unawaited(_attachIfNeeded());
  }

  @override
  void didUpdateWidget(covariant MultiviewLiveOverlay oldWidget) {
    super.didUpdateWidget(oldWidget);
    final nextScenes = _visibleScenes;
    if (!listEquals(nextScenes, _attachedScenes)) {
      unawaited(_attachIfNeeded());
    }
  }

  Future<void> _attachIfNeeded() async {
    final scenes = _visibleScenes;
    if (_attaching ||
        scenes.isEmpty ||
        !widget.state.connected ||
        widget.state.pcRemoteMode) {
      return;
    }
    _attaching = true;
    try {
      final grid = multiviewGridDimensions(scenes.length);
      final bw = widget.state.baseW > 0 ? widget.state.baseW : 1920;
      final bh = widget.state.baseH > 0 ? widget.state.baseH : 1080;
      final double gridAspect = (grid.cols * bw) / (grid.rows * bh);
      // Keep total GPU multiview surface lightweight (~1280px max edge).
      const double maxEdge = 1280.0;
      int even(double v) => ((v / 2).round() * 2).clamp(128, 1280);
      final int w;
      final int h;
      if (gridAspect >= 1.0) {
        w = even(maxEdge);
        h = even(maxEdge / gridAspect);
      } else {
        h = even(maxEdge);
        w = even(maxEdge * gridAspect);
      }
      final id = await widget.bridge.attachMultiview(
        width: w,
        height: h,
        scenes: scenes,
      );
      if (!mounted) {
        if (id != null) unawaited(widget.bridge.detachMultiview());
        return;
      }
      setState(() {
        _textureId = (id != null && id >= 0) ? id : null;
        _attachedScenes = List<String>.from(scenes);
      });
    } finally {
      _attaching = false;
    }
  }

  @override
  void dispose() {
    unawaited(widget.bridge.detachMultiview());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    final scenes = _visibleScenes;
    final grid = multiviewGridDimensions(scenes.length);
    final bw = widget.state.baseW > 0 ? widget.state.baseW.toDouble() : 1920.0;
    final bh = widget.state.baseH > 0 ? widget.state.baseH.toDouble() : 1080.0;
    final double gridAspect = (grid.cols * bw) / (grid.rows * bh);
    final totalLive =
        (widget.state.streaming ? 1 : 0) + widget.extraActiveStreams;

    return ColoredBox(
      key: const ValueKey('multiview-live-overlay'),
      color: const Color(0xFF07080B),
      child: SafeArea(
        child: Column(
          children: [
            // Header bar
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
              decoration: BoxDecoration(
                color: palette.panelBlack,
                border: Border(bottom: BorderSide(color: palette.borderGray)),
              ),
              child: Row(
                children: [
                  Icon(
                    Icons.grid_view_rounded,
                    size: 18,
                    color: palette.accent,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Row(
                      children: [
                        Flexible(
                          child: Text(
                            tr('Multiview en vivo ({cols}×{rows})', {
                              'cols': grid.cols,
                              'rows': grid.rows,
                            }),
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              fontSize: 13.5,
                              fontWeight: FontWeight.w800,
                              color: palette.textPrimary,
                            ),
                          ),
                        ),
                        if (totalLive > 0) ...[
                          const SizedBox(width: 8),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 6,
                              vertical: 2,
                            ),
                            decoration: BoxDecoration(
                              color: palette.liveRed.withValues(alpha: 0.2),
                              borderRadius: BorderRadius.circular(4),
                              border: Border.all(
                                color: palette.liveRed.withValues(alpha: 0.75),
                              ),
                            ),
                            child: Text(
                              widget.state.streamSec > 0
                                  ? tr('EN VIVO · {time}', {
                                      'time': formatDurationHms(
                                        widget.state.streamSec,
                                      ),
                                    })
                                  : tr('EN VIVO'),
                              style: TextStyle(
                                fontSize: 9.5,
                                fontWeight: FontWeight.w900,
                                color: palette.liveRed,
                              ),
                            ),
                          ),
                        ],
                        if (widget.state.recording) ...[
                          const SizedBox(width: 6),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 6,
                              vertical: 2,
                            ),
                            decoration: BoxDecoration(
                              color:
                                  (widget.state.recordingPaused
                                          ? palette.statusWarn
                                          : palette.recordRed)
                                      .withValues(alpha: 0.22),
                              borderRadius: BorderRadius.circular(4),
                            ),
                            child: Text(
                              widget.state.recordingPaused
                                  ? tr('PAUSA {time}', {
                                      'time': formatDurationHms(
                                        widget.state.recSec,
                                      ),
                                    })
                                  : tr('REC {time}', {
                                      'time': formatDurationHms(
                                        widget.state.recSec,
                                      ),
                                    }),
                              style: TextStyle(
                                fontSize: 9.5,
                                fontWeight: FontWeight.w900,
                                color: widget.state.recordingPaused
                                    ? palette.statusWarn
                                    : palette.recordRed,
                              ),
                            ),
                          ),
                        ],
                      ],
                    ),
                  ),
                  if (widget.state.studioMode) ...[
                    FilledButton.icon(
                      key: const ValueKey('multiview-take-btn'),
                      style: FilledButton.styleFrom(
                        backgroundColor: palette.accent,
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 4,
                        ),
                        minimumSize: const Size(0, 30),
                      ),
                      onPressed: widget.onTake,
                      icon: const Icon(Icons.swap_horiz_rounded, size: 15),
                      label: Text(
                        tr('TAKE'),
                        style: const TextStyle(
                          fontSize: 11,
                          fontWeight: FontWeight.w900,
                        ),
                      ),
                    ),
                    const SizedBox(width: 6),
                  ],
                  OutlinedButton(
                    key: const ValueKey('multiview-studio-toggle'),
                    style: OutlinedButton.styleFrom(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 8,
                        vertical: 4,
                      ),
                      minimumSize: const Size(0, 30),
                      side: BorderSide(
                        color: widget.state.studioMode
                            ? palette.statusReady
                            : palette.borderGray,
                      ),
                    ),
                    onPressed: widget.onToggleStudioMode,
                    child: Text(
                      widget.state.studioMode
                          ? tr('Estudio ON')
                          : tr('Estudio'),
                      style: TextStyle(
                        fontSize: 11,
                        fontWeight: FontWeight.w700,
                        color: widget.state.studioMode
                            ? palette.statusReady
                            : palette.textPrimary,
                      ),
                    ),
                  ),
                  const SizedBox(width: 6),
                  IconButton(
                    key: const ValueKey('multiview-close-btn'),
                    tooltip: tr('Cerrar Multiview'),
                    visualDensity: VisualDensity.compact,
                    onPressed: widget.onClose,
                    icon: const Icon(Icons.close_rounded),
                  ),
                ],
              ),
            ),

            // Live GPU grid + interactive tally overlay
            Expanded(
              child: scenes.isEmpty
                  ? Center(
                      child: Text(
                        tr('No hay escenas disponibles para Multiview'),
                        style: TextStyle(color: palette.textSecondary),
                      ),
                    )
                  : Padding(
                      padding: const EdgeInsets.all(8),
                      child: Center(
                        child: AspectRatio(
                          aspectRatio: gridAspect.clamp(0.4, 4.0),
                          child: LayoutBuilder(
                            builder: (context, constraints) {
                              final cellW = constraints.maxWidth / grid.cols;
                              final cellH = constraints.maxHeight / grid.rows;
                              final totalCells = grid.cols * grid.rows;
                              return Stack(
                                fit: StackFit.expand,
                                children: [
                                  if (_textureId != null)
                                    RepaintBoundary(
                                      child: Texture(
                                        textureId: _textureId!,
                                        filterQuality: FilterQuality.low,
                                      ),
                                    )
                                  else
                                    const ColoredBox(color: Color(0xFF0B0D12)),
                                  for (int i = 0; i < totalCells; i++)
                                    Positioned(
                                      left: (i % grid.cols) * cellW,
                                      top: (i ~/ grid.cols) * cellH,
                                      width: cellW,
                                      height: cellH,
                                      child: i < scenes.length
                                          ? _buildSceneCell(
                                              scenes[i],
                                              index: i,
                                              palette: palette,
                                            )
                                          : Container(
                                              margin: const EdgeInsets.all(2),
                                              decoration: BoxDecoration(
                                                border: Border.all(
                                                  color: Colors.white
                                                      .withValues(alpha: 0.06),
                                                ),
                                              ),
                                            ),
                                    ),
                                ],
                              );
                            },
                          ),
                        ),
                      ),
                    ),
            ),

            // Footer hint
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 0, 12, 6),
              child: Text(
                widget.state.studioMode
                    ? tr('1 toque: cargar en PREVIO · Doble toque: cortar directo a AL AIRE')
                    : tr('1 toque en cualquier escena para pasar AL AIRE al instante'),
                textAlign: TextAlign.center,
                style: TextStyle(fontSize: 11, color: palette.textSecondary),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildSceneCell(
    String scene, {
    required int index,
    required TcPalette palette,
  }) {
    final isProgram = scene == widget.state.activeScene;
    final isPreview =
        widget.state.studioMode && scene == widget.state.previewScene;
    final hasCustomTransition = widget.state.sceneTransitions.containsKey(
      scene,
    );
    final Color borderColor = isProgram
        ? palette.liveRed
        : (isPreview
              ? palette.statusReady
              : Colors.white.withValues(alpha: 0.22));
    final double borderWidth = isProgram || isPreview ? 2.5 : 1.0;

    return Padding(
      padding: const EdgeInsets.all(2),
      child: Material(
        color: _textureId == null
            ? const Color(0xFF141821)
            : Colors.transparent,
        child: InkWell(
          key: ValueKey('multiview-cell-$scene'),
          onTap: () => unawaited(widget.onSelectScene(scene)),
          onDoubleTap: widget.state.studioMode
              ? () => unawaited(widget.onCutScene(scene))
              : null,
          child: Container(
            decoration: BoxDecoration(
              border: Border.all(color: borderColor, width: borderWidth),
              borderRadius: BorderRadius.circular(4),
            ),
            child: Stack(
              children: [
                // Top-left index & tally pills
                Positioned(
                  left: 5,
                  top: 5,
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 5,
                          vertical: 1.5,
                        ),
                        decoration: BoxDecoration(
                          color: Colors.black.withValues(alpha: 0.72),
                          borderRadius: BorderRadius.circular(4),
                        ),
                        child: Text(
                          '${index + 1}',
                          style: const TextStyle(
                            color: Colors.white,
                            fontSize: 10,
                            fontWeight: FontWeight.w800,
                          ),
                        ),
                      ),
                      if (isProgram) ...[
                        const SizedBox(width: 4),
                        Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 6,
                            vertical: 1.5,
                          ),
                          decoration: BoxDecoration(
                            color: palette.liveRed,
                            borderRadius: BorderRadius.circular(4),
                          ),
                          child: Text(
                            tr('AL AIRE'),
                            style: const TextStyle(
                              color: Colors.white,
                              fontSize: 9,
                              fontWeight: FontWeight.w900,
                            ),
                          ),
                        ),
                      ],
                      if (isPreview) ...[
                        const SizedBox(width: 4),
                        Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 6,
                            vertical: 1.5,
                          ),
                          decoration: BoxDecoration(
                            color: palette.statusReady,
                            borderRadius: BorderRadius.circular(4),
                          ),
                          child: Text(
                            tr('PREVIO'),
                            style: TextStyle(
                              color: foregroundOn(palette.statusReady),
                              fontSize: 9,
                              fontWeight: FontWeight.w900,
                            ),
                          ),
                        ),
                      ],
                    ],
                  ),
                ),

                // Top-right custom transition badge
                if (hasCustomTransition)
                  Positioned(
                    right: 5,
                    top: 5,
                    child: Container(
                      padding: const EdgeInsets.all(3),
                      decoration: BoxDecoration(
                        color: Colors.black.withValues(alpha: 0.72),
                        borderRadius: BorderRadius.circular(4),
                      ),
                      child: Icon(
                        Icons.auto_awesome_motion_rounded,
                        size: 12,
                        color: palette.accent,
                      ),
                    ),
                  ),

                // Bottom scene title banner
                Positioned(
                  left: 0,
                  right: 0,
                  bottom: 0,
                  child: Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 7,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      gradient: LinearGradient(
                        begin: Alignment.topCenter,
                        end: Alignment.bottomCenter,
                        colors: [
                          Colors.transparent,
                          Colors.black.withValues(alpha: 0.82),
                        ],
                      ),
                    ),
                    child: Text(
                      scene,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        color: Colors.white,
                        fontSize: math.max(10.5, 11.5),
                        fontWeight: FontWeight.w800,
                        shadows: const [
                          Shadow(color: Colors.black, blurRadius: 4),
                        ],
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
