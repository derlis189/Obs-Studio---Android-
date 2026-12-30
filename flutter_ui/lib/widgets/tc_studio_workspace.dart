// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:math' as math;
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/tc_theme.dart';
import 'tc_controls.dart';

/// TC Studio-styled Studio Mode workspace (PREVIEW + PROGRAM monitors,
/// expandable Preview editor, CUT/TAKE/Transition controls, quick scenes,
/// and broadcast stereo VU meter) wired directly to libobs / OBS PC Remote.
class ObsStudioWorkspace extends StatefulWidget {
  const ObsStudioWorkspace({
    super.key,
    required this.state,
    required this.audioLevels,
    required this.previewVisual,
    required this.programVisual,
    required this.previewEditor,
    required this.operatorDockEnabled,
    required this.onTake,
    required this.onCut,
    required this.onOpenTransitions,
    required this.onToggleAllMute,
    required this.onOpenMixer,
    required this.onSceneTap,
    required this.onOperate,
    required this.onAddScene,
    required this.selectedSourceId,
    required this.onSelectSource,
    this.selectedTransformBar,
  });

  final ObsStudioState state;
  final ValueListenable<Map<String, ObsAudioLevel>> audioLevels;
  final Widget previewVisual;
  final Widget programVisual;
  final Widget previewEditor;
  final bool operatorDockEnabled;
  final VoidCallback onTake;
  final VoidCallback onCut;
  final VoidCallback onOpenTransitions;
  final VoidCallback onToggleAllMute;
  final VoidCallback onOpenMixer;
  final ValueChanged<String> onSceneTap;
  final VoidCallback onOperate;
  final VoidCallback onAddScene;
  final int? selectedSourceId;
  final ValueChanged<int?> onSelectSource;
  final Widget? selectedTransformBar;

  @override
  State<ObsStudioWorkspace> createState() => _ObsStudioWorkspaceState();
}

class _ObsStudioWorkspaceState extends State<ObsStudioWorkspace> {
  final _previewWindowFocus = FocusNode(debugLabel: 'Studio Preview');
  bool _previewExpanded = false;

