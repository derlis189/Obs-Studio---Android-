// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';
import 'studio_sheets.dart';
import 'text_prompt_dialog.dart';

export 'vertical_editor.dart';

String _label(String name) =>
    name.startsWith('[V] ') ? name.substring(4) : name;

class VerticalOutputPanel extends StatefulWidget {
  final ObsBridge bridge;
  final ObsThemePalette palette;
  final Future<void> Function(String) openEditor;
  final String program;
  final int revision;
  final List<String> scenes;
  const VerticalOutputPanel({
    super.key,
    required this.bridge,
    required this.palette,
    required this.openEditor,
    required this.program,
    this.revision = 0,
    required this.scenes,
  });
  @override
  State<VerticalOutputPanel> createState() => _VerticalOutputPanelState();
}

class _VerticalOutputPanelState extends State<VerticalOutputPanel>
    with WidgetsBindingObserver {
  ObsVerticalStreamState? _state;
  int _section = 0;
  int _request = 0;
  Timer? _timer;
  bool _busy = false;
  bool _resumed = true;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _reload();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _resumed = state == AppLifecycleState.resumed;
    if (_resumed) {
      _reload();
    } else {
      _timer?.cancel();
      _timer = null;
    }
  }

  @override
  void didUpdateWidget(VerticalOutputPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.revision != oldWidget.revision ||
        widget.program != oldWidget.program ||
        !listEquals(oldWidget.scenes, widget.scenes)) {
      _reload();
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _timer?.cancel();
    super.dispose();
  }

  Future<void> _reload() async {
    if (!_resumed) return;
    final request = ++_request;
    final next = (await widget.bridge.getMultistream()).vertical;
    if (!mounted || request != _request) return;
    setState(() => _state = next);
    _timer?.cancel();
    if (_resumed &&
        _section == 2 &&
        (next.active ||
            next.reconnecting ||
            next.recording ||
            next.backtrack)) {
      _timer = Timer(const Duration(seconds: 2), _reload);
    }
  }

  Future<void> _run(
    String action, [
    Map<String, dynamic> data = const {},
  ]) async {
    if (!mounted || _busy) return;
    setState(() => _busy = true);
    try {
      final result = await widget.bridge.multistreamAction({
        'action': action,
        ...data,
      });
      if (!mounted) return;
      if (!result.ok || action == 'clip_vertical') {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(
              result.ok
                  ? tr('Se solicitó guardar el clip vertical.')
                  : result.error.isEmpty
                  ? tr('No se pudo completar la operación.')
                  : trDynamic(result.error),
            ),
          ),
        );
      }
      await _reload();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _save(Map<String, dynamic> data) => _run('save_vertical', data);

  Future<void> _edit() async {
    final current = await widget.bridge.getMultistream();
    final cfg = await widget.bridge.getSettings();
    if (!mounted) return;
    await showEditVerticalDialog(
      context: context,
      bridge: widget.bridge,
      palette: widget.palette,
      vert: current.vertical,
      cfg: cfg,
    );
    if (mounted) await _reload();
  }

  Future<void> _open(String scene) async {
    await widget.openEditor(scene);
    if (mounted) await _reload();
  }

  Future<void> _name({
    String scene = '',
    bool rename = false,
    bool program = false,
  }) async {
    final name = await showDialog<String>(
      context: context,
      builder: (_) => ObsTextPromptDialog(
        title: rename
            ? tr('Renombrar escena')
            : program
            ? tr('Copiar Programa')
            : scene.isEmpty
            ? tr('Nueva escena vertical')
            : tr('Duplicar escena'),
        labelText: tr('Nombre de la escena 9:16'),
        initialValue: scene.isEmpty
            ? ''
            : rename
            ? _label(scene)
            : tr('{name} copia', {'name': _label(scene)}),
        confirmLabel: rename ? tr('Guardar') : tr('Crear'),
      ),
    );
    if (name == null || name.trim().isEmpty) return;
    await _run(rename ? 'layout_rename' : 'layout_create', {
      'name': name.trim(),
      if (scene.isNotEmpty) 'scene': scene,
      if (program) 'program': true,
    });
  }

  Future<void> _delete(String scene) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(tr('¿Eliminar {name}?', {'name': _label(scene)})),
        content: Text(
          tr(
            'También se quitarán sus vínculos. Las fuentes compartidas seguirán en las otras escenas.',
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: Text(tr('Cancelar')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(tr('Eliminar')),
          ),
        ],
      ),
    );
    if (confirmed == true) await _run('layout_delete', {'scene': scene});
  }

  Widget _layout(ObsVerticalStreamState v, String scene) {
    final editable = v.independent.contains(scene);
    final current = v.resolved == scene;
    return Card(
      margin: const EdgeInsets.symmetric(vertical: 4),
      child: Padding(
        padding: const EdgeInsets.only(left: 10, right: 2),
        child: Column(
          children: [
            Row(
              children: [
                Icon(
                  current ? Icons.check_circle : Icons.layers_outlined,
                  size: 18,
                  color: current
                      ? widget.palette.primaryLight
                      : widget.palette.textMuted,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    _label(scene),
                    style: const TextStyle(fontWeight: FontWeight.bold),
                  ),
                ),
                PopupMenuButton<String>(
                  tooltip: tr('Opciones de {name}', {'name': _label(scene)}),
                  onSelected: (action) async {
                    switch (action) {
                      case 'copy':
                        await _name(scene: scene);
                      case 'rename':
                        await _name(scene: scene, rename: true);
                      case 'delete':
                        await _delete(scene);
                      case 'up':
                      case 'down':
                        await _run('layout_move', {
                          'scene': scene,
                          'up': action == 'up',
                        });
                    }
                  },
                  itemBuilder: (_) => [
                    PopupMenuItem(value: 'copy', child: Text(tr('Duplicar'))),
                    if (editable)
                      PopupMenuItem(
                        value: 'rename',
                        child: Text(tr('Renombrar')),
                      ),
                    if (scene != v.sceneChoices.first)
                      PopupMenuItem(value: 'up', child: Text(tr('Subir'))),
                    if (scene != v.sceneChoices.last)
                      PopupMenuItem(value: 'down', child: Text(tr('Bajar'))),
                    if (editable)
                      PopupMenuItem(
                        value: 'delete',
                        child: Text(tr('Eliminar')),
                      ),
                  ],
                ),
              ],
            ),
            if (!editable)
              Text(
                tr(
                  'Duplicá esta escena anterior para editarla en el lienzo independiente.',
                ),
                style: const TextStyle(fontSize: 12),
              ),
            Align(
              alignment: Alignment.centerLeft,
              child: Wrap(
                children: [
                  if (editable)
                    TextButton.icon(
                      onPressed: () => _open(scene),
                      icon: const Icon(Icons.edit_outlined, size: 17),
                      label: Text(tr('Editar fuentes')),
                    ),
                  TextButton(
                    onPressed: !v.linked && current
                        ? null
                        : () => _save({'scene': scene}),
                    child: Text(
                      !v.linked && current ? tr('Activa') : tr('Activar'),
                    ),
                  ),
                  if (v.program.isNotEmpty)
                    TextButton(
                      onPressed: () => _run('layout_link', {
                        'main': v.program,
                        'scene': scene,
                      }),
                      child: Text(tr('Vincular a Programa')),
                    ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  List<Widget> _layouts(ObsVerticalStreamState v) => [
    Wrap(
      spacing: 8,
      runSpacing: 4,
      children: [
        FilledButton.icon(
          onPressed: () => _name(),
          icon: const Icon(Icons.add, size: 18),
          label: Text(tr('Nueva escena')),
        ),
        OutlinedButton.icon(
          onPressed: () => _name(program: true),
          icon: const Icon(Icons.copy, size: 16),
          label: Text(tr('Copiar Programa')),
        ),
      ],
    ),
    if (v.sceneChoices.isEmpty)
      Padding(
        padding: const EdgeInsets.symmetric(vertical: 10),
        child: Text(
          tr(
            'Creá un diseño 9:16 vacío o copiá las capas de Programa. Después podés editarlo y activarlo o vincularlo.',
          ),
          style: const TextStyle(fontSize: 13),
        ),
      ),
    for (final name in v.sceneChoices) _layout(v, name),
    TextButton.icon(
      onPressed: () => _save({'fit': 1}),
      icon: const Icon(Icons.center_focus_strong, size: 18),
      label: Text(tr('Seguir Programa')),
    ),
  ];

  List<Widget> _links(ObsVerticalStreamState v) => [
    SwitchListTile(
      contentPadding: EdgeInsets.zero,
      title: Text(tr('Escenas vinculadas')),
      subtitle: Text(tr('Programa · {program}', {'program': v.program})),
      value: v.linked,
      onChanged: (on) => _save({'fit': on ? 4 : 1}),
    ),
    Text(
      tr(
        'Al cambiar Programa se aplica el diseño elegido. Mantener conserva la última escena vertical. Elegir un vínculo activa este modo.',
      ),
      style: const TextStyle(fontSize: 12),
    ),
    for (final main in v.mainScenes)
      Padding(
        padding: const EdgeInsets.only(top: 14),
        child: DropdownButtonFormField<String>(
          key: ValueKey((main, v.links[main], v.sceneChoices.length)),
          isExpanded: true,
          decoration: InputDecoration(
            labelText: main,
            border: const OutlineInputBorder(),
            isDense: true,
          ),
          initialValue:
              v.sceneChoices.contains(v.links[main]) ||
                  v.links[main] == '__UNLINKED__'
              ? v.links[main]
              : '__FOLLOW__',
          items: [
            DropdownMenuItem(
              value: '__FOLLOW__',
              child: Text(tr('Seguir Programa')),
            ),
            DropdownMenuItem(
              value: '__UNLINKED__',
              child: Text(tr('Mantener la anterior')),
            ),
            for (final name in v.sceneChoices)
              DropdownMenuItem(
                value: name,
                child: Text(_label(name), overflow: TextOverflow.ellipsis),
              ),
          ],
          onChanged: (link) {
            if (link == null) return;
            _run('layout_link', {
              'main': main,
              if (link == '__UNLINKED__') 'hold': true,
              if (v.sceneChoices.contains(link)) 'scene': link,
            });
          },
        ),
      ),
    if (v.sceneChoices.isEmpty)
      TextButton(
        onPressed: () => _name(),
        child: Text(tr('Nueva escena vertical')),
      ),
  ];

  Widget _slider(
    ObsVerticalStreamState v,
    String key,
    String title,
    int min,
    int max, [
    int initial = 0,
  ]) {
    final value = (v.framing[key] ?? initial).clamp(min, max).toDouble();
    var current = value;
    return StatefulBuilder(
      key: ValueKey((key, value)),
      builder: (_, setLocal) => Row(
        children: [
          SizedBox(
            width: 100,
            child: Text(title, style: const TextStyle(fontSize: 12)),
          ),
          Expanded(
            child: Slider(
              value: current,
              min: min.toDouble(),
              max: max.toDouble(),
              divisions: max - min,
              onChanged: (n) => setLocal(() => current = n),
              onChangeEnd: (n) => _save({key: n.round()}),
            ),
          ),
          SizedBox(
            width: 38,
            child: Text(
              '${current.round()}',
              style: const TextStyle(fontSize: 12),
            ),
          ),
        ],
      ),
    );
  }

  Future<void> _background() async {
    final file = await widget.bridge.pickFile(
      extensions: ['png', 'jpg', 'jpeg', 'webp'],
    );
    if (file != null) await _save({'background': file.path, 'fit': 2});
  }

  List<Widget> _output(ObsVerticalStreamState v) {
    final streaming = v.active || v.reconnecting;
    final index = v.sceneChoices.indexOf(v.scene);
    final fit = index >= 0 && v.fit == 1 ? -index - 1 : v.fit;
    return [
      DropdownButtonFormField<int>(
        key: ValueKey((fit, v.scene)),
        initialValue: fit,
        isExpanded: true,
        decoration: InputDecoration(
          labelText: tr('Diseño de salida'),
          border: const OutlineInputBorder(),
        ),
        items: [
          for (var i = 0; i < v.sceneChoices.length; i++)
            DropdownMenuItem(
              value: -i - 1,
              child: Text(
                tr('Escena · {name}', {'name': _label(v.sceneChoices[i])}),
                overflow: TextOverflow.ellipsis,
              ),
            ),
          DropdownMenuItem(value: 1, child: Text(tr('Programa recortado'))),
          DropdownMenuItem(value: 2, child: Text(tr('Programa + imagen'))),
          DropdownMenuItem(
            value: 3,
            child: Text(tr('Programa + fondo borroso')),
          ),
          DropdownMenuItem(value: 4, child: Text(tr('Escenas vinculadas'))),
        ],
        onChanged: (n) {
          if (n == null) return;
          if (n < 0) {
            _save({'scene': v.sceneChoices[-n - 1]});
          } else {
            _save({'fit': n});
          }
        },
      ),
      if (fit == 1 || fit == 4 && v.resolved.isEmpty)
        _slider(v, 'cropX', tr('Recorte X'), -100, 100),
      if (fit == 2 || fit == 3) ...[
        if (fit == 2)
          Row(
            children: [
              Expanded(
                child: TextButton.icon(
                  onPressed: _background,
                  icon: const Icon(Icons.image_outlined),
                  label: Text(
                    v.background.isEmpty
                        ? tr('Elegir imagen')
                        : v.background.split('/').last,
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ),
              if (v.background.isNotEmpty)
                IconButton(
                  onPressed: () => _save({'background': ''}),
                  tooltip: tr('Quitar fondo'),
                  icon: const Icon(Icons.close),
                ),
            ],
          ),
        if (fit == 3) _slider(v, 'blur', tr('Desenfoque'), 15, 100, 65),
        _slider(v, 'posX', tr('Posición X'), -100, 100),
        _slider(v, 'posY', tr('Posición Y'), -100, 100),
        _slider(v, 'scale', tr('Tamaño %'), 25, 180, 100),
        Wrap(
          spacing: 4,
          children: [
            for (final preset in [
              (tr('Arriba'), -80, 100),
              (tr('Centro'), 0, 100),
              (tr('Abajo'), 80, 100),
              (tr('Chico'), 0, 65),
            ])
              ActionChip(
                label: Text(preset.$1),
                onPressed: () =>
                    _save({'posX': 0, 'posY': preset.$2, 'scale': preset.$3}),
              ),
          ],
        ),
      ],
      if (fit > 0 && (fit != 4 || v.resolved.isEmpty))
        TextButton(
          onPressed: () => _save({
            'posX': 0,
            'posY': 0,
            'cropX': 0,
            'scale': 100,
            'blur': 65,
          }),
          child: Text(tr('Restablecer encuadre')),
        ),
      SwitchListTile(
        contentPadding: EdgeInsets.zero,
        title: Text(tr('Gráficos globales')),
        subtitle: Text(tr('Mostrar moscas en la salida vertical')),
        value: v.showBugs,
        onChanged: (on) => _save({'showBugs': on}),
      ),
      const Divider(),
      Wrap(
        spacing: 8,
        children: [
          FilledButton.icon(
            onPressed: streaming || v.configured
                ? () => _run(streaming ? 'stop_vertical' : 'start_vertical')
                : _edit,
            icon: const Icon(Icons.sensors),
            label: Text(
              streaming
                  ? tr('Detener emisión')
                  : v.configured
                  ? tr('Transmitir')
                  : tr('Configurar emisión'),
            ),
          ),
          OutlinedButton.icon(
            onPressed: () =>
                _run(v.recording ? 'stop_record_vertical' : 'record_vertical'),
            icon: Icon(
              v.recording ? Icons.stop : Icons.fiber_manual_record,
              size: 16,
            ),
            label: Text(
              v.recording ? tr('Detener grabación') : tr('Grabar'),
            ),
          ),
        ],
      ),
      if (streaming)
        Text(
          v.reconnecting
              ? tr('Reconectando…')
              : tr('En vivo · {frames} cuadros · {dropped} perdidos', {
                  'frames': v.stats['stream_frames'],
                  'dropped': v.stats['stream_dropped'],
                }),
        ),
      if (v.lastError.trim().isNotEmpty)
        Padding(
          padding: const EdgeInsets.only(top: 6),
          child: Container(
            padding: const EdgeInsets.all(8),
            decoration: BoxDecoration(
              color: widget.palette.liveRed.withValues(alpha: 0.14),
              borderRadius: BorderRadius.circular(5),
              border: Border.all(
                color: widget.palette.liveRed.withValues(alpha: 0.7),
              ),
            ),
            child: Text(
              trDynamic(v.lastError.trim()),
              style: TextStyle(fontSize: 11.5, color: widget.palette.liveRed),
            ),
          ),
        ),
      if (v.recording)
        Text(
          tr('Grabando · {frames} cuadros', {'frames': v.stats['rec_frames']}),
        ),
      SwitchListTile(
        contentPadding: EdgeInsets.zero,
        title: Text(tr('Backtrack')),
        subtitle: Text(
          v.backtrack
              ? tr('{seconds} s en memoria', {
                  'seconds': v.stats['backtrack_buffered'],
                })
              : tr('Guardar los últimos segundos como clip'),
        ),
        value: v.backtrack,
        onChanged: (on) =>
            _run(on ? 'backtrack_vertical' : 'stop_backtrack_vertical'),
      ),
      if (!v.backtrack)
        _slider(v, 'backtrackSecs', tr('Duración (s)'), 15, 120, 30),
      if (v.backtrack)
        FilledButton.tonalIcon(
          onPressed: () => _run('clip_vertical'),
          icon: const Icon(Icons.save_alt),
          label: Text(tr('Guardar clip')),
        ),
    ];
  }

  @override
  Widget build(BuildContext context) {
    final v = _state;
    if (v == null) return const Center(child: CircularProgressIndicator());
    final resolution = v.res == 1 ? '1080 × 1920' : '720 × 1280';
    final target = v.resolved.isEmpty ? tr('Programa') : _label(v.resolved);
    return AbsorbPointer(
      absorbing: _busy,
      child: ListView(
        padding: const EdgeInsets.fromLTRB(12, 6, 12, 20),
        children: [
          Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      v.linked
                          ? tr('Vinculada · {name}', {'name': target})
                          : v.resolved.isEmpty
                          ? tr('Seguir Programa')
                          : tr('Escena · {name}', {'name': target}),
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontWeight: FontWeight.bold),
                    ),
                    Text(
                      '$resolution  ·  ${v.bitrate} kbps',
                      style: TextStyle(
                        fontSize: 12,
                        color: widget.palette.primaryLight,
                      ),
                    ),
                  ],
                ),
              ),
              IconButton(
                onPressed: () => _open(''),
                tooltip: tr('Ver salida 9:16'),
                icon: const Icon(Icons.preview_outlined),
              ),
              TextButton.icon(
                onPressed: _edit,
                icon: const Icon(Icons.tune, size: 16),
                label: Text(tr('Emisión'), style: const TextStyle(fontSize: 12)),
              ),
            ],
          ),
          const SizedBox(height: 6),
          SizedBox(
            width: double.infinity,
            child: FilledButton.icon(
              key: const ValueKey('open-vertical-studio-btn'),
              onPressed: () => _open(
                v.independent.contains(v.resolved) ? v.resolved : '',
              ),
              icon: const Icon(Icons.stay_current_portrait_rounded, size: 18),
              label: Text(
                tr('Abrir Estudio Vertical 9:16 (Vista previa en vivo)'),
                style: const TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.w800,
                ),
              ),
            ),
          ),
          const SizedBox(height: 8),
          SegmentedButton<int>(
            showSelectedIcon: false,
            segments: [
              ButtonSegment(value: 0, label: Text(tr('Escenas'))),
              ButtonSegment(value: 1, label: Text(tr('Vínculos'))),
              ButtonSegment(value: 2, label: Text(tr('Salida'))),
            ],
            selected: {_section},
            onSelectionChanged: (value) {
              setState(() => _section = value.first);
              _reload();
            },
          ),
          const SizedBox(height: 10),
          if (_section == 0)
            ..._layouts(v)
          else if (_section == 1)
            ..._links(v)
          else
            ..._output(v),
        ],
      ),
    );
  }
}
