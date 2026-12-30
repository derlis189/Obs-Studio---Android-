// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';
import 'studio_pro_widgets.dart';
import 'studio_sheets.dart';
import 'text_prompt_dialog.dart';
import 'touch_crop_editor.dart';

String _verticalLabel(String name) =>
    name.startsWith('[V] ') ? name.substring(4) : name;

/// Full interactive Vertical 9:16 Studio matching & extending Qt's Vertical Dock:
/// - Always-visible live 9:16 GPU preview (`attachStudioPreview`)
/// - Safe-zone guides (Off -> 80% Safe -> TikTok/Reels/Shorts overlay)
/// - Touch drag/scale + camera pinch-to-zoom & tap-to-focus on locked cameras
/// - 4 unified tabs right beside the preview: Fuentes, Escenas, Vínculos, Salida
///   (including live vertical Stream, Record, Backtrack/Clip, framing & 3D perspective).
class VerticalEditor extends StatefulWidget {
  const VerticalEditor({
    super.key,
    required this.bridge,
    required this.palette,
    required this.scene,
    this.initialTab,
  });

  final ObsBridge bridge;
  final ObsThemePalette palette;
  final String scene;
  final int? initialTab;

  @override
  State<VerticalEditor> createState() => _VerticalEditorState();
}

class _VerticalEditorState extends State<VerticalEditor>
    with WidgetsBindingObserver, SingleTickerProviderStateMixin {
  late final TabController _tabs;
  final _newSceneCtrl = TextEditingController();

  ObsVerticalStreamState? _vState;
  String _scene = '';
  List<ObsSourceItem> _layers = [];
  List<String> _inputs = [];
  int? _selected;
  int? _texture;
  int _guideMode = 0; // 0 = off, 1 = 80% safe box, 2 = TikTok/Reels/Shorts
  bool _loading = true;
  bool _busy = false;
  int _generation = 0;
  int _detailRequest = 0;
  int _stateRequest = 0;
  Timer? _pollTimer;

  bool get _isIndependentScene =>
      _scene.isNotEmpty &&
      (_vState == null || _vState!.independent.contains(_scene));

  @override
  void initState() {
    super.initState();
    _scene = widget.scene;
    final startTab = widget.initialTab ?? (_scene.isNotEmpty ? 0 : 1);
    _tabs = TabController(
      length: 4,
      vsync: this,
      initialIndex: startTab.clamp(0, 3),
    );
    WidgetsBinding.instance.addObserver(this);
    _reloadAll(reattach: true);
  }

  Future<void> _reloadAll({bool reattach = false, bool newest = false}) async {
    final req = ++_stateRequest;
    final ms = await widget.bridge.getMultistream();
    if (!mounted || req != _stateRequest) return;
    final v = ms.vertical;
    String nextScene = _scene;
    if (nextScene.isNotEmpty && !v.sceneChoices.contains(nextScene)) {
      nextScene = v.resolved;
      reattach = true;
    }
    setState(() {
      _vState = v;
      _scene = nextScene;
    });
    _schedulePoll(v);
    if (reattach || _texture == null) {
      await _attach();
    } else if (_isIndependentScene) {
      await _loadDetails(newest: newest);
    }
  }

  void _schedulePoll(ObsVerticalStreamState v) {
    _pollTimer?.cancel();
    if (v.active || v.reconnecting || v.recording || v.backtrack) {
      _pollTimer = Timer(const Duration(seconds: 2), () {
        if (mounted) unawaited(_pollStatusOnly());
      });
    }
  }

  Future<void> _pollStatusOnly() async {
    final req = ++_stateRequest;
    final ms = await widget.bridge.getMultistream();
    if (!mounted || req != _stateRequest) return;
    setState(() => _vState = ms.vertical);
    _schedulePoll(ms.vertical);
  }

  Future<void> _attach() async {
    final generation = ++_generation;
    if (mounted) setState(() => _loading = true);
    final id = await widget.bridge.attachStudioPreview(
      width: 450,
      height: 800,
      verticalScene: _scene,
    );
    if (!mounted || generation != _generation) return;
    setState(() {
      _texture = id;
      _loading = false;
    });
    if (_isIndependentScene) {
      await _loadDetails();
    } else {
      setState(() {
        _layers = const [];
        _selected = null;
      });
    }
  }

  Future<void> _switchScene(String target, {int? jumpToTab}) async {
    if (jumpToTab != null) _tabs.animateTo(jumpToTab.clamp(0, 3));
    if (_scene == target && _texture != null) {
      if (_isIndependentScene) await _loadDetails();
      return;
    }
    setState(() {
      _scene = target;
      _selected = null;
      _layers = const [];
    });
    await _attach();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      if (_vState != null) _schedulePoll(_vState!);
      if (_texture == null) unawaited(_attach());
    } else if (state == AppLifecycleState.paused) {
      _pollTimer?.cancel();
      _pollTimer = null;
      _generation++;
      setState(() {
        _texture = null;
        _loading = true;
      });
      unawaited(widget.bridge.detachStudioPreview());
    }
  }

  @override
  void dispose() {
    _pollTimer?.cancel();
    _newSceneCtrl.dispose();
    _tabs.dispose();
    WidgetsBinding.instance.removeObserver(this);
    // Parent owns preview slot and detaches cleanly before restoring main studio.
    super.dispose();
  }

  Future<Map<String, dynamic>> _callLayer(
    String action, [
    Map<String, dynamic> data = const {},
  ]) async {
    final result = await widget.bridge.sceneSourceAction({
      'action': action,
      'verticalScene': _scene,
      ...data,
    });
    if (mounted && result['ok'] != true) {
      final rawErr = result['error'] as String?;
      _snack(
        rawErr != null
            ? trDynamic(rawErr)
            : tr('No se pudo editar la capa vertical.'),
        error: true,
      );
    }
    return result;
  }

  Future<bool> _runVertical(
    String action, [
    Map<String, dynamic> data = const {},
    bool reattachPreview = false,
  ]) async {
    if (!mounted || _busy) return false;
    setState(() => _busy = true);
    try {
      final result = await widget.bridge.multistreamAction({
        'action': action,
        ...data,
      });
      if (!mounted) return false;
      if (!result.ok || action == 'clip_vertical') {
        _snack(
          result.ok
              ? tr('Se solicitó guardar el clip vertical 9:16.')
              : result.error.isEmpty
              ? tr('No se pudo completar la operación vertical.')
              : trDynamic(result.error),
          error: !result.ok,
        );
      }
      await _reloadAll(reattach: reattachPreview);
      return result.ok;
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  void _snack(String msg, {bool error = false}) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(msg),
        backgroundColor: error ? widget.palette.liveRed : null,
      ),
    );
  }

  Future<void> _loadDetails({bool newest = false}) async {
    if (!_isIndependentScene) return;
    final request = ++_detailRequest;
    final result = await _callLayer('vertical_details');
    if (!mounted || request != _detailRequest || result['ok'] != true) return;
    setState(() {
      _layers = (result['sources'] as List? ?? const [])
          .whereType<Map<String, dynamic>>()
          .map(ObsSourceItem.fromJson)
          .toList();
      _inputs =
          (result['inputs'] as List? ?? const []).whereType<String>().toList()
            ..sort();
      if (newest || !_layers.any((l) => l.id == _selected)) {
        _selected = _layers.lastOrNull?.id;
      }
    });
  }

  Future<void> _changeLayer(String action, Map<String, dynamic> data) async {
    final result = await _callLayer(action, data);
    if (!mounted || result['ok'] != true) return;
    if (result['id'] is int) _selected = result['id'];
    if (data['save'] != false) await _loadDetails(newest: action == 'add_source');
  }

  Future<void> _properties(String name) async {
    await showDynamicPropertiesSheet(
      context: context,
      bridge: widget.bridge,
      palette: widget.palette,
      sourceName: name,
    );
    if (mounted) await _loadDetails();
  }

  Future<void> _addSource() async {
    final name = await showAddSourceSheet(
      context: context,
      bridge: widget.bridge,
      palette: widget.palette,
      verticalScene: _scene,
    );
    if (!mounted || name == null) return;
    await _loadDetails(newest: true);
    if (mounted) await _properties(name);
  }

  Future<void> _reuseSource() async {
    final name = await showDialog<String>(
      context: context,
      builder: (ctx) => SimpleDialog(
        title: Text(tr('Usar fuente existente')),
        children: [
          for (final name in _inputs)
            SimpleDialogOption(
              onPressed: () => Navigator.pop(ctx, name),
              child: Text(name),
            ),
        ],
      ),
    );
    if (name != null && mounted) {
      await _changeLayer('add_source', {'existing': name});
    }
  }

  Future<void> _removeLayer(ObsSourceItem item) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(
          tr('¿Quitar {name} de este diseño 9:16?', {'name': item.name}),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: Text(tr('Cancelar')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(tr('Quitar')),
          ),
        ],
      ),
    );
    if (confirmed == true && mounted) {
      await _changeLayer('remove_source', {'id': item.id});
    }
  }

  Future<void> _createScene({
    String sourceScene = '',
    bool fromProgram = false,
    String? prefilledName,
  }) async {
    String? raw = prefilledName?.trim();
    if (raw == null || raw.isEmpty) {
      raw = await showDialog<String>(
        context: context,
        builder: (_) => ObsTextPromptDialog(
          title: fromProgram
              ? tr('Copiar Programa a 9:16')
              : sourceScene.isEmpty
              ? tr('Nueva escena vertical 9:16')
              : tr('Duplicar escena 9:16'),
          labelText: tr('Nombre de la escena 9:16'),
          initialValue: sourceScene.isEmpty
              ? ''
              : tr('{name} copia', {'name': _verticalLabel(sourceScene)}),
          confirmLabel: tr('Crear'),
        ),
      );
    }
    if (raw == null || raw.trim().isEmpty) return;
    final clean = raw.trim();
    final full = clean.startsWith('[V] ') ? clean : '[V] $clean';
    final ok = await _runVertical('layout_create', {
      'name': clean,
      if (sourceScene.isNotEmpty) 'scene': sourceScene,
      if (fromProgram) 'program': true,
    });
    if (ok && mounted) {
      _newSceneCtrl.clear();
      await _switchScene(full, jumpToTab: 0);
    }
  }

  Future<void> _renameScene(String scene) async {
    final name = await showDialog<String>(
      context: context,
      builder: (_) => ObsTextPromptDialog(
        title: tr('Renombrar escena vertical'),
        labelText: tr('Nuevo nombre'),
        initialValue: _verticalLabel(scene),
        confirmLabel: tr('Guardar'),
      ),
    );
    if (name == null || name.trim().isEmpty) return;
    final clean = name.trim();
    final full = clean.startsWith('[V] ') ? clean : '[V] $clean';
    final wasCurrent = _scene == scene;
    final ok = await _runVertical('layout_rename', {
      'scene': scene,
      'name': clean,
    });
    if (ok && wasCurrent && mounted) {
      await _switchScene(full);
    }
  }

  Future<void> _deleteScene(String scene) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(tr('¿Eliminar {name}?', {'name': _verticalLabel(scene)})),
        content: Text(
          tr(
            'También se quitarán sus vínculos. Las fuentes compartidas seguirán intactas en el resto de escenas.',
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
    if (confirmed != true) return;
    final wasCurrent = _scene == scene;
    await _runVertical('layout_delete', {'scene': scene}, wasCurrent);
  }

  Future<void> _editVerticalOutputSettings() async {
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
    if (mounted) await _reloadAll(reattach: _scene.isEmpty);
  }

  Future<void> _numbersDialog(ObsSourceItem item, bool perspective) async {
    final values = <String, double>{};
    final fields = <String, (String, double, double)>{};
    var enabled = true;
    if (perspective) {
      final data = await _callLayer('vertical_perspective', {'id': item.id});
      if (!mounted || data['ok'] != true) return;
      fields.addAll({
        'pitch': (tr('Inclinación X'), -65, 65),
        'yaw': (tr('Giro Y'), -65, 65),
        'roll': (tr('Rotación Z'), -180, 180),
        'zoom': (tr('Escala %'), 25, 175),
      });
      for (final key in fields.keys) {
        values[key] = (data[key] as num).toDouble();
      }
      enabled = data['enabled'] == true;
    } else {
      fields.addAll({
        'posX': (tr('Posición X'), -3840, 3840),
        'posY': (tr('Posición Y'), -4320, 4320),
        'rot': (tr('Rotación'), -360, 360),
      });
      values.addAll({'posX': item.posX, 'posY': item.posY, 'rot': item.rot});
      if (item.boundsType != 0) {
        fields.addAll({
          'boundsW': (tr('Ancho'), 16, 7680),
          'boundsH': (tr('Alto'), 16, 4320),
        });
        values.addAll({'boundsW': item.boundsW, 'boundsH': item.boundsH});
      } else {
        fields.addAll({
          'scaleX': (tr('Escala X'), -20, 20),
          'scaleY': (tr('Escala Y'), -20, 20),
        });
        values.addAll({'scaleX': item.scaleX, 'scaleY': item.scaleY});
      }
    }
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (_, update) => AlertDialog(
          scrollable: true,
          title: Text(
            perspective ? tr('Perspectiva 3D') : tr('Encuadre numérico'),
          ),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (perspective)
                SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  title: Text(tr('Activar')),
                  value: enabled,
                  onChanged: (v) => update(() => enabled = v),
                ),
              for (final field in fields.entries)
                Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: TextFormField(
                    initialValue: values[field.key]!.toStringAsFixed(2),
                    keyboardType: const TextInputType.numberWithOptions(
                      decimal: true,
                      signed: true,
                    ),
                    decoration: InputDecoration(labelText: field.value.$1),
                    onChanged: (text) {
                      final value = double.tryParse(text.replaceAll(',', '.'));
                      if (value != null && value.isFinite) {
                        values[field.key] = value.clamp(
                          field.value.$2,
                          field.value.$3,
                        );
                      }
                    },
                  ),
                ),
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: Text(tr('Cancelar')),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(tr('Aplicar')),
            ),
          ],
        ),
      ),
    );
    if (confirmed == true && mounted) {
      await _changeLayer(perspective ? 'vertical_perspective' : 'transform_set', {
        'id': item.id,
        if (perspective) 'enabled': enabled,
        ...values,
      });
    }
  }

  // ---------------------------------------------------------------------------
  // LIVE 9:16 GPU PREVIEW WITH SAFE GUIDES & TOUCH INTERACTION
  // ---------------------------------------------------------------------------
  Widget _preview({bool interactive = true}) {
    final v = _vState;
    final streaming = v != null && (v.active || v.reconnecting);
    final isLiveOutput =
        _scene.isEmpty || (v != null && v.resolved == _scene);
    final bannerLabel = _scene.isEmpty
        ? tr('SALIDA 9:16 · {name}', {
            'name': v == null || v.resolved.isEmpty
                ? tr('Programa')
                : _verticalLabel(v.resolved),
          })
        : isLiveOutput
        ? tr('EN SALIDA · {name}', {'name': _verticalLabel(_scene)})
        : tr('VISTA PREVIA · {name}', {'name': _verticalLabel(_scene)});

    return Padding(
      padding: const EdgeInsets.all(6),
      child: Center(
        child: AspectRatio(
          aspectRatio: 9 / 16,
          child: ClipRRect(
            borderRadius: BorderRadius.circular(10),
            child: DecoratedBox(
              decoration: BoxDecoration(
                color: Colors.black,
                border: Border.all(
                  color: streaming
                      ? widget.palette.liveRed
                      : widget.palette.borderStrong,
                  width: streaming ? 1.8 : 1.0,
                ),
                borderRadius: BorderRadius.circular(10),
              ),
              child: Stack(
                fit: StackFit.expand,
                children: [
                  if (_texture != null)
                    RepaintBoundary(
                      child: Texture(
                        textureId: _texture!,
                        filterQuality: FilterQuality.low,
                      ),
                    )
                  else if (_loading)
                    const Center(child: CircularProgressIndicator())
                  else
                    Center(
                      child: TextButton.icon(
                        onPressed: _attach,
                        icon: const Icon(Icons.refresh_rounded, size: 18),
                        label: Text(tr('Reintentar vista previa')),
                      ),
                    ),
                  if (_guideMode >= 1)
                    IgnorePointer(
                      child: _guideMode == 1
                          ? Center(
                              child: FractionallySizedBox(
                                widthFactor: .8,
                                heightFactor: .8,
                                child: DecoratedBox(
                                  decoration: BoxDecoration(
                                    border: Border.all(
                                      color: Colors.white70,
                                      width: 1.2,
                                    ),
                                  ),
                                ),
                              ),
                            )
                          : _buildSocialSafeOverlay(),
                    ),
                  if (_isIndependentScene && interactive && _texture != null)
                    CanvasTransformOverlay(
                      sources: _layers,
                      baseW: 720,
                      baseH: 1280,
                      selectedId: _selected,
                      onSelect: (id) => setState(() => _selected = id),
                      onTransformDelta: (id, dx, dy, scale, save) =>
                          _changeLayer('transform_delta', {
                            'id': id,
                            'dx': dx,
                            'dy': dy,
                            'scaleFactor': scale,
                            'save': save,
                          }),
                      onCameraZoom: (id, zoom, save) =>
                          _changeLayer('camera_zoom', {
                            'id': id,
                            'zoom': zoom,
                            'save': save,
                          }),
                      onCameraFocus: (id, nx, ny) =>
                          widget.bridge.focusCamera(nx, ny),
                    ),
                  // Top live overlay status badges
                  Positioned(
                    left: 6,
                    right: 6,
                    top: 6,
                    child: IgnorePointer(
                      child: Wrap(
                        spacing: 4,
                        runSpacing: 4,
                        children: [
                          _overlayPill(
                            bannerLabel,
                            isLiveOutput
                                ? widget.palette.primaryLight
                                : Colors.white70,
                          ),
                          if (streaming)
                            _overlayPill(
                              v.reconnecting
                                  ? tr('RECONECTANDO')
                                  : tr('● EN VIVO'),
                              widget.palette.liveRed,
                            ),
                          if (v?.recording == true)
                            _overlayPill(
                              tr('● REC'),
                              const Color(0xFFF59E0B),
                            ),
                          if (v?.backtrack == true)
                            _overlayPill(
                              '↺ ${v!.stats["backtrack_buffered"] ?? 0}s',
                              const Color(0xFF22C55E),
                            ),
                        ],
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _overlayPill(String text, Color accent) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
    decoration: BoxDecoration(
      color: const Color(0xC8090D16),
      borderRadius: BorderRadius.circular(8),
      border: Border.all(color: accent.withValues(alpha: 0.7)),
    ),
    child: Text(
      text,
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: TextStyle(
        color: accent,
        fontSize: 9.5,
        fontWeight: FontWeight.w800,
      ),
    ),
  );

  /// TikTok / Instagram Reels / YouTube Shorts safe-area mask overlay.
  Widget _buildSocialSafeOverlay() {
    return Stack(
      children: [
        // Top header bar danger zone (12%)
        Align(
          alignment: Alignment.topCenter,
          child: FractionallySizedBox(
            heightFactor: 0.12,
            widthFactor: 1.0,
            child: ColoredBox(color: const Color(0x44EF4444)),
          ),
        ),
        // Bottom caption / username danger zone (22%)
        Align(
          alignment: Alignment.bottomCenter,
          child: FractionallySizedBox(
            heightFactor: 0.22,
            widthFactor: 1.0,
            child: ColoredBox(color: const Color(0x44EF4444)),
          ),
        ),
        // Right reaction icons column danger zone (16% wide, middle-lower)
        Align(
          alignment: Alignment.centerRight,
          child: FractionallySizedBox(
            widthFactor: 0.16,
            heightFactor: 0.50,
            child: ColoredBox(color: const Color(0x44F59E0B)),
          ),
        ),
        // Inner safe box outline
        Positioned.fill(
          child: FractionallySizedBox(
            widthFactor: 0.84,
            heightFactor: 0.66,
            alignment: const Alignment(-0.4, -0.15),
            child: DecoratedBox(
              decoration: BoxDecoration(
                border: Border.all(color: const Color(0xCC22C55E), width: 1.2),
              ),
            ),
          ),
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 0: FUENTES (CAPAS 9:16 + RECORTE + ENCUADRE + PERSPECTIVA 3D)
  // ---------------------------------------------------------------------------
  Widget _toolsForLayer(ObsSourceItem item) {
    final id = item.id;
    return Wrap(
      spacing: 4,
      runSpacing: 4,
      children: [
        if (!item.locked) ...[
          ActionChip(
            avatar: const Icon(Icons.crop_rounded, size: 15),
            label: Text(tr('Recortar')),
            onPressed: () => showTouchCropEditor(
              context: context,
              bridge: widget.bridge,
              palette: widget.palette,
              source: item,
              scene: _scene,
              vertical: true,
              onUpdated: _loadDetails,
              preview: _preview(interactive: false),
            ),
          ),
          ActionChip(
            avatar: const Icon(Icons.straighten_rounded, size: 15),
            label: Text(tr('Encuadre')),
            onPressed: () => _numbersDialog(item, false),
          ),
          for (final preset in [
            ('center', tr('Centrar')),
            ('fit', tr('Ajustar')),
            ('stretch', tr('Estirar')),
            ('rot90', tr('Girar 90°')),
            ('flip_h', tr('Espejo H')),
            ('flip_v', tr('Espejo V')),
            ('reset', tr('Restablecer')),
          ])
            ActionChip(
              label: Text(preset.$2),
              onPressed: () => _changeLayer('transform_preset', {
                'id': id,
                'preset': preset.$1,
              }),
            ),
          ActionChip(
            avatar: const Icon(Icons.view_in_ar_rounded, size: 15),
            label: Text(tr('Perspectiva 3D')),
            onPressed: () => _numbersDialog(item, true),
          ),
        ],
        for (final dir in [('up', tr('Subir')), ('down', tr('Bajar'))])
          ActionChip(
            label: Text(dir.$2),
            onPressed: () => _changeLayer('move_source_order', {
              'id': id,
              'direction': dir.$1,
            }),
          ),
        ActionChip(
          avatar: const Icon(Icons.tune_rounded, size: 15),
          label: Text(tr('Propiedades')),
          onPressed: () => _properties(item.name),
        ),
        ActionChip(
          avatar: const Icon(Icons.auto_fix_high_rounded, size: 15),
          label: Text(tr('Filtros')),
          onPressed: () => showSourceFiltersSheet(
            context: context,
            bridge: widget.bridge,
            palette: widget.palette,
            sourceName: item.name,
          ),
        ),
        ActionChip(
          avatar: Icon(
            Icons.delete_outline_rounded,
            size: 15,
            color: widget.palette.liveRed,
          ),
          label: Text(tr('Quitar')),
          onPressed: () => _removeLayer(item),
        ),
      ],
    );
  }

  Widget _buildSourcesTab() {
    if (!_isIndependentScene) {
      final v = _vState;
      return ListView(
        padding: const EdgeInsets.all(12),
        children: [
          Card(
            child: Padding(
              padding: const EdgeInsets.all(12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    tr('Estás viendo la salida automática 9:16'),
                    style: const TextStyle(
                      fontWeight: FontWeight.w800,
                      fontSize: 13.5,
                    ),
                  ),
                  const SizedBox(height: 6),
                  Text(
                    tr(
                      'Para agregar, mover, recortar o aplicar Perspectiva 3D a fuentes independientes 9:16, elegí una escena vertical o creá una nueva copia desde Programa.',
                    ),
                    style: TextStyle(fontSize: 12, color: widget.palette.textMuted),
                  ),
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 8,
                    runSpacing: 6,
                    children: [
                      FilledButton.icon(
                        onPressed: () => _createScene(fromProgram: true),
                        icon: const Icon(Icons.copy_rounded, size: 16),
                        label: Text(tr('Copiar Programa a 9:16')),
                      ),
                      OutlinedButton.icon(
                        onPressed: () => _createScene(),
                        icon: const Icon(Icons.add_rounded, size: 16),
                        label: Text(tr('Nueva escena vacía')),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
          if (v != null && v.independent.isNotEmpty) ...[
            const SizedBox(height: 10),
            Text(
              tr('O tocá una escena vertical para editar sus fuentes:'),
              style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w700),
            ),
            const SizedBox(height: 6),
            for (final sc in v.independent)
              ListTile(
                dense: true,
                leading: const Icon(Icons.layers_outlined, size: 18),
                title: Text(_verticalLabel(sc)),
                trailing: const Icon(Icons.edit_outlined, size: 17),
                onTap: () => _switchScene(sc),
              ),
          ],
        ],
      );
    }

    final item = _layers.where((layer) => layer.id == _selected).firstOrNull;
    return ListView(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
      children: [
        Wrap(
          spacing: 8,
          runSpacing: 6,
          children: [
            FilledButton.icon(
              key: const ValueKey('vertical-add-source'),
              onPressed: _addSource,
              icon: const Icon(Icons.add_rounded, size: 16),
              label: Text(tr('Nueva fuente')),
            ),
            OutlinedButton.icon(
              key: const ValueKey('vertical-reuse-source'),
              onPressed: _inputs.isEmpty ? null : _reuseSource,
              icon: const Icon(Icons.link_rounded, size: 16),
              label: Text(tr('Usar existente')),
            ),
          ],
        ),
        if (_layers.isEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 12),
            child: Text(
              tr(
                'Agregá una fuente (cámara, VLC, texto, imagen…) para empezar.',
              ),
            ),
          ),
        for (final layer in _layers.reversed)
          ListTile(
            contentPadding: EdgeInsets.zero,
            dense: true,
            selected: layer.id == _selected,
            selectedTileColor: widget.palette.primaryLight.withValues(alpha: .14),
            onTap: () => setState(() => _selected = layer.id),
            title: Text(layer.name, overflow: TextOverflow.ellipsis),
            leading: IconButton(
              tooltip: layer.visible ? tr('Ocultar') : tr('Mostrar'),
              onPressed: () => _changeLayer('set_source_visible', {
                'id': layer.id,
                'visible': !layer.visible,
              }),
              icon: Icon(
                layer.visible ? Icons.visibility : Icons.visibility_off,
                size: 19,
              ),
            ),
            trailing: IconButton(
              tooltip: layer.locked ? tr('Desbloquear') : tr('Bloquear'),
              onPressed: () => _changeLayer('set_source_locked', {
                'id': layer.id,
                'locked': !layer.locked,
              }),
              icon: Icon(layer.locked ? Icons.lock : Icons.lock_open, size: 19),
            ),
          ),
        if (item != null) ...[
          const Divider(height: 12),
          if (!item.locked)
            Row(
              children: [
                IconButton(
                  tooltip: tr('Reducir'),
                  onPressed: () => _changeLayer('transform_delta', {
                    'id': item.id,
                    'scaleFactor': .9,
                    'save': true,
                  }),
                  icon: const Icon(Icons.remove_circle_outline_rounded),
                ),
                Expanded(
                  child: Text(
                    tr('Ancho {pct} % · Arrastrá sobre el 9:16', {
                      'pct': (item.w / 7.2).round(),
                    }),
                    textAlign: TextAlign.center,
                    style: const TextStyle(fontSize: 11.5),
                  ),
                ),
                IconButton(
                  tooltip: tr('Ampliar'),
                  onPressed: () => _changeLayer('transform_delta', {
                    'id': item.id,
                    'scaleFactor': 1.1,
                    'save': true,
                  }),
                  icon: const Icon(Icons.add_circle_outline_rounded),
                ),
              ],
            ),
          _toolsForLayer(item),
        ],
        Padding(
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: Text(
            tr(
              'El encuadre y visibilidad son independientes del lienzo horizontal. Si la cámara está bloqueada, podés pellizcar para zoom y tocar para enfocar.',
            ),
            style: TextStyle(fontSize: 11.5, color: widget.palette.textMuted),
          ),
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 1: ESCENAS 9:16 (VISUALIZAR EN VIVO, CREAR, DUPLICAR, ACTIVAR, ORDENAR)
  // ---------------------------------------------------------------------------
  Widget _buildScenesTab() {
    final v = _vState;
    if (v == null) return const Center(child: CircularProgressIndicator());
    return ListView(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
      children: [
        TextField(
          key: const ValueKey('vertical-new-scene-field'),
          controller: _newSceneCtrl,
          decoration: InputDecoration(
            isDense: true,
            labelText: tr('Nombre nueva escena vertical (ej. Cámara)'),
            border: const OutlineInputBorder(),
          ),
        ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 6,
          children: [
            FilledButton.icon(
              key: const ValueKey('vertical-create-empty'),
              onPressed: () => _createScene(prefilledName: _newSceneCtrl.text),
              icon: const Icon(Icons.add_rounded, size: 17),
              label: Text(tr('Crear vacía')),
            ),
            OutlinedButton.icon(
              key: const ValueKey('vertical-copy-program'),
              onPressed: () => _createScene(
                fromProgram: true,
                prefilledName: _newSceneCtrl.text,
              ),
              icon: const Icon(Icons.copy_rounded, size: 16),
              label: Text(tr('Copiar Programa')),
            ),
          ],
        ),
        const SizedBox(height: 8),
        if (v.sceneChoices.isEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 10),
            child: Text(
              tr(
                'Aún no hay escenas 9:16. Creá una vacía o copiá las capas de Programa horizontal.',
              ),
              style: TextStyle(fontSize: 12.5, color: widget.palette.textMuted),
            ),
          ),
        for (final sc in v.sceneChoices)
          _buildVerticalSceneCard(v, sc),
        const SizedBox(height: 6),
        OutlinedButton.icon(
          onPressed: () async {
            await _runVertical('save_vertical', {'fit': 1}, _scene.isEmpty);
            await _switchScene('');
          },
          icon: const Icon(Icons.center_focus_strong_rounded, size: 17),
          label: Text(tr('Usar Programa (sin escena 9:16 fija)')),
        ),
      ],
    );
  }

  Widget _buildVerticalSceneCard(ObsVerticalStreamState v, String scene) {
    final editable = v.independent.contains(scene);
    final isOutput = v.resolved == scene;
    final isPreviewed = _scene == scene;
    return Card(
      margin: const EdgeInsets.symmetric(vertical: 4),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(10),
        side: BorderSide(
          color: isPreviewed
              ? widget.palette.primaryLight
              : isOutput
              ? const Color(0xFF22C55E).withValues(alpha: 0.7)
              : widget.palette.border,
          width: isPreviewed ? 1.5 : 1.0,
        ),
      ),
      child: InkWell(
        borderRadius: BorderRadius.circular(10),
        onTap: () => _switchScene(scene),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(10, 6, 4, 6),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(
                    isOutput
                        ? Icons.sensors_rounded
                        : isPreviewed
                        ? Icons.visibility_rounded
                        : Icons.layers_outlined,
                    size: 18,
                    color: isOutput
                        ? const Color(0xFF22C55E)
                        : isPreviewed
                        ? widget.palette.primaryLight
                        : widget.palette.textMuted,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      isOutput
                          ? tr('EN SALIDA · {name}', {
                              'name': _verticalLabel(scene),
                            })
                          : _verticalLabel(scene),
                      style: const TextStyle(
                        fontWeight: FontWeight.w800,
                        fontSize: 13,
                      ),
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  PopupMenuButton<String>(
                    tooltip: tr('Opciones de {name}', {
                      'name': _verticalLabel(scene),
                    }),
                    onSelected: (action) async {
                      switch (action) {
                        case 'copy':
                          await _createScene(sourceScene: scene);
                        case 'rename':
                          await _renameScene(scene);
                        case 'delete':
                          await _deleteScene(scene);
                        case 'up':
                        case 'down':
                          await _runVertical('layout_move', {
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
              Wrap(
                spacing: 4,
                children: [
                  if (editable)
                    TextButton.icon(
                      onPressed: () => _switchScene(scene, jumpToTab: 0),
                      icon: const Icon(Icons.edit_outlined, size: 15),
                      label: Text(
                        tr('Ajustar fuentes'),
                        style: const TextStyle(fontSize: 11.5),
                      ),
                    ),
                  TextButton(
                    onPressed: !v.linked && isOutput
                        ? null
                        : () => _runVertical('save_vertical', {'scene': scene}, _scene.isEmpty),
                    child: Text(
                      !v.linked && isOutput ? tr('Activa') : tr('Activar'),
                      style: const TextStyle(fontSize: 11.5),
                    ),
                  ),
                  if (v.program.isNotEmpty)
                    TextButton(
                      onPressed: () => _runVertical('layout_link', {
                        'main': v.program,
                        'scene': scene,
                      }),
                      child: Text(
                        tr('Vincular a Programa'),
                        style: const TextStyle(fontSize: 11.5),
                      ),
                    ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 2: VÍNCULOS HORIZONTAL -> VERTICAL
  // ---------------------------------------------------------------------------
  Widget _buildLinksTab() {
    final v = _vState;
    if (v == null) return const Center(child: CircularProgressIndicator());
    return ListView(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
      children: [
        SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: Text(tr('Seguir vínculos al cambiar Programa')),
          subtitle: Text(
            tr('Programa actual · {program}', {'program': v.program}),
          ),
          value: v.linked,
          onChanged: (on) => _runVertical('save_vertical', {'fit': on ? 4 : 1}, _scene.isEmpty),
        ),
        Text(
          tr(
            'Al cambiar tu escena horizontal en Programa, la salida 9:16 cambia automáticamente al diseño asignado.',
          ),
          style: TextStyle(fontSize: 12, color: widget.palette.textMuted),
        ),
        for (final main in v.mainScenes)
          Padding(
            padding: const EdgeInsets.only(top: 12),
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
                    child: Text(
                      _verticalLabel(name),
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
              ],
              onChanged: (link) {
                if (link == null) return;
                _runVertical('layout_link', {
                  'main': main,
                  if (link == '__UNLINKED__') 'hold': true,
                  if (v.sceneChoices.contains(link)) 'scene': link,
                }, _scene.isEmpty);
              },
            ),
          ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 3: SALIDA 9:16 (ENCUADRE, EMISIÓN, GRABACIÓN Y BACKTRACK)
  // ---------------------------------------------------------------------------
  Widget _framingSlider(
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
            width: 94,
            child: Text(title, style: const TextStyle(fontSize: 12)),
          ),
          Expanded(
            child: Slider(
              value: current,
              min: min.toDouble(),
              max: max.toDouble(),
              divisions: max - min,
              onChanged: (n) => setLocal(() => current = n),
              onChangeEnd: (n) => _runVertical(
                'save_vertical',
                {key: n.round()},
                _scene.isEmpty,
              ),
            ),
          ),
          SizedBox(
            width: 36,
            child: Text('${current.round()}', style: const TextStyle(fontSize: 12)),
          ),
        ],
      ),
    );
  }

  Widget _buildOutputTab() {
    final v = _vState;
    if (v == null) return const Center(child: CircularProgressIndicator());
    final streaming = v.active || v.reconnecting;
    final resolution = v.res == 1 ? '1080 × 1920' : '720 × 1280';
    final index = v.sceneChoices.indexOf(v.scene);
    final fit = index >= 0 && v.fit == 1 ? -index - 1 : v.fit;

    return ListView(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
      children: [
        // Stream / Record / Configure actions
        Row(
          children: [
            Expanded(
              child: Text(
                '$resolution · ${v.bitrate} kbps',
                style: TextStyle(
                  fontWeight: FontWeight.w800,
                  color: widget.palette.primaryLight,
                  fontSize: 12.5,
                ),
              ),
            ),
            TextButton.icon(
              onPressed: _editVerticalOutputSettings,
              icon: const Icon(Icons.tune_rounded, size: 16),
              label: Text(tr('Configurar')),
            ),
          ],
        ),
        Wrap(
          spacing: 8,
          runSpacing: 6,
          children: [
            FilledButton.icon(
              key: const ValueKey('vertical-studio-stream-btn'),
              style: streaming
                  ? FilledButton.styleFrom(
                      backgroundColor: widget.palette.liveRed,
                    )
                  : null,
              onPressed: streaming || v.configured
                  ? () => _runVertical(
                      streaming ? 'stop_vertical' : 'start_vertical',
                    )
                  : _editVerticalOutputSettings,
              icon: Icon(
                streaming ? Icons.stop_rounded : Icons.sensors_rounded,
                size: 17,
              ),
              label: Text(
                streaming
                    ? tr('Detener emisión 9:16')
                    : v.configured
                    ? tr('Transmitir 9:16')
                    : tr('Configurar emisión'),
              ),
            ),
            OutlinedButton.icon(
              key: const ValueKey('vertical-studio-record-btn'),
              onPressed: () => _runVertical(
                v.recording ? 'stop_record_vertical' : 'record_vertical',
              ),
              icon: Icon(
                v.recording ? Icons.stop_rounded : Icons.fiber_manual_record,
                size: 16,
                color: v.recording ? widget.palette.liveRed : null,
              ),
              label: Text(
                v.recording ? tr('Detener grabación') : tr('Grabar 9:16'),
              ),
            ),
          ],
        ),
        if (streaming)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: Text(
              v.reconnecting
                  ? tr('Reconectando transmisión vertical…')
                  : tr('En vivo · {frames} cuadros · {dropped} perdidos', {
                      'frames': v.stats['stream_frames'] ?? 0,
                      'dropped': v.stats['stream_dropped'] ?? 0,
                    }),
              style: TextStyle(
                fontSize: 12,
                color: widget.palette.primaryLight,
              ),
            ),
          ),
        if (v.recording)
          Padding(
            padding: const EdgeInsets.only(top: 4),
            child: Text(
              tr('Grabando 9:16 · {frames} cuadros', {
                'frames': v.stats['rec_frames'] ?? 0,
              }),
              style: const TextStyle(fontSize: 12),
            ),
          ),
        if (v.lastError.trim().isNotEmpty)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: Container(
              padding: const EdgeInsets.all(8),
              decoration: BoxDecoration(
                color: widget.palette.liveRed.withValues(alpha: 0.14),
                borderRadius: BorderRadius.circular(6),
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
        const Divider(height: 18),
        DropdownButtonFormField<int>(
          key: ValueKey((fit, v.scene)),
          initialValue: fit,
          isExpanded: true,
          decoration: InputDecoration(
            labelText: tr('Diseño de salida 9:16'),
            border: const OutlineInputBorder(),
            isDense: true,
          ),
          items: [
            for (var i = 0; i < v.sceneChoices.length; i++)
              DropdownMenuItem(
                value: -i - 1,
                child: Text(
                  tr('Escena · {name}', {
                    'name': _verticalLabel(v.sceneChoices[i]),
                  }),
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
              _runVertical(
                'save_vertical',
                {'scene': v.sceneChoices[-n - 1]},
                _scene.isEmpty,
              );
            } else {
              _runVertical('save_vertical', {'fit': n}, _scene.isEmpty);
            }
          },
        ),
        if (fit == 1 || (fit == 4 && v.resolved.isEmpty))
          _framingSlider(v, 'cropX', tr('Recorte X'), -100, 100),
        if (fit == 2 || fit == 3) ...[
          if (fit == 2)
            Row(
              children: [
                Expanded(
                  child: TextButton.icon(
                    onPressed: () async {
                      final file = await widget.bridge.pickFile(
                        extensions: const ['png', 'jpg', 'jpeg', 'webp'],
                      );
                      if (file != null) {
                        await _runVertical(
                          'save_vertical',
                          {'background': file.path, 'fit': 2},
                          _scene.isEmpty,
                        );
                      }
                    },
                    icon: const Icon(Icons.image_outlined),
                    label: Text(
                      v.background.isEmpty
                          ? tr('Elegir imagen de fondo')
                          : v.background.split('/').last,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                ),
                if (v.background.isNotEmpty)
                  IconButton(
                    tooltip: tr('Quitar fondo'),
                    onPressed: () => _runVertical(
                      'save_vertical',
                      {'background': ''},
                      _scene.isEmpty,
                    ),
                    icon: const Icon(Icons.close_rounded),
                  ),
              ],
            ),
          if (fit == 3)
            _framingSlider(v, 'blur', tr('Desenfoque'), 15, 100, 65),
          _framingSlider(v, 'posX', tr('Posición X'), -100, 100),
          _framingSlider(v, 'posY', tr('Posición Y'), -100, 100),
          _framingSlider(v, 'scale', tr('Tamaño %'), 25, 180, 100),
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
                  onPressed: () => _runVertical(
                    'save_vertical',
                    {'posX': 0, 'posY': preset.$2, 'scale': preset.$3},
                    _scene.isEmpty,
                  ),
                ),
            ],
          ),
        ],
        if (fit > 0 && (fit != 4 || v.resolved.isEmpty))
          Align(
            alignment: Alignment.centerLeft,
            child: TextButton(
              onPressed: () => _runVertical(
                'save_vertical',
                {'posX': 0, 'posY': 0, 'cropX': 0, 'scale': 100, 'blur': 65},
                _scene.isEmpty,
              ),
              child: Text(tr('Restablecer encuadre')),
            ),
          ),
        SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: Text(tr('Gráficos globales (Moscas)')),
          subtitle: Text(tr('Mostrar moscas sobre la salida 9:16')),
          value: v.showBugs,
          onChanged: (on) =>
              _runVertical('save_vertical', {'showBugs': on}, _scene.isEmpty),
        ),
        const Divider(height: 16),
        SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: Text(tr('Backtrack 9:16 (Clips instantáneos)')),
          subtitle: Text(
            v.backtrack
                ? tr('{seconds} s en memoria', {
                    'seconds': v.stats['backtrack_buffered'] ?? 0,
                  })
                : tr('Guarda los últimos segundos en vertical'),
          ),
          value: v.backtrack,
          onChanged: (on) => _runVertical(
            on ? 'backtrack_vertical' : 'stop_backtrack_vertical',
          ),
        ),
        if (!v.backtrack)
          _framingSlider(v, 'backtrackSecs', tr('Duración (s)'), 15, 120, 30),
        if (v.backtrack)
          FilledButton.tonalIcon(
            key: const ValueKey('vertical-studio-clip-btn'),
            onPressed: () => _runVertical('clip_vertical'),
            icon: const Icon(Icons.save_alt_rounded),
            label: Text(tr('Guardar clip 9:16 ahora')),
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final v = _vState;
    final streaming = v != null && (v.active || v.reconnecting);
    final guideTooltip = switch (_guideMode) {
      1 => tr('Guía: Zona segura 80% (toca para TikTok/Reels)'),
      2 => tr('Guía: TikTok / Reels / Shorts (toca para ocultar)'),
      _ => tr('Mostrar guías de zona segura'),
    };

    return Scaffold(
      backgroundColor: widget.palette.bgBase,
      appBar: AppBar(
        titleSpacing: 6,
        title: DropdownButtonHideUnderline(
          child: DropdownButton<String>(
            key: const ValueKey('vertical-scene-switcher'),
            value: (v != null && v.sceneChoices.contains(_scene)) ? _scene : '',
            isDense: true,
            isExpanded: true,
            dropdownColor: widget.palette.bgBase,
            style: TextStyle(
              color: widget.palette.text,
              fontSize: 14,
              fontWeight: FontWeight.w800,
            ),
            items: [
              DropdownMenuItem(
                value: '',
                child: Text(
                  tr('Salida en vivo 9:16'),
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              if (v != null)
                for (final sc in v.sceneChoices)
                  DropdownMenuItem(
                    value: sc,
                    child: Text(
                      '9:16 · ${_verticalLabel(sc)}',
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
            ],
            onChanged: (next) {
              if (next != null) unawaited(_switchScene(next));
            },
          ),
        ),
        actions: [
          if (v?.backtrack == true)
            IconButton(
              tooltip: tr('Guardar clip vertical 9:16'),
              onPressed: () => _runVertical('clip_vertical'),
              icon: const Icon(Icons.save_alt_rounded, color: Color(0xFF22C55E)),
            ),
          IconButton(
            key: const ValueKey('vertical-appbar-stream-toggle'),
            tooltip: streaming
                ? tr('Detener emisión 9:16')
                : tr('Transmitir 9:16'),
            onPressed: v == null
                ? null
                : (streaming || v.configured
                      ? () => _runVertical(
                          streaming ? 'stop_vertical' : 'start_vertical',
                        )
                      : _editVerticalOutputSettings),
            icon: Icon(
              streaming ? Icons.stop_circle_rounded : Icons.sensors_rounded,
              color: streaming ? widget.palette.liveRed : widget.palette.primaryLight,
            ),
          ),
          IconButton(
            key: const ValueKey('vertical-guides-toggle'),
            tooltip: guideTooltip,
            onPressed: () => setState(() => _guideMode = (_guideMode + 1) % 3),
            icon: Icon(
              _guideMode == 0
                  ? Icons.grid_off_rounded
                  : _guideMode == 1
                  ? Icons.grid_on_rounded
                  : Icons.phone_android_rounded,
              color: _guideMode == 0 ? null : const Color(0xFF22C55E),
            ),
          ),
          IconButton(
            tooltip: tr('Configurar salida vertical 9:16'),
            onPressed: _editVerticalOutputSettings,
            icon: const Icon(Icons.tune_rounded),
          ),
        ],
      ),
      body: SafeArea(
        child: AbsorbPointer(
          absorbing: _busy,
          child: LayoutBuilder(
            builder: (_, box) {
              final wide = box.maxWidth > box.maxHeight;
              final panel = Column(
                children: [
                  TabBar(
                    controller: _tabs,
                    isScrollable: false,
                    labelPadding: EdgeInsets.zero,
                    labelStyle: const TextStyle(
                      fontSize: 11.5,
                      fontWeight: FontWeight.w800,
                    ),
                    tabs: [
                      Tab(text: tr('Fuentes')),
                      Tab(text: tr('Escenas')),
                      Tab(text: tr('Vínculos')),
                      Tab(text: tr('Salida')),
                    ],
                  ),
                  Expanded(
                    child: TabBarView(
                      controller: _tabs,
                      children: [
                        _buildSourcesTab(),
                        _buildScenesTab(),
                        _buildLinksTab(),
                        _buildOutputTab(),
                      ],
                    ),
                  ),
                ],
              );
              return Flex(
                direction: wide ? Axis.horizontal : Axis.vertical,
                children: [
                  Expanded(flex: wide ? 2 : 5, child: _preview()),
                  Expanded(flex: wide ? 3 : 5, child: panel),
                ],
              );
            },
          ),
        ),
      ),
    );
  }
}