  void _openPreview() {
    setState(() => _previewExpanded = true);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted && _previewExpanded) _previewWindowFocus.requestFocus();
    });
  }

  void _closePreview() {
    _previewWindowFocus.unfocus();
    setState(() => _previewExpanded = false);
  }

  @override
  void dispose() {
    _previewWindowFocus.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return LayoutBuilder(
      builder: (context, constraints) {
        final portrait = constraints.maxHeight > constraints.maxWidth;
        final sideBySide = !portrait && constraints.maxWidth >= 700;
        final state = widget.state;
        final aspect = (state.baseW > 0 && state.baseH > 0)
            ? (state.baseW / state.baseH)
            : (16 / 9);
        final previewSceneName = state.previewScene.isNotEmpty
            ? state.previewScene
            : (state.activeScene.isNotEmpty
                  ? state.activeScene
                  : tr('Sin escena'));
        final programSceneName = state.activeScene.isNotEmpty
            ? state.activeScene
            : tr('Sin escena');

        final preview = CallbackShortcuts(
          bindings: _previewExpanded
              ? {
                  const SingleActivator(LogicalKeyboardKey.escape):
                      _closePreview,
                }
              : const {},
          child: Focus(
            focusNode: _previewWindowFocus,
            canRequestFocus: _previewExpanded,
            child: Material(
              key: const ValueKey('studio-preview-window'),
              color: _previewExpanded
                  ? palette.panelRaised
                  : Colors.transparent,
              elevation: _previewExpanded ? 16 : 0,
              borderRadius: BorderRadius.circular(_previewExpanded ? 12 : 0),
              clipBehavior: Clip.antiAlias,
              child: Padding(
                padding: EdgeInsets.symmetric(
                  vertical: _previewExpanded ? 6 : 0,
                ),
                child: Column(
                  children: [
                    Expanded(
                      child: _StudioMonitor(
                        monitorKey: 'preview',
                        label: tr('PREVIEW'),
                        accent: palette.statusReady,
                        sceneName: previewSceneName,
                        aspect: aspect,
                        resources: _previewExpanded
                            ? SizedBox(
                                height: 36,
                                child: _buildPreviewResources(palette),
                              )
                            : null,
                        onTapCanvas: _previewExpanded ? null : _openPreview,
                        trailing: _previewExpanded
                            ? TextButton.icon(
                                key: const ValueKey('studio-preview-collapse'),
                                onPressed: _closePreview,
                                icon: const Icon(
                                  Icons.close_fullscreen_rounded,
                                  size: 16,
                                ),
                                label: Text(tr('Listo')),
                                style: TextButton.styleFrom(
                                  foregroundColor: palette.statusReady,
                                  minimumSize: const Size(0, 28),
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 8,
                                  ),
                                  tapTargetSize:
                                      MaterialTapTargetSize.shrinkWrap,
                                ),
                              )
                            : IconButton(
                                key: const ValueKey('studio-preview-expand'),
                                tooltip: tr(
                                  'Ampliar Preview para ajustar fuentes',
                                ),
                                onPressed: _openPreview,
                                icon: const Icon(
                                  Icons.open_in_full_rounded,
                                  size: 16,
                                ),
                                constraints: const BoxConstraints.tightFor(
                                  width: 24,
                                  height: 24,
                                ),
                                padding: EdgeInsets.zero,
                                iconSize: 16,
                                visualDensity: VisualDensity.compact,
                                style: IconButton.styleFrom(
                                  tapTargetSize:
                                      MaterialTapTargetSize.shrinkWrap,
                                ),
                                color: palette.statusReady,
                              ),
                        overlay: _previewExpanded ? widget.previewEditor : null,
                        child: widget.previewVisual,
                      ),
                    ),
                    if (_previewExpanded && widget.selectedTransformBar != null)
                      Padding(
                        padding: const EdgeInsets.fromLTRB(8, 6, 8, 2),
                        child: widget.selectedTransformBar!,
                      ),
                  ],
                ),
              ),
            ),
          ),
        );

        final program = _StudioMonitor(
          monitorKey: 'program',
          label: tr('PROGRAM'),
          accent: palette.liveRed,
          sceneName: programSceneName,
          aspect: aspect,
          onAir: state.streaming || state.recording,
          child: widget.programVisual,
        );

        Widget transitionButton({
          required String label,
          required String keyName,
          required VoidCallback? action,
          required String tooltip,
          bool primary = false,
        }) {
          final style = ButtonStyle(
            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
            minimumSize: const WidgetStatePropertyAll(Size.zero),
            padding: const WidgetStatePropertyAll(
              EdgeInsets.symmetric(horizontal: 6, vertical: 2),
            ),
            shape: WidgetStatePropertyAll(
              RoundedRectangleBorder(borderRadius: BorderRadius.circular(6)),
            ),
            foregroundColor: WidgetStateProperty.resolveWith(
              (states) => states.contains(WidgetState.disabled)
                  ? palette.textSecondary.withValues(alpha: .4)
                  : primary
                  ? palette.accent
                  : palette.textPrimary,
            ),
            backgroundColor: WidgetStateProperty.resolveWith(
              (states) => states.contains(WidgetState.disabled)
                  ? palette.panelBlack
                  : primary
                  ? palette.accent.withValues(alpha: .16)
                  : palette.panelRaised,
            ),
            side: WidgetStateProperty.resolveWith(
              (states) => BorderSide(
                color: primary && !states.contains(WidgetState.disabled)
                    ? palette.accent.withValues(alpha: .6)
                    : palette.borderGray,
              ),
            ),
          );
          final content = Text(
            label,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(
              fontSize: 10,
              fontWeight: FontWeight.w700,
              letterSpacing: .2,
            ),
          );
          return Tooltip(
            message: tooltip,
            child: SizedBox(
              width: 64,
              height: 28,
              child: primary
                  ? FilledButton(
                      key: ValueKey(keyName),
                      onPressed: action,
                      style: style,
                      child: content,
                    )
                  : OutlinedButton(
                      key: ValueKey(keyName),
                      onPressed: action,
                      style: style,
                      child: content,
                    ),
            ),
          );
        }

        final controls = Wrap(
          alignment: WrapAlignment.center,
          spacing: 6,
          runSpacing: 6,
          children: [
            transitionButton(
              label: tr('CUT'),
              keyName: 'studio-cut',
              action: state.connected ? widget.onCut : null,
              tooltip: tr('Enviar Preview a Program con corte inmediato'),
            ),
            transitionButton(
              label: tr('TAKE'),
              keyName: 'studio-take',
              action: state.connected ? widget.onTake : null,
              primary: true,
              tooltip: tr('Transición activa: {name} ({duration} ms)', {
                'name': tr(state.transitionName),
                'duration': state.transitionDuration,
              }),
            ),
            transitionButton(
              label: tr(state.transitionName),
              keyName: 'studio-transition-picker',
              action: state.connected ? widget.onOpenTransitions : null,
              tooltip: tr('Cambiar transición y duración'),
            ),
          ],
        );

        final bottomControls = ConstrainedBox(
          constraints: BoxConstraints(
            maxWidth: sideBySide
                ? 500
                : math.max(260.0, constraints.maxWidth - 16),
          ),
          child: Container(
            key: const ValueKey('studio-bottom-controls'),
            padding: const EdgeInsets.fromLTRB(8, 6, 8, 2),
            decoration: BoxDecoration(
              color: palette.panelBlack.withValues(alpha: .88),
              border: Border.all(
                color: palette.borderGray.withValues(alpha: .75),
              ),
              borderRadius: BorderRadius.circular(11),
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (widget.operatorDockEnabled)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 6),
                    child: ObsQuickSceneStrip(
                      state: state,
                      onScene: widget.onSceneTap,
                      onOperate: widget.onOperate,
                      onAddScene: widget.onAddScene,
                    ),
                  ),
                _buildQuickAudio(palette),
              ],
            ),
          ),
        );

        final monitors = CustomMultiChildLayout(
          key: const ValueKey('studio-monitors'),
          delegate: _StudioMonitorsLayout(
            sideBySide: sideBySide,
            previewExpanded: _previewExpanded,
          ),
          children: [
            LayoutId(id: _StudioMonitorSlot.program, child: program),
            LayoutId(
              id: _StudioMonitorSlot.controls,
              child: ExcludeFocus(
                excluding: _previewExpanded,
                child: ExcludeSemantics(
                  excluding: _previewExpanded,
                  child: controls,
                ),
              ),
            ),
            LayoutId(
              id: _StudioMonitorSlot.bottomControls,
              child: ExcludeFocus(
                excluding: _previewExpanded,
                child: ExcludeSemantics(
                  excluding: _previewExpanded,
                  child: bottomControls,
                ),
              ),
            ),
            LayoutId(
              id: _StudioMonitorSlot.backdrop,
              child: IgnorePointer(
                ignoring: !_previewExpanded,
                child: GestureDetector(
                  onTap: _closePreview,
                  child: ColoredBox(
                    color: _previewExpanded
                        ? palette.panelRaised
                        : Colors.transparent,
                  ),
                ),
              ),
            ),
            LayoutId(id: _StudioMonitorSlot.preview, child: preview),
          ],
        );

        return Padding(
          key: const ValueKey('studio-workspace'),
          padding: EdgeInsets.fromLTRB(
            portrait ? 6 : 6,
            portrait ? 46 : 48,
            portrait ? 6 : 78,
            portrait ? 74 : 8,
          ),
          child: monitors,
        );
      },
    );
  }

  Widget _buildPreviewResources(TcPalette palette) {
    final sources = widget.state.sources;
    return Container(
      key: const ValueKey('studio-preview-resources'),
      color: palette.panelRaised,
      padding: const EdgeInsets.symmetric(horizontal: 8),
      child: Row(
        children: [
          Text(
            tr('FUENTES'),
            style: TextStyle(
              fontSize: 10,
              fontWeight: FontWeight.w700,
              color: palette.textSecondary,
            ),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: sources.isEmpty
                ? Text(
                    tr('Sin fuentes en esta escena'),
                    style: TextStyle(
                      fontSize: 11,
                      color: palette.textSecondary,
                    ),
                  )
                : ListView.separated(
                    scrollDirection: Axis.horizontal,
                    itemCount: sources.length,
                    separatorBuilder: (_, _) => const SizedBox(width: 6),
                    itemBuilder: (context, index) {
                      final source = sources[sources.length - 1 - index];
                      final selected = widget.selectedSourceId == source.id;
                      return Center(
                        child: ChoiceChip(
                          key: ValueKey('studio-preview-resource-${source.id}'),
                          label: Text(
                            source.name,
                            style: const TextStyle(fontSize: 11),
                          ),
                          selected: selected,
                          onSelected: (_) =>
                              widget.onSelectSource(selected ? null : source.id),
                          visualDensity: VisualDensity.compact,
                          materialTapTargetSize:
                              MaterialTapTargetSize.shrinkWrap,
                        ),
                      );
                    },
                  ),
          ),
        ],
      ),
    );
  }

  Widget _buildQuickAudio(TcPalette palette) {
    final state = widget.state;
    final allMuted =
        state.audio.isNotEmpty && state.audio.every((ch) => ch.muted);
    final outputActive = state.streaming || state.recording;
    return LayoutBuilder(
      builder: (context, constraints) {
        final isCompact = constraints.maxWidth < 400;
        return Padding(
          padding: const EdgeInsets.only(bottom: 5),
          child: Row(
            children: [
              Expanded(
                child: RepaintBoundary(
                  child: ValueListenableBuilder<Map<String, ObsAudioLevel>>(
                    valueListenable: widget.audioLevels,
                    builder: (_, levels, _) {
                      final summary = obsMasterAudioSummary(state.audio, levels);
                      return TcStudioStereoVuMeter(
                        levelL: summary.left,
                        levelR: summary.right,
                        clipping: summary.clipping,
                        muted: summary.allMuted,
                        outputActive: outputActive,
                        onTapMixer: widget.onOpenMixer,
                      );
                    },
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Tooltip(
                message: allMuted
                    ? tr('Activar audio')
                    : tr('Silenciar pistas de audio'),
                child: isCompact
                    ? IconButton.filledTonal(
                        key: const ValueKey('studio-mic-mute'),
                        style: IconButton.styleFrom(
                          backgroundColor: allMuted
                              ? palette.liveRed.withValues(alpha: 0.18)
                              : palette.panelRaised,
                          foregroundColor: allMuted
                              ? palette.liveRed
                              : palette.textPrimary,
                          padding: EdgeInsets.zero,
                          minimumSize: const Size(36, 36),
                          maximumSize: const Size(36, 36),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(8),
                            side: BorderSide(
                              color: allMuted
                                  ? palette.liveRed.withValues(alpha: 0.5)
                                  : palette.borderGray,
                            ),
                          ),
                        ),
                        onPressed: widget.onToggleAllMute,
                        icon: Icon(
                          allMuted ? Icons.mic_off : Icons.mic,
                          color: allMuted
                              ? palette.liveRed
                              : palette.textPrimary,
                          size: 19,
                        ),
                      )
                    : TextButton.icon(
                        key: const ValueKey('studio-mic-mute'),
                        style: TextButton.styleFrom(
                          visualDensity: VisualDensity.compact,
                          padding: const EdgeInsets.symmetric(
                            horizontal: 8,
                            vertical: 4,
                          ),
                        ),
                        onPressed: widget.onToggleAllMute,
                        icon: Icon(
                          allMuted ? Icons.mic_off : Icons.mic,
                          color: allMuted
                              ? palette.liveRed
                              : palette.textPrimary,
                          size: 18,
                        ),
                        label: Text(allMuted ? tr('MIC OFF') : tr('MIC ON')),
                      ),
              ),
              const SizedBox(width: 6),
              Tooltip(
                message: tr('Mezclador de audio multicanal'),
                child: isCompact
                    ? IconButton.filledTonal(
                        key: const ValueKey('studio-audio-mixer-btn'),
                        style: IconButton.styleFrom(
                          backgroundColor: palette.accent.withValues(
                            alpha: 0.15,
                          ),
                          foregroundColor: palette.accent,
                          padding: EdgeInsets.zero,
                          minimumSize: const Size(36, 36),
                          maximumSize: const Size(36, 36),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(8),
                            side: BorderSide(
                              color: palette.accent.withValues(alpha: 0.4),
                            ),
                          ),
                        ),
                        onPressed: widget.onOpenMixer,
                        icon: Icon(
                          Icons.tune_rounded,
                          color: palette.accent,
                          size: 19,
                        ),
                      )
                    : TextButton.icon(
                        key: const ValueKey('studio-audio-mixer-btn'),
                        style: TextButton.styleFrom(
                          visualDensity: VisualDensity.compact,
                          padding: const EdgeInsets.symmetric(
                            horizontal: 8,
                            vertical: 4,
                          ),
                        ),
                        onPressed: widget.onOpenMixer,
                        icon: Icon(
                          Icons.tune_rounded,
                          color: palette.accent,
                          size: 18,
                        ),
                        label: Text(tr('MEZCLADOR')),
                      ),
              ),
            ],
          ),
        );
      },
    );
  }
}

