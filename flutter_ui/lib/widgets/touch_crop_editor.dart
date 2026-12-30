// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';

Future<void> showTouchCropEditor({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsSourceItem source,
  required String scene,
  bool vertical = false,
  required Future<void> Function() onUpdated,
  Widget? preview,
}) => showDialog<void>(
  context: context,
  barrierDismissible: false,
  builder: (_) => Dialog.fullscreen(
    backgroundColor: palette.bgBase,
    child: TouchCropEditor(
      bridge: bridge,
      palette: palette,
      source: source,
      scene: scene,
      vertical: vertical,
      onUpdated: onUpdated,
      preview: preview,
    ),
  ),
);

/// Coalesces live changes; releasing or closing commits the final snapshot.
class TouchCropEditor extends StatefulWidget {
  final ObsBridge bridge;
  final ObsThemePalette palette;
  final ObsSourceItem source;
  final String scene;
  final bool vertical;
  final Future<void> Function() onUpdated;
  final Widget? preview;
  const TouchCropEditor({
    super.key,
    required this.bridge,
    required this.palette,
    required this.source,
    required this.scene,
    this.vertical = false,
    required this.onUpdated,
    this.preview,
  });
  @override
  State<TouchCropEditor> createState() => _TouchCropEditorState();
}

class _TouchCropEditorState extends State<TouchCropEditor> {
  late List<int> crop;
  late double rotation;
  bool rotationEdited = false;
  int edge = 0;
  int step = 1;
  bool dirty = false, pendingSave = false, closing = false, allowPop = false;
  String? error;
  Future<void>? drain;
  List<String> get labels => [
    tr('Izquierda'),
    tr('Derecha'),
    tr('Arriba'),
    tr('Abajo'),
  ];
  List<int> get initial => [
    widget.source.cropLeft,
    widget.source.cropRight,
    widget.source.cropTop,
    widget.source.cropBottom,
  ];
  bool get editable =>
      !widget.source.locked && widget.source.srcW > 0 && widget.source.srcH > 0;
  @override
  void initState() {
    super.initState();
    crop = initial;
    rotation = widget.source.rot;
  }

  int limit(int i) {
    final dimension = i < 2 ? widget.source.srcW : widget.source.srcH;
    return (dimension - crop[i ^ 1] - 1).clamp(
      0,
      dimension > 0 ? dimension - 1 : 0,
    );
  }

  Future<void> push({bool save = false}) {
    dirty = true;
    pendingSave |= save;
    return drain ??= _send().whenComplete(() => drain = null);
  }

  Future<void> _send() async {
    while (dirty) {
      dirty = false;
      final save = pendingSave;
      pendingSave = false;
      final result = await widget.bridge.sceneSourceAction({
        'action': 'transform_set',
        'id': widget.source.id,
        if (widget.source.parentGroupId > 0)
          'groupId': widget.source.parentGroupId,
        if (widget.vertical)
          'verticalScene': widget.scene
        else
          'scene': widget.scene,
        if (rotationEdited) 'rot': rotation,
        'cropLeft': crop[0],
        'cropRight': crop[1],
        'cropTop': crop[2],
        'cropBottom': crop[3],
        'save': save,
      });
      if (!mounted) break;
      setState(
        () => error = result['ok'] == true
            ? null
            : tr(
                'No se pudo aplicar. Comprueba que la fuente siga disponible y desbloqueada.',
              ),
      );
    }
  }

  void change(int value, {bool save = false}) {
    setState(() => crop[edge] = value.clamp(0, limit(edge)));
    unawaited(push(save: save));
  }