enum _StudioMonitorSlot { program, controls, bottomControls, backdrop, preview }

class _StudioMonitorsLayout extends MultiChildLayoutDelegate {
  _StudioMonitorsLayout({
    required this.sideBySide,
    required this.previewExpanded,
  });

  final bool sideBySide;
  final bool previewExpanded;

  @override
  void performLayout(Size size) {
    final bottomControls = layoutChild(
      _StudioMonitorSlot.bottomControls,
      BoxConstraints.loose(size),
    );
    positionChild(
      _StudioMonitorSlot.bottomControls,
      Offset(
        (size.width - bottomControls.width) / 2,
        size.height - bottomControls.height,
      ),
    );
    final bottomGap = math.min(
      6.0,
      math.max(0.0, size.height - bottomControls.height),
    );
    final monitorsHeight = math.max(
      0.0,
      size.height - bottomControls.height - bottomGap,
    );
    final controls = layoutChild(
      _StudioMonitorSlot.controls,
      BoxConstraints.loose(
        Size(
          sideBySide ? math.min(72.0, size.width) : size.width,
          monitorsHeight,
        ),
      ),
    );
    final Rect previewBounds;
    final Rect programBounds;
    final Offset controlsPosition;
    if (sideBySide) {
      final gap = math.min(70.0, size.width);
      final width = math.max(0.0, (size.width - gap) / 2);
      previewBounds = Rect.fromLTWH(0, 0, width, monitorsHeight);
      programBounds = Rect.fromLTWH(width + gap, 0, width, monitorsHeight);
      controlsPosition = Offset(
        width + (gap - controls.width) / 2,
        (monitorsHeight - controls.height) / 2,
      );
    } else {
      final gap = math.min(
        8.0,
        math.max(0.0, monitorsHeight - controls.height),
      );
      final height = math.max(
        0.0,
        (monitorsHeight - controls.height - gap) / 2,
      );
      previewBounds = Rect.fromLTWH(0, 0, size.width, height);
      programBounds = Rect.fromLTWH(
        0,
        height + controls.height + gap,
        size.width,
        height,
      );
      controlsPosition = Offset(
        (size.width - controls.width) / 2,
        height + gap / 2,
      );
    }
    positionChild(_StudioMonitorSlot.controls, controlsPosition);
    layoutChild(
      _StudioMonitorSlot.program,
      BoxConstraints.tight(programBounds.size),
    );
    positionChild(_StudioMonitorSlot.program, programBounds.topLeft);
    layoutChild(_StudioMonitorSlot.backdrop, BoxConstraints.tight(size));
    positionChild(_StudioMonitorSlot.backdrop, Offset.zero);

    final inset = math.min(6.0, math.min(size.width, size.height) / 4);
    final previewWindow = previewExpanded
        ? Rect.fromLTWH(
            0,
            inset,
            size.width,
            math.max(0.0, size.height - inset * 2),
          )
        : previewBounds;
    layoutChild(
      _StudioMonitorSlot.preview,
      BoxConstraints.tight(previewWindow.size),
    );
    positionChild(_StudioMonitorSlot.preview, previewWindow.topLeft);
  }