  Future<void> close() async {
    if (closing) return;
    setState(() => closing = true);
    if (editable) await push(save: true);
    await widget.onUpdated();
    if (!mounted) return;
    if (error == null) {
      setState(() => allowPop = true);
      Navigator.pop(context);
    } else {
      setState(() => closing = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final p = widget.palette;
    final preview = Container(
      key: const Key('cropPreview'),
      color: Colors.black,
      child:
          widget.preview ??
          Center(
            child: Text(
              tr('Vista previa de {name}', {'name': widget.source.name}),
              textAlign: TextAlign.center,
              style: const TextStyle(color: Colors.white70),
            ),
          ),
    );
    return PopScope(
      canPop: allowPop,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) unawaited(close());
      },
      child: SafeArea(
        child: Column(
          children: [
            SizedBox(
              height: 52,
              child: Row(
                children: [
                  const SizedBox(width: 12),
                  Icon(Icons.crop, color: p.primaryLight),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      tr('Recortar · {name}', {'name': widget.source.name}),
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        color: p.text,
                        fontWeight: FontWeight.bold,
                      ),
                    ),
                  ),
                  TextButton(
                    onPressed: closing ? null : close,
                    child: Text(tr('Listo')),
                  ),
                  const SizedBox(width: 8),
                ],
              ),
            ),
            Expanded(
              child: LayoutBuilder(
                builder: (_, box) {
                  final controls = _controls();
                  if (box.maxWidth >= 600 && box.maxWidth > box.maxHeight) {
                    return Row(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Expanded(child: preview),
                        SizedBox(
                          width: (box.maxWidth * .42).clamp(280, 360),
                          child: controls,
                        ),
                      ],
                    );
                  }
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Expanded(flex: 2, child: preview),
                      Expanded(flex: 3, child: controls),
                    ],
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _controls() {
    final p = widget.palette;
    final edgeLabels = labels;
    final max = limit(edge), value = crop[edge].clamp(0, limit(edge));
    return Container(
      key: const Key('cropControls'),
      padding: const EdgeInsets.all(12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: SingleChildScrollView(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  if (!editable)
                    Padding(
                      padding: const EdgeInsets.all(8),
                      child: Text(
                        widget.source.locked
                            ? tr('Desbloquea la fuente para recortarla.')
                            : tr(
                                'La fuente no entrega video. Actívala desde Fuentes. Para Pantalla, autoriza la captura.',
                              ),
                        style: TextStyle(color: p.textMuted),
                      ),
                    ),
                  if (editable) ...[
                    Row(
                      children: [
                        Expanded(
                          child: DropdownButtonFormField<int>(
                            isExpanded: true,
                            initialValue: edge,
                            decoration: InputDecoration(
                              labelText: tr('Borde'),
                              contentPadding: const EdgeInsets.symmetric(
                                horizontal: 12,
                              ),
                            ),
                            items: [
                              for (int i = 0; i < 4; i++)
                                DropdownMenuItem(
                                  value: i,
                                  child: Text(edgeLabels[i]),
                                ),
                            ],
                            onChanged: closing
                                ? null
                                : (i) {
                                    if (i != null) setState(() => edge = i);
                                  },
                          ),
                        ),
                        const SizedBox(width: 8),
                        TextButton(
                          onPressed: closing
                              ? null
                              : () => setState(() => step = step == 1 ? 10 : 1),
                          style: TextButton.styleFrom(
                            minimumSize: const Size(48, 48),
                          ),
                          child: Text(tr('Paso: {step} px', {'step': step})),
                        ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    Text(
                      tr('{edge}: {px} px', {
                        'edge': edgeLabels[edge],
                        'px': crop[edge],
                      }),
                      style: TextStyle(
                        color: p.text,
                        fontWeight: FontWeight.bold,
                      ),
                    ),
                    Row(
                      children: [
                        IconButton(
                          tooltip: tr('Reducir {edge}', {
                            'edge': edgeLabels[edge],
                          }),
                          constraints: const BoxConstraints(
                            minWidth: 48,
                            minHeight: 48,
                          ),
                          onPressed: closing || value <= 0
                              ? null
                              : () => change(value - step, save: true),
                          icon: const Icon(Icons.remove),
                        ),
                        Expanded(
                          child: Slider(
                            value: value.toDouble(),
                            max: max > 0 ? max.toDouble() : 1,
                            label: '$value px',
                            onChanged: closing || max == 0
                                ? null
                                : (v) => change(v.round()),
                            onChangeEnd: (_) => push(save: true),
                          ),
                        ),
                        IconButton(
                          tooltip: tr('Aumentar {edge}', {
                            'edge': edgeLabels[edge],
                          }),
                          constraints: const BoxConstraints(
                            minWidth: 48,
                            minHeight: 48,
                          ),
                          onPressed: closing || value >= max
                              ? null
                              : () => change(value + step, save: true),
                          icon: const Icon(Icons.add),
                        ),
                      ],
                    ),
                    Text(
                      '${widget.source.srcW - crop[0] - crop[1]} × ${widget.source.srcH - crop[2] - crop[3]} px',
                      style: TextStyle(color: p.textMuted, fontSize: 12),
                    ),
                    ExpansionTile(
                      title: Text(tr('Rotación')),
                      tilePadding: EdgeInsets.zero,
                      children: [
                        Slider(
                          value: rotation % 360,
                          max: 360,
                          label: '${rotation.round()}°',
                          onChanged: closing
                              ? null
                              : (v) {
                                  setState(() {
                                    rotation = v;
                                    rotationEdited = true;
                                  });
                                  unawaited(push());
                                },
                          onChangeEnd: (_) => push(save: true),
                        ),
                      ],
                    ),
                  ],
                  if (error != null)
                    Text(error!, style: TextStyle(color: p.liveRed)),
                ],
              ),
            ),
          ),
          if (editable)
            Row(
              children: [
                Expanded(
                  child: OutlinedButton(
                    onPressed: closing
                        ? null
                        : () {
                            setState(() => crop = [0, 0, 0, 0]);
                            unawaited(push(save: true));
                          },
                    child: Text(
                      tr('Quitar recorte'),
                      textAlign: TextAlign.center,
                    ),
                  ),
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: TextButton(
                    onPressed: closing
                        ? null
                        : () {
                            setState(() {
                              crop = initial;
                              rotation = widget.source.rot;
                            });
                            unawaited(push(save: true));
                          },
                    child: Text(
                      tr('Volver al inicial'),
                      textAlign: TextAlign.center,
                    ),
                  ),
                ),
              ],
            ),
          if (error != null)
            TextButton(
              onPressed: closing ? null : () => Navigator.pop(context),
              child: Text(tr('Cerrar')),
            ),
        ],
      ),
    );
  }
}