  @override
  bool shouldRelayout(_StudioMonitorsLayout oldDelegate) =>
      sideBySide != oldDelegate.sideBySide ||
      previewExpanded != oldDelegate.previewExpanded;
}

class _StudioMonitor extends StatelessWidget {
  const _StudioMonitor({
    required this.monitorKey,
    required this.label,
    required this.sceneName,
    required this.aspect,
    required this.child,
    required this.accent,
    this.overlay,
    this.trailing,
    this.onTapCanvas,
    this.onAir = false,
    this.resources,
  });

  final String monitorKey;
  final String label;
  final String sceneName;
  final double aspect;
  final Widget child;
  final Color accent;
  final bool onAir;
  final Widget? overlay;
  final Widget? trailing;
  final VoidCallback? onTapCanvas;
  final Widget? resources;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return LayoutBuilder(
      builder: (context, constraints) {
        const headerH = 26.0;
        final resH = resources != null ? 36.0 : 0.0;
        final availW = constraints.maxWidth;
        final availH = math.max(0.0, constraints.maxHeight - headerH - resH);
        final canvasW = math.min(availW, availH * aspect);
        final canvasH = aspect > 0 ? canvasW / aspect : availH;
        final monitorW = math.max(canvasW, math.min(availW, 180.0));

        return Center(
          child: SizedBox(
            width: monitorW,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  height: headerH,
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  decoration: BoxDecoration(
                    color: palette.panelBlack,
                    borderRadius: const BorderRadius.vertical(
                      top: Radius.circular(6),
                    ),
                    border: Border(
                      top: BorderSide(color: accent.withValues(alpha: 0.7)),
                      left: BorderSide(color: accent.withValues(alpha: 0.7)),
                      right: BorderSide(color: accent.withValues(alpha: 0.7)),
                    ),
                  ),
                  child: Row(
                    children: [
                      Text(
                        '● $label',
                        style: TextStyle(
                          fontSize: 10,
                          fontWeight: FontWeight.w800,
                          letterSpacing: 0.8,
                          color: accent,
                        ),
                      ),
                      const SizedBox(width: 6),
                      Expanded(
                        child: Text(
                          sceneName,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 10.5,
                            color: palette.textSecondary,
                          ),
                        ),
                      ),
                      if (onAir)
                        Text(
                          '● ${tr('ON AIR')}',
                          style: TextStyle(
                            color: palette.liveRed,
                            fontSize: 9.5,
                            fontWeight: FontWeight.w800,
                          ),
                        ),
                      ?trailing,
                    ],
                  ),
                ),
                ?resources,
                SizedBox(
                  width: canvasW,
                  height: canvasH,
                  child: Stack(
                    fit: StackFit.expand,
                    children: [
                      Container(
                        key: ValueKey('studio-monitor-canvas-$monitorKey'),
                        foregroundDecoration: BoxDecoration(
                          border: Border.all(color: accent, width: 2),
                        ),
                        child: Stack(
                          fit: StackFit.expand,
                          children: [
                            RepaintBoundary(child: child),
                            if (overlay != null)
                              RepaintBoundary(child: overlay!),
                          ],
                        ),
                      ),
                      if (onTapCanvas != null)
                        Positioned.fill(
                          child: Semantics(
                            button: true,
                            label: tr('Ampliar Preview para ajustar fuentes'),
                            child: InkWell(
                              onTap: onTapCanvas,
                              splashColor: Colors.transparent,
                              highlightColor: Colors.transparent,
                            ),
                          ),
                        ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }
}
