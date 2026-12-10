// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'services/obs_bridge.dart';
import 'services/stream_platforms.dart';
import 'theme/obs_theme.dart';
import 'widgets/studio_pro_widgets.dart';
import 'widgets/studio_sheets.dart';
import 'widgets/text_prompt_dialog.dart';
import 'widgets/live_graphics_panel.dart';
import 'widgets/director_deck_sheet.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
  runApp(const ObsMobileStudioApp());
}

class ObsTransitionPreset {
  final String id;
  final String label;
  final IconData icon;
  const ObsTransitionPreset(this.id, this.label, this.icon);
}

const List<ObsTransitionPreset> kObsTransitions = [
  ObsTransitionPreset('fade_transition', 'Fundido', Icons.gradient_rounded),
  ObsTransitionPreset('cut_transition', 'Corte', Icons.content_cut_rounded),
  ObsTransitionPreset(
    'android_move_transition',
    'Move Transition',
    Icons.open_with_rounded,
  ),
  ObsTransitionPreset(
    'obs_stinger_transition',
    'Stinger (Video)',
    Icons.movie_filter_rounded,
  ),
  ObsTransitionPreset('swipe_transition', 'Deslizamiento', Icons.swipe_rounded),
  ObsTransitionPreset(
    'slide_transition',
    'Diapositiva',
    Icons.slideshow_rounded,
  ),
  ObsTransitionPreset(
    'fade_to_color_transition',
    'Desvanecer a color',
    Icons.invert_colors_rounded,
  ),
  ObsTransitionPreset(
    'wipe_transition',
    'Luma Wipe',
    Icons.blur_linear_rounded,
  ),
];

class ObsMobileStudioApp extends StatefulWidget {
  const ObsMobileStudioApp({super.key});

  @override
  State<ObsMobileStudioApp> createState() => _ObsMobileStudioAppState();
}

class _ObsMobileStudioAppState extends State<ObsMobileStudioApp> {
  ObsThemePalette _palette = kObsThemes[0];

  void _setThemeById(String id) {
    final next = obsThemeForId(id);
    if (next.id != _palette.id && mounted) {
      setState(() => _palette = next);
    }
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'OBS Studio',
      debugShowCheckedModeBanner: false,
      theme: _palette.toMaterialTheme(),
      home: StudioHomeScreen(palette: _palette, onThemeChanged: _setThemeById),
    );
  }
}

class StudioHomeScreen extends StatefulWidget {
  final ObsThemePalette palette;
  final ValueChanged<String> onThemeChanged;

  const StudioHomeScreen({
    super.key,
    required this.palette,
    required this.onThemeChanged,
  });

  @override
  State<StudioHomeScreen> createState() => _StudioHomeScreenState();
}

class _StudioHomeScreenState extends State<StudioHomeScreen>
    with WidgetsBindingObserver, SingleTickerProviderStateMixin {
  final ObsBridge _bridge = ObsBridge();
  late final TabController _tabController;

  ObsStudioState _state = const ObsStudioState();
  int? _previewTextureId;
  bool _attachingPreview = false;
  int? _studioPreviewTextureId;
  bool _attachingStudioPreview = false;
  int? _selectedSourceId;
  Map<String, ObsAudioLevel> _audioLevels = const {};
  Timer? _vuTimer;
  bool _vuBusy = false;
  bool _hasDesktopFallback = true;
  String _defaultUiMode = 'flutter';
  String _activeVtuberGesture = '';
  final _cropPreviewTexture = ValueNotifier<int?>(null);
  final Map<String, bool> _vtuberExpr = {
    'happy': false,
    'star': false,
    'gloom': false,
    'cry': false,
    'coat': false,
  };
  final Map<String, double> _draggingVolumes = {};
  Timer? _pollTimer;
  bool _pollBusy = false;
  int _extraActiveStreams = 0;

  // Shared Custom Browser Docks (Mozilla GeckoView, synced with Qt user.ini)
  List<ObsBrowserDock> _browserDocks = [];
  int _selectedDockIndex = 0;
  bool _dockExpanded = false;
  bool _modalSuspended = false;
  final GlobalKey _browserSlotKey = GlobalKey();
  final Set<int> _startedDockIds = {};

  // Safe Live Lock (Modo Directo Seguro para eventos largos)
  bool _safeLockActive = false;
  bool _safeLockPausePreview = true;
  bool _safeLockDimScreen = true;
  int _lockedPollSkip = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _tabController = TabController(length: 6, vsync: this);
    _tabController.addListener(_onTabChanged);
    _initSession();
  }

  void _onTabChanged() {
    if (!mounted) return;
    if (_tabController.index != 4 && _dockExpanded) {
      setState(() => _dockExpanded = false);
    }
    _syncVuMeterTimer();
    _scheduleBrowserDockSync();
  }

  void _syncVuMeterTimer() {
    final wantVu =
        _tabController.index == 2 && _state.connected && !_safeLockActive;
    if (wantVu && _vuTimer == null) {
      _vuTimer = Timer.periodic(
        const Duration(milliseconds: 65),
        (_) => _pollAudioLevels(),
      );
    } else if (!wantVu && _vuTimer != null) {
      _vuTimer?.cancel();
      _vuTimer = null;
    }
  }

  Future<void> _enterSafeLock() async {
    if (_safeLockActive) return;
    setState(() => _safeLockActive = true);
    _syncVuMeterTimer();
    await _bridge.browserDockSuspend(true);
    await _bridge.setSafeLockMode(locked: true, dimScreen: _safeLockDimScreen);
    if (_safeLockPausePreview) {
      await _detachPreview();
    }
  }

  Future<void> _exitSafeLock() async {
    if (!_safeLockActive) return;
    setState(() => _safeLockActive = false);
    await _bridge.setSafeLockMode(locked: false, dimScreen: false);
    if (!_modalSuspended) {
      await _bridge.browserDockSuspend(false);
      _scheduleBrowserDockSync();
    }
    unawaited(_ensurePreviewAttached());
    if (_state.studioMode) {
      unawaited(_ensureStudioPreviewAttached());
    }
    _syncVuMeterTimer();
    _showSnack('Pantalla desbloqueada');
  }

  Future<void> _updateSafeLockOptions({
    bool? pausePreview,
    bool? dimScreen,
  }) async {
    final nextPause = pausePreview ?? _safeLockPausePreview;
    final nextDim = dimScreen ?? _safeLockDimScreen;
    setState(() {
      _safeLockPausePreview = nextPause;
      _safeLockDimScreen = nextDim;
    });
    if (_safeLockActive) {
      await _bridge.setSafeLockMode(locked: true, dimScreen: nextDim);
      if (nextPause) {
        await _detachPreview();
      } else {
        unawaited(_ensurePreviewAttached());
        if (_state.studioMode) {
          unawaited(_ensureStudioPreviewAttached());
        }
      }
    }
  }

  Future<void> _pollAudioLevels() async {
    if (_vuBusy || !mounted || _tabController.index != 2) return;
    _vuBusy = true;
    try {
      final levels = await _bridge.getAudioLevels();
      if (mounted && levels.isNotEmpty) {
        setState(() => _audioLevels = levels);
      }
    } finally {
      _vuBusy = false;
    }
  }

  Future<void> _initSession() async {
    final mode = await _bridge.getDefaultUiMode();
    final hasDesktop = await _bridge.hasDesktopFallback();
    final docks = await _bridge.getBrowserDocks();
    if (mounted) {
      setState(() {
        _defaultUiMode = mode;
        _hasDesktopFallback = hasDesktop;
        _browserDocks = docks;
        if (_selectedDockIndex >= _browserDocks.length) _selectedDockIndex = 0;
      });
    }
    await _refreshState();
    _pollTimer = Timer.periodic(const Duration(milliseconds: 650), (_) {
      if (_safeLockActive) {
        _lockedPollSkip = (_lockedPollSkip + 1) % 2;
        if (_lockedPollSkip != 0) return;
      }
      _refreshState();
    });
  }

  Future<T> _withDockSuspended<T>(Future<T> Function() fn) async {
    _modalSuspended = true;
    await _bridge.browserDockSuspend(true);
    try {
      return await fn();
    } finally {
      _modalSuspended = false;
      if (!_safeLockActive) {
        await _bridge.browserDockSuspend(false);
        _scheduleBrowserDockSync();
      }
    }
  }

  void _scheduleBrowserDockSync() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _syncBrowserDockBounds();
    });
  }

  Future<void> _syncBrowserDockBounds() async {
    final bool onPanelTab =
        (_tabController.index == 4 || _dockExpanded) &&
        !_modalSuspended &&
        !_safeLockActive;
    if (!onPanelTab || _browserDocks.isEmpty) {
      for (final id in _startedDockIds) {
        await _bridge.browserDockBounds(id, 0, 0, 0, 0, false);
      }
      return;
    }
    if (_selectedDockIndex >= _browserDocks.length) {
      _selectedDockIndex = 0;
    }
    final active = _browserDocks[_selectedDockIndex];
    final activeId = active.nativeId;
    if (!_startedDockIds.contains(activeId)) {
      _startedDockIds.add(activeId);
      await _bridge.browserDockUpsert(activeId, active.url, active.desktop);
    }
    for (final id in _startedDockIds) {
      if (id != activeId) {
        await _bridge.browserDockBounds(id, 0, 0, 0, 0, false);
      }
    }
    if (!mounted) return;
    final ctx = _browserSlotKey.currentContext;
    if (ctx == null || !ctx.mounted) return;
    final box = ctx.findRenderObject() as RenderBox?;
    if (box == null || !box.hasSize || !box.attached) return;
    final topLeft = box.localToGlobal(Offset.zero);
    final mq = MediaQuery.of(context);
    final dpr = mq.devicePixelRatio;
    final visibleBottomLogical = mq.size.height - mq.viewInsets.bottom;
    final rawBottomLogical = topLeft.dy + box.size.height;
    final clampedHLogical =
        (rawBottomLogical > visibleBottomLogical
                ? visibleBottomLogical - topLeft.dy
                : box.size.height)
            .clamp(0.0, box.size.height);
    final x = (topLeft.dx * dpr).round();
    final y = (topLeft.dy * dpr).round();
    final w = (box.size.width * dpr).round();
    final h = (clampedHLogical * dpr).round();
    if (w >= 32 && h >= 32) {
      await _bridge.browserDockBounds(activeId, x, y, w, h, true);
    }
  }

  @override
  void didChangeMetrics() {
    if (_tabController.index == 4 || _dockExpanded) {
      _scheduleBrowserDockSync();
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      _ensurePreviewAttached();
      _refreshState();
    } else if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.inactive) {
      _detachPreview();
    }
  }

  Future<void> _ensurePreviewAttached() async {
    if (_previewTextureId != null ||
        _attachingPreview ||
        !_state.connected ||
        (_safeLockActive && _safeLockPausePreview)) {
      return;
    }
    _attachingPreview = true;
    try {
      final id = await _bridge.attachPreview(width: 1280, height: 720);
      if (mounted && id != null && id >= 0) {
        if (_safeLockActive && _safeLockPausePreview) {
          unawaited(_bridge.detachPreview());
        } else {
          setState(() => _previewTextureId = id);
        }
      }
    } finally {
      _attachingPreview = false;
    }
  }

  Future<void> _ensureStudioPreviewAttached() async {
    if (_studioPreviewTextureId != null ||
        _attachingStudioPreview ||
        !_state.connected ||
        !_state.studioMode ||
        (_safeLockActive && _safeLockPausePreview)) {
      return;
    }
    _attachingStudioPreview = true;
    try {
      final id = await _bridge.attachStudioPreview(width: 960, height: 540);
      if (mounted && id != null && id >= 0) {
        if (_safeLockActive && _safeLockPausePreview) {
          unawaited(_bridge.detachStudioPreview());
        } else {
          setState(() => _studioPreviewTextureId = id);
        }
      }
    } finally {
      _attachingStudioPreview = false;
    }
  }

  Future<void> _detachStudioPreview() async {
    if (_studioPreviewTextureId == null) return;
    setState(() => _studioPreviewTextureId = null);
    await _bridge.detachStudioPreview();
  }

  Future<void> _detachPreview() async {
    if (_studioPreviewTextureId != null) {
      setState(() => _studioPreviewTextureId = null);
      await _bridge.detachStudioPreview();
    }
    if (_previewTextureId == null) return;
    setState(() => _previewTextureId = null);
    await _bridge.detachPreview();
  }

  Future<void> _refreshState() async {
    if (_pollBusy || !mounted) return;
    _pollBusy = true;
    try {
      final next = await _bridge.getState();
      final ms = next.connected
          ? await _bridge.getMultistream()
          : const ObsMultistreamState();
      if (!mounted) return;
      final bool keepSel =
          _selectedSourceId != null &&
          next.sources.any((s) => s.id == _selectedSourceId);
      setState(() {
        _state = next;
        _cropPreviewTexture.value = next.studioMode
            ? _studioPreviewTextureId
            : _previewTextureId;
        _extraActiveStreams = ms.extraActiveCount;
        if (!keepSel) _selectedSourceId = null;
      });
      if (next.connected && next.theme.isNotEmpty) {
        widget.onThemeChanged(next.theme);
      }
      if (next.connected && _previewTextureId == null) {
        unawaited(_ensurePreviewAttached());
      }
      if (next.connected &&
          next.studioMode &&
          _studioPreviewTextureId == null) {
        unawaited(_ensureStudioPreviewAttached());
      } else if (!next.studioMode && _studioPreviewTextureId != null) {
        unawaited(_detachStudioPreview());
      }
      _syncVuMeterTimer();
    } finally {
      _pollBusy = false;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _pollTimer?.cancel();
    _vuTimer?.cancel();
    _tabController.dispose();
    _cropPreviewTexture.dispose();
    unawaited(_bridge.setSafeLockMode(locked: false, dimScreen: false));
    _bridge.detachStudioPreview();
    _bridge.detachPreview();
    super.dispose();
  }

  void _showSnack(String msg, {bool isError = false}) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).clearSnackBars();
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(msg),
        duration: Duration(milliseconds: isError ? 2600 : 1500),
        behavior: SnackBarBehavior.floating,
        backgroundColor: isError
            ? const Color(0xFF991B1B)
            : const Color(0xFF1E293B),
      ),
    );
  }

  Future<void> _confirmAndSwitchToDesktop() =>
      _confirmAndSwitchToMode('qt', 'Escritorio (Qt)');

  Future<void> _confirmAndSwitchToCompose() =>
      _confirmAndSwitchToMode('compose', 'Compose KMP (Nativo)');

  Future<void> _confirmAndSwitchToMode(String targetMode, String label) async {
    final outputs = await _bridge.getMultistream();
    if (!mounted) return;
    if (_state.streaming ||
        _state.recording ||
        outputs.extraActiveCount > 0 ||
        outputs.vertical.active) {
      final go = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          insetPadding: const EdgeInsets.symmetric(
            horizontal: 20,
            vertical: 12,
          ),
          backgroundColor: const Color(0xFF111827),
          title: const Text('Transmisión o grabación activa'),
          content: Text(
            'La interfaz $label corre en un proceso independiente sin Flutter. '
            'Si cambiás ahora, se detendrá la transmisión/grabación actual.\n\n'
            '¿Deseás detenerla y abrir $label?',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('Cancelar'),
            ),
            FilledButton(
              style: FilledButton.styleFrom(
                backgroundColor: const Color(0xFFDC2626),
              ),
              onPressed: () => Navigator.pop(ctx, true),
              child: Text('Detener e ir a $label'),
            ),
          ],
        ),
      );
      if (go != true) return;
    }
    try {
      final stopped = await _bridge.multistreamAction({'action': 'stop_all'});
      if (!stopped.ok) throw StateError(stopped.error);
      final state = await _bridge.getState();
      if (state.recording) {
        final recording = await _bridge.executeAction({
          'action': 'stop_record',
        });
        if (!recording.ok) throw StateError(recording.error);
      }
      if (targetMode == 'compose') {
        await _bridge.switchToCompose();
      } else {
        await _bridge.switchToDesktop();
      }
    } catch (error) {
      _showSnack('No se pudo abrir $label: $error', isError: true);
      await _ensurePreviewAttached();
    }
  }

  Future<void> _handleLiveButtonTap() async {
    await _withDockSuspended(() async {
      await showMultistreamGoLiveSheet(
        context: context,
        bridge: _bridge,
        palette: _p,
        studioState: _state,
        onStateChanged: _refreshState,
        onSnack: _showSnack,
      );
    });
  }

  Future<String?> _showTextPromptDialog({
    required String title,
    required String labelText,
    required String initialValue,
    required String confirmLabel,
  }) {
    return showDialog<String>(
      context: context,
      builder: (_) => ObsTextPromptDialog(
        title: title,
        labelText: labelText,
        initialValue: initialValue,
        confirmLabel: confirmLabel,
      ),
    );
  }

  Future<void> _promptCreateScene() async {
    await _withDockSuspended(() async {
      final profile = await showDialog<String>(
        context: context,
        builder: (ctx) => SimpleDialog(
          title: const Text('Preparar escena'),
          children: [
            const Padding(
              padding: EdgeInsets.all(16),
              child: Text(
                '1. Prepara las fuentes. 2. Configura el destino en Emisión. 3. Comprueba el video y el audio antes de iniciar. La cámara usa 720p30; se conserva el lienzo actual.',
              ),
            ),
            SimpleDialogOption(
              onPressed: () => Navigator.pop(ctx, 'camera'),
              child: const SizedBox(
                height: 48,
                child: Center(child: Text('Crear Cámara + Micrófono')),
              ),
            ),
            SimpleDialogOption(
              onPressed: () => Navigator.pop(ctx, 'screen_camera'),
              child: const SizedBox(
                height: 48,
                child: Center(
                  child: Text('Crear Pantalla + Cámara + Micrófono'),
                ),
              ),
            ),
            SimpleDialogOption(
              onPressed: () => Navigator.pop(ctx, 'empty'),
              child: const SizedBox(
                height: 48,
                child: Center(child: Text('Crear escena vacía')),
              ),
            ),
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('Cancelar'),
            ),
          ],
        ),
      );
      if (profile == null) return;
      if (profile != 'empty') {
        final result = await _bridge.sceneSourceAction({
          'action': 'prepare_mobile_profile',
          'profile': profile,
        });
        await _refreshState();
        _showSnack(
          result['ok'] == true
              ? 'Escena preparada. Revisa los permisos y configura el destino en Emisión.'
              : (result['error'] as String? ?? 'No se pudo preparar la escena'),
          isError: result['ok'] != true,
        );
        return;
      }
      final name = await _showTextPromptDialog(
        title: 'Nueva escena',
        labelText: 'Nombre de la escena',
        initialValue: 'Escena ${_state.scenes.length + 1}',
        confirmLabel: 'Crear',
      );
      if (name != null && name.isNotEmpty) {
        final res = await _bridge.sceneSourceAction({
          'action': 'create_scene',
          'name': name,
        });
        await _refreshState();
        if (res['ok'] == true) {
          _showSnack('Escena "${res['name'] ?? name}" creada');
        } else if (res['error'] is String) {
          _showSnack(res['error'] as String, isError: true);
        }
      }
    });
  }

  Future<void> _promptRenameScene(String currentName) async {
    if (currentName.isEmpty) return;
    await _withDockSuspended(() async {
      final next = await _showTextPromptDialog(
        title: 'Renombrar escena',
        labelText: 'Nuevo nombre',
        initialValue: currentName,
        confirmLabel: 'Renombrar',
      );
      if (next != null && next.isNotEmpty && next != currentName) {
        final res = await _bridge.sceneSourceAction({
          'action': 'rename_scene',
          'oldName': currentName,
          'newName': next,
        });
        await _refreshState();
        if (res['ok'] == true) {
          _showSnack('Escena renombrada a "$next"');
        } else if (res['error'] is String) {
          _showSnack(res['error'] as String, isError: true);
        }
      }
    });
  }

  Future<void> _confirmDeleteScene(String sceneName) async {
    if (sceneName.isEmpty) return;
    await _withDockSuspended(() async {
      final ok = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          insetPadding: const EdgeInsets.symmetric(
            horizontal: 20,
            vertical: 12,
          ),
          title: const Text(
            'Eliminar escena',
            style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
          ),
          content: Text('¿Seguro que querés eliminar la escena "$sceneName"?'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('Cancelar'),
            ),
            FilledButton(
              style: FilledButton.styleFrom(backgroundColor: _p.liveRed),
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('Eliminar'),
            ),
          ],
        ),
      );
      if (ok == true) {
        final res = await _bridge.sceneSourceAction({
          'action': 'delete_scene',
          'name': sceneName,
        });
        await _refreshState();
        if (res['ok'] == true) {
          _showSnack('Escena "$sceneName" eliminada');
        } else if (res['error'] is String) {
          _showSnack(res['error'] as String, isError: true);
        }
      }
    });
  }

  Future<void> _openAddSource() async {
    await _withDockSuspended(() async {
      final created = await showAddSourceSheet(
        context: context,
        bridge: _bridge,
        palette: _p,
      );
      await _refreshState();
      if (created != null && created.isNotEmpty && mounted) {
        _showSnack('Fuente "$created" agregada');
        await showDynamicPropertiesSheet(
          context: context,
          bridge: _bridge,
          palette: _p,
          sourceName: created,
        );
        await _refreshState();
      }
    });
  }

  Future<void> _openFullSettingsDialog() async {
    await _withDockSuspended(() async {
      final cfg = await _bridge.getSettings();
      if (!mounted) return;
      await Navigator.of(context).push(
        MaterialPageRoute<void>(
          fullscreenDialog: true,
          builder: (_) => ObsSettingsScreen(
            bridge: _bridge,
            palette: widget.palette,
            initialSettings: cfg,
            initialUiMode: _defaultUiMode,
            state: _state,
            hasDesktopFallback: _hasDesktopFallback,
            onUiModeChanged: (m) => setState(() => _defaultUiMode = m),
            onThemeChanged: widget.onThemeChanged,
            onSwitchDesktop: _confirmAndSwitchToDesktop,
            onSwitchCompose: _confirmAndSwitchToCompose,
            onOpenSafeLock: _enterSafeLock,
          ),
        ),
      );
      await _refreshState();
    });
  }

  ObsSourceItem? get _selectedSource {
    if (_selectedSourceId == null) return null;
    for (final s in _state.sources) {
      if (s.id == _selectedSourceId) return s;
    }
    return null;
  }

  Widget _buildSelectedTransformBar() {
    final sel = _selectedSource;
    if (sel == null) return const SizedBox.shrink();
    return CanvasTransformToolbar(
      source: sel,
      palette: _p,
      onToggleLock: () async {
        await _bridge.sceneSourceAction({
          'action': 'set_source_locked',
          'id': sel.id,
          'locked': !sel.locked,
        });
        await _refreshState();
      },
      onPreset: (preset) async {
        await _bridge.sceneSourceAction({
          'action': 'transform_preset',
          'id': sel.id,
          'preset': preset,
        });
        await _refreshState();
      },
      onFineTune: () => _withDockSuspended(() async {
        _cropPreviewTexture.value = _state.studioMode
            ? _studioPreviewTextureId
            : _previewTextureId;
        await showTransformEditorSheet(
          context: context,
          bridge: _bridge,
          palette: _p,
          source: sel,
          scene: _state.studioMode ? _state.previewScene : _state.activeScene,
          preview: ValueListenableBuilder<int?>(
            valueListenable: _cropPreviewTexture,
            builder: (_, id, _) => id == null
                ? const Center(child: Text('Vista previa no disponible'))
                : Center(
                    child: AspectRatio(
                      aspectRatio: _state.baseH > 0 ? _state.baseW / _state.baseH : 16 / 9,
                      child: Texture(
                        textureId: id,
                        filterQuality: FilterQuality.medium,
                      ),
                    ),
                  ),
          ),
          onUpdated: _refreshState,
        );
      }),
      onUndo: !_state.canUndo
          ? null
          : () async {
              await _bridge.sceneSourceAction({'action': 'undo_transform'});
              await _refreshState();
            },
      onRedo: !_state.canRedo
          ? null
          : () async {
              await _bridge.sceneSourceAction({'action': 'redo_transform'});
              await _refreshState();
            },
      onClose: () => setState(() => _selectedSourceId = null),
    );
  }

  @override
  Widget build(BuildContext context) {
    final size = MediaQuery.of(context).size;
    final isLandscape = size.width > size.height * 1.15;
    final hasSel = _selectedSource != null;
    if (_tabController.index == 4 || _dockExpanded) {
      _scheduleBrowserDockSync();
    }

    return PopScope(
      canPop: !_safeLockActive,
      child: Stack(
        children: [
          Scaffold(
            resizeToAvoidBottomInset: false,
            body: SafeArea(
              child: _dockExpanded
                  ? Column(
                      children: [
                        _buildTopBar(),
                        if (![
                          'stopped',
                          'active',
                        ].contains(_state.screenCaptureStatus))
                          _buildScreenCaptureBanner(),
                        Expanded(
                          child: Padding(
                            padding: const EdgeInsets.all(8),
                            child: _buildBrowserDocksTab(),
                          ),
                        ),
                      ],
                    )
                  : Column(
                      children: [
                        _buildTopBar(),
                        if (![
                          'stopped',
                          'active',
                        ].contains(_state.screenCaptureStatus))
                          _buildScreenCaptureBanner(),
                        Expanded(
                          child: isLandscape
                              ? Row(
                                  children: [
                                    Expanded(
                                      flex: 11,
                                      child: Padding(
                                        padding: const EdgeInsets.fromLTRB(
                                          10,
                                          6,
                                          6,
                                          10,
                                        ),
                                        child: Column(
                                          children: [
                                            Expanded(
                                              child: _buildPreviewCard(),
                                            ),
                                            if (hasSel) ...[
                                              const SizedBox(height: 5),
                                              _buildSelectedTransformBar(),
                                            ],
                                            const SizedBox(height: 6),
                                            _buildMoscasBar(),
                                            const SizedBox(height: 6),
                                            _buildTransportBar(),
                                          ],
                                        ),
                                      ),
                                    ),
                                    Expanded(
                                      flex: 10,
                                      child: Padding(
                                        padding: const EdgeInsets.fromLTRB(
                                          6,
                                          6,
                                          10,
                                          10,
                                        ),
                                        child: _buildControlDeck(),
                                      ),
                                    ),
                                  ],
                                )
                              : Column(
                                  children: [
                                    Padding(
                                      padding: const EdgeInsets.fromLTRB(
                                        10,
                                        6,
                                        10,
                                        6,
                                      ),
                                      child: AspectRatio(
                                        aspectRatio: 16 / 9,
                                        child: _buildPreviewCard(),
                                      ),
                                    ),
                                    if (hasSel)
                                      Padding(
                                        padding: const EdgeInsets.fromLTRB(
                                          10,
                                          0,
                                          10,
                                          6,
                                        ),
                                        child: _buildSelectedTransformBar(),
                                      ),
                                    Padding(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 10,
                                      ),
                                      child: _buildMoscasBar(),
                                    ),
                                    const SizedBox(height: 6),
                                    Padding(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 10,
                                      ),
                                      child: _buildTransportBar(),
                                    ),
                                    const SizedBox(height: 8),
                                    Expanded(
                                      child: Padding(
                                        padding: const EdgeInsets.fromLTRB(
                                          10,
                                          0,
                                          10,
                                          10,
                                        ),
                                        child: _buildControlDeck(),
                                      ),
                                    ),
                                  ],
                                ),
                        ),
                      ],
                    ),
            ),
          ),
          if (_safeLockActive)
            Positioned.fill(
              child: _SafeLiveLockOverlay(
                state: _state,
                extraLiveCount: _extraActiveStreams,
                pausePreview: _safeLockPausePreview,
                dimScreen: _safeLockDimScreen,
                onPausePreviewChanged: (v) =>
                    _updateSafeLockOptions(pausePreview: v),
                onDimScreenChanged: (v) => _updateSafeLockOptions(dimScreen: v),
                onUnlock: _exitSafeLock,
              ),
            ),
        ],
      ),
    );
  }

  ObsThemePalette get _p => widget.palette;

  Widget _buildScreenCaptureBanner() => Material(
    color: _p.bgBase,
    child: ListTile(
      dense: true,
      leading: const Icon(Icons.screen_share),
      title: const Text('La fuente Pantalla necesita autorización'),
      trailing: TextButton(
        onPressed: _state.screenCaptureStatus == 'requesting'
            ? null
            : () async {
                await _bridge.requestScreenCapture();
              },
        child: Text(
          _state.screenCaptureStatus == 'requesting'
              ? 'Esperando permiso'
              : 'Activar pantalla',
        ),
      ),
    ),
  );

  Widget _buildTopBar() {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
      decoration: BoxDecoration(
        color: _p.bgBase,
        border: Border(bottom: BorderSide(color: _p.border)),
      ),
      child: Row(
        children: [
          ClipRRect(
            borderRadius: BorderRadius.circular(4),
            child: Image.asset(
              'assets/obs_logo.png',
              width: 24,
              height: 24,
              fit: BoxFit.contain,
            ),
          ),
          const SizedBox(width: 7),
          Text(
            'OBS Studio',
            style: TextStyle(
              fontWeight: FontWeight.w700,
              fontSize: 14,
              color: _p.text,
              letterSpacing: 0.1,
            ),
          ),
          const SizedBox(width: 8),
          if (_state.streaming)
            _statusPill(
              _state.reconnecting
                  ? 'RECON.'
                  : 'EN VIVO ${_state.streamSec > 0 ? formatDurationHms(_state.streamSec) : ""}'
                        .trim(),
              _p.liveRed,
            ),
          if (_state.recording) ...[
            const SizedBox(width: 5),
            _statusPill(
              'REC ${_state.recSec > 0 ? formatDurationHms(_state.recSec) : ""}'
                  .trim(),
              _p.recAmber,
            ),
          ],
          const SizedBox(width: 8),
          if (_state.connected)
            Expanded(
              child: InkWell(
                borderRadius: BorderRadius.circular(4),
                onTap: () => _withDockSuspended(() async {
                  await showStatsSheet(
                    context: context,
                    palette: _p,
                    stateProvider: () => _state,
                  );
                }),
                child: Padding(
                  padding: const EdgeInsets.symmetric(
                    vertical: 4,
                    horizontal: 2,
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      if (_state.streaming) ...[
                        Container(
                          width: 7,
                          height: 7,
                          margin: const EdgeInsets.only(right: 5),
                          decoration: BoxDecoration(
                            shape: BoxShape.circle,
                            color:
                                _state.totalStreamFrames > 0 &&
                                    (_state.droppedFrames /
                                            _state.totalStreamFrames) >=
                                        0.05
                                ? _p.liveRed
                                : (_state.totalStreamFrames > 0 &&
                                          (_state.droppedFrames /
                                                  _state.totalStreamFrames) >=
                                              0.01
                                      ? _p.recAmber
                                      : const Color(0xFF22C55E)),
                          ),
                        ),
                      ],
                      Flexible(
                        child: Text(
                          '${_state.fps.toStringAsFixed(0)} FPS'
                          '${_state.streaming && _state.streamBitrateKbps > 0 ? " · ${_state.streamBitrateKbps.toStringAsFixed(0)}k" : ""}'
                          '${_state.tempC > 0 ? " · ${_state.tempC.toStringAsFixed(0)}°C" : ""}'
                          '${_state.ramMb > 0 ? " · OBS ${_state.ramMb} MB RAM" : ""}',
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(color: _p.textMuted, fontSize: 11.5),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            )
          else
            const Expanded(
              child: Text(
                'Iniciando libobs...',
                overflow: TextOverflow.ellipsis,
                style: TextStyle(color: Color(0xFFE5AF24), fontSize: 11.5),
              ),
            ),
          OutlinedButton.icon(
            style: OutlinedButton.styleFrom(
              backgroundColor: _p.bgButton,
              foregroundColor: _p.text,
              side: BorderSide(color: _p.borderStrong),
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(4),
              ),
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
              minimumSize: const Size(0, 30),
            ),
            onPressed: _confirmAndSwitchToCompose,
            icon: Icon(Icons.bolt_rounded, size: 14, color: _p.primaryLight),
            label: const Text(
              'Compose',
              style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700),
            ),
          ),
          const SizedBox(width: 4),
          if (_hasDesktopFallback)
            OutlinedButton.icon(
              style: OutlinedButton.styleFrom(
                backgroundColor: _p.bgButton,
                foregroundColor: _p.text,
                side: BorderSide(color: _p.borderStrong),
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(4),
                ),
                padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 5),
                minimumSize: const Size(0, 30),
              ),
              onPressed: _confirmAndSwitchToDesktop,
              icon: Icon(
                Icons.desktop_windows_rounded,
                size: 14,
                color: _p.primaryLight,
              ),
              label: const Text(
                'Escritorio',
                style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700),
              ),
            ),
          const SizedBox(width: 4),
          IconButton(
            visualDensity: VisualDensity.compact,
            tooltip: 'Modo Directo Seguro (Bloquear pantalla)',
            onPressed: _enterSafeLock,
            icon: Icon(
              Icons.lock_outline_rounded,
              size: 19,
              color: _p.recAmber,
            ),
          ),
          IconButton(
            visualDensity: VisualDensity.compact,
            tooltip: 'Director Deck en Vivo',
            onPressed: _openDirectorDeck,
            icon: Icon(
              Icons.grid_view_rounded,
              size: 19,
              color: _p.primaryLight,
            ),
          ),
          IconButton(
            visualDensity: VisualDensity.compact,
            tooltip: 'Control Remoto Web / WS v5 (QR)',
            onPressed: _bridge.openWebRemoteQr,
            icon: Icon(Icons.qr_code_2_rounded, size: 19, color: _p.text),
          ),
          IconButton(
            visualDensity: VisualDensity.compact,
            tooltip: 'Ajustes',
            onPressed: _openFullSettingsDialog,
            icon: Icon(Icons.settings_rounded, size: 19, color: _p.text),
          ),
        ],
      ),
    );
  }

  Future<void> _openDirectorDeck() async {
    await _withDockSuspended(() async {
      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: Colors.transparent,
        builder: (sheetCtx) => StatefulBuilder(
          builder: (ctx, setSheetState) {
            Future<void> runDeckAction(Map<String, dynamic> payload) async {
              await _bridge.executeAction(payload);
              await _refreshState();
              if (ctx.mounted) setSheetState(() {});
            }

            return DirectorDeckSheet(
              palette: _p,
              state: _state,
              onSelectScene: (name) =>
                  runDeckAction({'action': 'switch_scene', 'scene': name}),
              onTransition: () => runDeckAction({'action': 'transition'}),
              onToggleStudioMode: () =>
                  runDeckAction({'action': 'toggle_studio'}),
              onToggleStream: () => runDeckAction({'action': 'toggle_stream'}),
              onToggleRecord: () => runDeckAction({'action': 'toggle_record'}),
              onToggleMute: (name, muted) => runDeckAction({
                'action': 'set_mute',
                'source': name,
                'muted': muted,
              }),
              onOpenWebRemoteQr: _bridge.openWebRemoteQr,
            );
          },
        ),
      );
    });
  }

  Widget _statusPill(String text, Color bg) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        color: bg,
        borderRadius: BorderRadius.circular(3),
      ),
      child: Text(
        text,
        style: const TextStyle(
          fontSize: 10,
          fontWeight: FontWeight.w800,
          color: Colors.white,
        ),
      ),
    );
  }

  Widget _buildSingleCanvasBox({
    required int? textureId,
    required String label,
    required Color badgeColor,
    required Color borderColor,
    required double borderWidth,
    required bool editable,
  }) {
    final double aspect = (_state.baseW > 0 && _state.baseH > 0)
        ? (_state.baseW / _state.baseH)
        : (16 / 9);
    return Container(
      decoration: BoxDecoration(
        color: _p.bgPreview,
        borderRadius: BorderRadius.circular(5),
        border: Border.all(color: borderColor, width: borderWidth),
      ),
      clipBehavior: Clip.antiAlias,
      child: Stack(
        fit: StackFit.expand,
        children: [
          if (textureId != null)
            Center(
              child: AspectRatio(
                aspectRatio: aspect,
                child: Stack(
                  fit: StackFit.expand,
                  children: [
                    Texture(
                      textureId: textureId,
                      filterQuality: FilterQuality.medium,
                    ),
                    if (editable)
                      CanvasTransformOverlay(
                        sources: _state.sources,
                        baseW: _state.baseW,
                        baseH: _state.baseH,
                        selectedId: _selectedSourceId,
                        onSelect: (id) =>
                            setState(() => _selectedSourceId = id),
                        onTransformDelta: (id, dx, dy, sf, save) async {
                          await _bridge.sceneSourceAction({
                            'action': 'transform_delta',
                            'id': id,
                            'dx': dx,
                            'dy': dy,
                            'scaleFactor': sf,
                            'save': save,
                          });
                          if (save) await _refreshState();
                        },
                      ),
                  ],
                ),
              ),
            )
          else
            Center(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const SizedBox(
                    width: 24,
                    height: 24,
                    child: CircularProgressIndicator(strokeWidth: 2.2),
                  ),
                  const SizedBox(height: 8),
                  Text(
                    _state.connected
                        ? 'Conectando vista previa GPU...'
                        : 'Cargando motor libobs directo...',
                    style: TextStyle(color: _p.textMuted, fontSize: 11.5),
                  ),
                ],
              ),
            ),
          Positioned(
            left: 6,
            top: 5,
            child: IgnorePointer(
              child: Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 7,
                  vertical: 2.5,
                ),
                decoration: BoxDecoration(
                  color: Colors.black.withValues(alpha: 0.72),
                  borderRadius: BorderRadius.circular(3),
                  border: Border.all(color: _p.border),
                ),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(Icons.videocam_rounded, size: 12, color: badgeColor),
                    const SizedBox(width: 4),
                    Text(
                      label,
                      style: const TextStyle(
                        fontSize: 10.5,
                        fontWeight: FontWeight.w700,
                        color: Colors.white,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildPreviewCard() {
    if (_state.studioMode) {
      return Row(
        children: [
          Expanded(
            child: _buildSingleCanvasBox(
              textureId: _studioPreviewTextureId ?? _previewTextureId,
              label:
                  'PREVIA · ${_state.previewScene.isNotEmpty ? _state.previewScene : _state.activeScene}',
              badgeColor: _p.primaryLight,
              borderColor: _p.primaryLight,
              borderWidth: 1.5,
              editable: true,
            ),
          ),
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 4),
            child: Column(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                FilledButton(
                  style: FilledButton.styleFrom(
                    backgroundColor: _p.primary,
                    foregroundColor: Colors.white,
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 10,
                    ),
                    minimumSize: const Size(0, 38),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(4),
                    ),
                  ),
                  onPressed: () async {
                    await _bridge.executeAction({'action': 'transition'});
                    await _refreshState();
                  },
                  child: const Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(Icons.compare_arrows_rounded, size: 17),
                      SizedBox(height: 2),
                      Text(
                        'CUT/TR',
                        style: TextStyle(
                          fontSize: 9.5,
                          fontWeight: FontWeight.w800,
                        ),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
          Expanded(
            child: _buildSingleCanvasBox(
              textureId: _previewTextureId,
              label:
                  'PROGRAMA · ${_state.activeScene.isNotEmpty ? _state.activeScene : "Live"}',
              badgeColor: _p.liveRed,
              borderColor: _state.streaming ? _p.liveRed : _p.borderStrong,
              borderWidth: _state.streaming ? 2 : 1,
              editable: false,
            ),
          ),
        ],
      );
    }

    return _buildSingleCanvasBox(
      textureId: _previewTextureId,
      label: _state.activeScene.isNotEmpty ? _state.activeScene : 'Programa',
      badgeColor: _p.primaryLight,
      borderColor: _state.streaming ? _p.liveRed : _p.borderStrong,
      borderWidth: _state.streaming ? 2 : 1,
      editable: true,
    );
  }

  Widget _buildMoscasBar() {
    final slots = _state.bugs.length == 4
        ? _state.bugs
        : List<ObsBugSlot>.generate(
            4,
            (i) => ObsBugSlot(
              index: i,
              assigned: false,
              visible: false,
              label: 'Sin asignar',
              uuid: '',
              sourceName: '',
              filePath: '',
              isVideo: false,
              x: 86,
              y: 12,
              width: 20,
              height: 20,
            ),
          );
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
      decoration: BoxDecoration(
        color: _p.bgBase,
        borderRadius: BorderRadius.circular(4),
        border: Border.all(color: _p.border),
      ),
      child: Row(
        children: [
          Text(
            'Moscas',
            style: TextStyle(
              fontSize: 11.5,
              fontWeight: FontWeight.w700,
              color: _p.textMuted,
            ),
          ),
          const SizedBox(width: 6),
          for (final slot in slots) ...[
            GestureDetector(
              onLongPress: _state.connected
                  ? () => _openBugConfigSheet(slot)
                  : null,
              child: InkWell(
                borderRadius: BorderRadius.circular(4),
                onTap: !_state.connected
                    ? null
                    : () async {
                        if (!slot.assigned) {
                          await _openBugConfigSheet(slot);
                          return;
                        }
                        final res = await _bridge.executeAction({
                          'action': 'toggle_bug',
                          'index': slot.index,
                        });
                        await _refreshState();
                        if (!res.ok && res.error.isNotEmpty) {
                          _showSnack(res.error, isError: true);
                        }
                      },
                child: AnimatedContainer(
                  duration: const Duration(milliseconds: 120),
                  margin: const EdgeInsets.symmetric(horizontal: 2),
                  width: 30,
                  height: 28,
                  decoration: BoxDecoration(
                    color: slot.visible
                        ? _p.activeGreen
                        : (slot.assigned ? _p.bgButton : _p.bgWindow),
                    borderRadius: BorderRadius.circular(4),
                    border: Border.all(
                      color: slot.visible
                          ? const Color(0xFF37D247)
                          : (slot.assigned ? _p.borderStrong : _p.border),
                    ),
                  ),
                  child: Center(
                    child: Text(
                      '${slot.index + 1}',
                      style: TextStyle(
                        fontSize: 11.5,
                        fontWeight: FontWeight.w800,
                        color: slot.visible
                            ? Colors.white
                            : (slot.assigned ? _p.text : _p.textMuted),
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ],
          const SizedBox(width: 8),
          Container(width: 1, height: 22, color: _p.border),
          const SizedBox(width: 8),
          Expanded(
            child: InkWell(
              borderRadius: BorderRadius.circular(4),
              onTap: _state.connected ? _openTransitionsSheet : null,
              child: Container(
                height: 28,
                padding: const EdgeInsets.symmetric(horizontal: 8),
                decoration: BoxDecoration(
                  color: _p.bgButton,
                  borderRadius: BorderRadius.circular(4),
                  border: Border.all(color: _p.borderStrong),
                ),
                child: Row(
                  children: [
                    Icon(
                      Icons.auto_awesome_motion_rounded,
                      size: 14,
                      color: _p.primaryLight,
                    ),
                    const SizedBox(width: 5),
                    Expanded(
                      child: Text(
                        _state.transitionId == 'cut_transition'
                            ? _state.transitionName
                            : '${_state.transitionName} · ${_state.transitionDuration}ms',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          fontSize: 11.5,
                          fontWeight: FontWeight.w700,
                          color: _p.text,
                        ),
                      ),
                    ),
                    Icon(
                      Icons.arrow_drop_down_rounded,
                      size: 18,
                      color: _p.textMuted,
                    ),
                  ],
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Future<void> _openTransitionsSheet() async {
    await _withDockSuspended(() async {
      String selectedId = _state.transitionId;
      double duration = _state.transitionDuration.toDouble().clamp(50, 3000);
      String stingerPath = _state.stingerPath;
      double stingerPoint = _state.stingerPointMs.toDouble().clamp(0, 5000);

      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: _p.bgBase,
        shape: RoundedRectangleBorder(
          borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
          side: BorderSide(color: _p.borderStrong),
        ),
        builder: (ctx) {
          return StatefulBuilder(
            builder: (ctx, setSheet) {
              final stingerName = stingerPath.isNotEmpty
                  ? stingerPath.split('/').last
                  : 'Sin video Stinger seleccionado';
              final mq = MediaQuery.of(ctx);
              final kb = mq.viewInsets.bottom;
              final maxH = (mq.size.height - kb - mq.viewPadding.top - 16)
                  .clamp(120.0, mq.size.height * 0.88);
              return Padding(
                padding: EdgeInsets.only(bottom: kb),
                child: SafeArea(
                  top: false,
                  child: ConstrainedBox(
                    constraints: BoxConstraints(maxHeight: maxH),
                    child: SingleChildScrollView(
                      padding: const EdgeInsets.fromLTRB(16, 14, 16, 16),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Icon(
                                Icons.auto_awesome_motion_rounded,
                                color: _p.primaryLight,
                                size: 20,
                              ),
                              const SizedBox(width: 8),
                              Text(
                                'Transiciones de escena',
                                style: TextStyle(
                                  fontSize: 15.5,
                                  fontWeight: FontWeight.w800,
                                  color: _p.text,
                                ),
                              ),
                              const Spacer(),
                              IconButton(
                                visualDensity: VisualDensity.compact,
                                onPressed: () => Navigator.pop(ctx),
                                icon: Icon(
                                  Icons.close_rounded,
                                  color: _p.textMuted,
                                ),
                              ),
                            ],
                          ),
                          const SizedBox(height: 10),
                          Wrap(
                            spacing: 6,
                            runSpacing: 6,
                            children: [
                              for (final tr in kObsTransitions)
                                InkWell(
                                  borderRadius: BorderRadius.circular(4),
                                  onTap: () =>
                                      setSheet(() => selectedId = tr.id),
                                  child: Container(
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 10,
                                      vertical: 8,
                                    ),
                                    decoration: BoxDecoration(
                                      color: selectedId == tr.id
                                          ? _p.primary
                                          : _p.bgButton,
                                      borderRadius: BorderRadius.circular(4),
                                      border: Border.all(
                                        color: selectedId == tr.id
                                            ? _p.primaryLight
                                            : _p.borderStrong,
                                      ),
                                    ),
                                    child: Row(
                                      mainAxisSize: MainAxisSize.min,
                                      children: [
                                        Icon(
                                          tr.icon,
                                          size: 15,
                                          color: selectedId == tr.id
                                              ? Colors.white
                                              : _p.textMuted,
                                        ),
                                        const SizedBox(width: 6),
                                        Text(
                                          tr.label,
                                          style: TextStyle(
                                            fontSize: 12,
                                            fontWeight: FontWeight.w700,
                                            color: selectedId == tr.id
                                                ? Colors.white
                                                : _p.text,
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                ),
                            ],
                          ),
                          if (selectedId == 'obs_stinger_transition') ...[
                            const SizedBox(height: 14),
                            Text(
                              'Archivo de video Stinger (MP4 / WebM / MOV)',
                              style: TextStyle(
                                fontSize: 12,
                                fontWeight: FontWeight.w700,
                                color: _p.textMuted,
                              ),
                            ),
                            const SizedBox(height: 6),
                            SizedBox(
                              width: double.infinity,
                              child: OutlinedButton.icon(
                                onPressed: () async {
                                  final picked = await _bridge.pickBugMedia();
                                  if (picked != null) {
                                    setSheet(() => stingerPath = picked.path);
                                  }
                                },
                                icon: const Icon(Icons.movie_rounded, size: 17),
                                label: Text(
                                  stingerPath.isNotEmpty
                                      ? 'Video: $stingerName (Cambiar…)'
                                      : 'Seleccionar video Stinger…',
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                            ),
                            const SizedBox(height: 8),
                            Row(
                              children: [
                                Text(
                                  'Punto de transición: ${stingerPoint.round()} ms',
                                  style: TextStyle(
                                    fontSize: 12,
                                    color: _p.text,
                                  ),
                                ),
                              ],
                            ),
                            Slider(
                              value: stingerPoint,
                              min: 0,
                              max: 5000,
                              divisions: 100,
                              onChanged: (v) =>
                                  setSheet(() => stingerPoint = v),
                            ),
                          ],
                          if (selectedId != 'cut_transition' &&
                              selectedId != 'obs_stinger_transition') ...[
                            const SizedBox(height: 14),
                            Row(
                              children: [
                                Text(
                                  'Duración: ${duration.round()} ms',
                                  style: TextStyle(
                                    fontSize: 12.5,
                                    fontWeight: FontWeight.w700,
                                    color: _p.text,
                                  ),
                                ),
                                const Spacer(),
                                for (final preset in [150, 300, 500, 800, 1200])
                                  Padding(
                                    padding: const EdgeInsets.only(left: 4),
                                    child: InkWell(
                                      borderRadius: BorderRadius.circular(3),
                                      onTap: () => setSheet(
                                        () => duration = preset.toDouble(),
                                      ),
                                      child: Container(
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 7,
                                          vertical: 3,
                                        ),
                                        decoration: BoxDecoration(
                                          color: duration.round() == preset
                                              ? _p.primary
                                              : _p.bgButton,
                                          borderRadius: BorderRadius.circular(
                                            3,
                                          ),
                                          border: Border.all(
                                            color: _p.borderStrong,
                                          ),
                                        ),
                                        child: Text(
                                          '$preset',
                                          style: TextStyle(
                                            fontSize: 11,
                                            fontWeight: FontWeight.w700,
                                            color: duration.round() == preset
                                                ? Colors.white
                                                : _p.textMuted,
                                          ),
                                        ),
                                      ),
                                    ),
                                  ),
                              ],
                            ),
                            Slider(
                              value: duration,
                              min: 50,
                              max: 3000,
                              divisions: 59,
                              onChanged: (v) => setSheet(() => duration = v),
                            ),
                          ],
                          const SizedBox(height: 12),
                          SizedBox(
                            width: double.infinity,
                            child: FilledButton.icon(
                              onPressed: () async {
                                final payload = <String, dynamic>{
                                  'action': 'set_transition',
                                  'id': selectedId,
                                  'duration': duration.round(),
                                };
                                if (selectedId == 'obs_stinger_transition') {
                                  payload['stingerPath'] = stingerPath;
                                  payload['stingerPointMs'] = stingerPoint
                                      .round();
                                }
                                final res = await _bridge.executeAction(
                                  payload,
                                );
                                if (ctx.mounted) Navigator.pop(ctx);
                                await _refreshState();
                                if (res.ok) {
                                  _showSnack(
                                    'Transición activa: ${_state.transitionName}',
                                  );
                                } else if (res.error.isNotEmpty) {
                                  _showSnack(res.error, isError: true);
                                }
                              },
                              icon: const Icon(Icons.check_rounded, size: 18),
                              label: const Text('Aplicar transición'),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              );
            },
          );
        },
      );
    });
  }

  Future<void> _openBugConfigSheet(ObsBugSlot slot) async {
    await _withDockSuspended(() async {
      await _openBugConfigSheetInner(slot);
    });
  }

  Future<void> _openBugConfigSheetInner(ObsBugSlot slot) async {
    String selectedUuid = slot.uuid;
    String selectedSourceName = slot.sourceName;
    String selectedFilePath = slot.filePath;
    bool selectedIsVideo = slot.isVideo;
    double x = slot.x.toDouble();
    double y = slot.y.toDouble();
    double w = slot.width.toDouble();
    double h = slot.height.toDouble();
    bool visible = slot.assigned ? slot.visible : true;
    final sources = _state.allVideoSources;

    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: _p.bgBase,
      shape: RoundedRectangleBorder(
        borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
        side: BorderSide(color: _p.borderStrong),
      ),
      builder: (ctx) {
        return StatefulBuilder(
          builder: (ctx, setSheet) {
            final fileLabel = selectedFilePath.isNotEmpty
                ? selectedFilePath.split('/').last
                : 'Ningún archivo seleccionado';
            final mq = MediaQuery.of(ctx);
            final kb = mq.viewInsets.bottom;
            final maxH = (mq.size.height - kb - mq.viewPadding.top - 16).clamp(
              120.0,
              mq.size.height * 0.9,
            );
            return Padding(
              padding: EdgeInsets.only(bottom: kb),
              child: SafeArea(
                top: false,
                child: ConstrainedBox(
                  constraints: BoxConstraints(maxHeight: maxH),
                  child: SingleChildScrollView(
                    padding: const EdgeInsets.fromLTRB(18, 14, 18, 18),
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            const Icon(
                              Icons.layers_rounded,
                              color: Color(0xFF38BDF8),
                            ),
                            const SizedBox(width: 8),
                            Text(
                              'Mosca global ${slot.index + 1}',
                              style: const TextStyle(
                                fontSize: 17,
                                fontWeight: FontWeight.w800,
                              ),
                            ),
                            const Spacer(),
                            if (slot.assigned)
                              TextButton.icon(
                                onPressed: () async {
                                  await _bridge.executeAction({
                                    'action': 'configure_bug',
                                    'index': slot.index,
                                    'clear': true,
                                  });
                                  if (ctx.mounted) Navigator.pop(ctx);
                                  await _refreshState();
                                  _showSnack(
                                    'Mosca ${slot.index + 1} limpiada',
                                  );
                                },
                                icon: const Icon(
                                  Icons.delete_outline_rounded,
                                  size: 17,
                                  color: Color(0xFFEF4444),
                                ),
                                label: const Text(
                                  'Quitar',
                                  style: TextStyle(color: Color(0xFFEF4444)),
                                ),
                              ),
                            IconButton(
                              onPressed: () => Navigator.pop(ctx),
                              icon: const Icon(Icons.close_rounded),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        const Text(
                          'Fuente OBS existente',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w700,
                            color: Color(0xFF94A3B8),
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final src in sources)
                              ChoiceChip(
                                label: Text(
                                  src.name,
                                  style: const TextStyle(fontSize: 12),
                                ),
                                selected:
                                    selectedFilePath.isEmpty &&
                                    ((selectedUuid.isNotEmpty &&
                                            selectedUuid == src.uuid) ||
                                        (selectedSourceName.isNotEmpty &&
                                            selectedSourceName == src.name)),
                                onSelected: (_) => setSheet(() {
                                  selectedUuid = src.uuid;
                                  selectedSourceName = src.name;
                                  selectedFilePath = '';
                                  selectedIsVideo = false;
                                }),
                              ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        OutlinedButton.icon(
                          onPressed: () async {
                            final picked = await _bridge.pickBugMedia();
                            if (picked != null) {
                              setSheet(() {
                                selectedFilePath = picked.path;
                                selectedIsVideo = picked.isVideo;
                                selectedUuid = '';
                                selectedSourceName = '';
                              });
                            }
                          },
                          icon: const Icon(Icons.image_rounded, size: 18),
                          label: Text(
                            selectedFilePath.isNotEmpty
                                ? 'Archivo: $fileLabel (Cambiar…)'
                                : 'Cargar imagen o video (PNG / MP4)…',
                          ),
                        ),
                        const SizedBox(height: 12),
                        SwitchListTile(
                          dense: true,
                          contentPadding: EdgeInsets.zero,
                          title: const Text(
                            'Visible en Programa',
                            style: TextStyle(fontSize: 13),
                          ),
                          value: visible,
                          onChanged: (v) => setSheet(() => visible = v),
                        ),
                        _bugSlider(
                          'Centro X',
                          x,
                          0,
                          100,
                          (v) => setSheet(() => x = v),
                        ),
                        _bugSlider(
                          'Centro Y',
                          y,
                          0,
                          100,
                          (v) => setSheet(() => y = v),
                        ),
                        _bugSlider(
                          'Ancho',
                          w,
                          1,
                          100,
                          (v) => setSheet(() => w = v),
                        ),
                        _bugSlider(
                          'Alto',
                          h,
                          1,
                          100,
                          (v) => setSheet(() => h = v),
                        ),
                        const SizedBox(height: 12),
                        SizedBox(
                          width: double.infinity,
                          child: FilledButton.icon(
                            onPressed: () async {
                              final payload = <String, dynamic>{
                                'action': 'configure_bug',
                                'index': slot.index,
                                'x': x.round(),
                                'y': y.round(),
                                'width': w.round(),
                                'height': h.round(),
                                'visible': visible,
                              };
                              if (selectedFilePath.isNotEmpty) {
                                payload['filePath'] = selectedFilePath;
                                payload['isVideo'] = selectedIsVideo;
                              } else if (selectedUuid.isNotEmpty ||
                                  selectedSourceName.isNotEmpty) {
                                payload['uuid'] = selectedUuid;
                                payload['sourceName'] = selectedSourceName;
                              }
                              final res = await _bridge.executeAction(payload);
                              if (ctx.mounted) Navigator.pop(ctx);
                              await _refreshState();
                              if (res.ok) {
                                _showSnack(
                                  'Mosca ${slot.index + 1} guardada (sincronizada con Escritorio)',
                                );
                              } else if (res.error.isNotEmpty) {
                                _showSnack(res.error, isError: true);
                              }
                            },
                            icon: const Icon(Icons.check_rounded),
                            label: const Text('Guardar Mosca'),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            );
          },
        );
      },
    );
  }

  Widget _bugSlider(
    String label,
    double value,
    double min,
    double max,
    ValueChanged<double> onChanged,
  ) {
    return Row(
      children: [
        SizedBox(
          width: 72,
          child: Text(
            '$label ${value.round()}%',
            style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1)),
          ),
        ),
        Expanded(
          child: Slider(
            value: value.clamp(min, max),
            min: min,
            max: max,
            onChanged: onChanged,
          ),
        ),
      ],
    );
  }

  Widget _buildTransportBar() {
    final plat = presetForId(_state.platform);
    final totalLive = (_state.streaming ? 1 : 0) + _extraActiveStreams;
    final anyLive = totalLive > 0;
    return Row(
      children: [
        Expanded(
          child: FilledButton.icon(
            style: FilledButton.styleFrom(
              backgroundColor: anyLive ? _p.liveRed : _p.bgButton,
              foregroundColor: anyLive ? Colors.white : _p.text,
              side: BorderSide(
                color: anyLive ? const Color(0xFFE85E75) : _p.borderStrong,
              ),
              padding: const EdgeInsets.symmetric(vertical: 10),
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(5),
              ),
            ),
            onPressed: _state.connected ? _handleLiveButtonTap : null,
            icon: Icon(
              anyLive ? Icons.sensors_rounded : Icons.sensors_rounded,
              size: 17,
              color: anyLive ? Colors.white : plat.accent,
            ),
            label: Text(
              anyLive
                  ? (totalLive > 1 ? 'EN VIVO ($totalLive)' : 'EN VIVO')
                  : 'Iniciar emisión',
              style: const TextStyle(fontWeight: FontWeight.w700, fontSize: 12),
            ),
          ),
        ),
        const SizedBox(width: 6),
        Expanded(
          child: FilledButton.icon(
            style: FilledButton.styleFrom(
              backgroundColor: _state.recording ? _p.recAmber : _p.bgButton,
              foregroundColor: _state.recording ? Colors.white : _p.text,
              side: BorderSide(
                color: _state.recording
                    ? const Color(0xFFE5AF24)
                    : _p.borderStrong,
              ),
              padding: const EdgeInsets.symmetric(vertical: 10),
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(5),
              ),
            ),
            onPressed: _state.connected
                ? () async {
                    final res = await _bridge.executeAction({
                      'action': 'toggle_record',
                    });
                    await _refreshState();
                    if (!res.ok && res.error.isNotEmpty) {
                      _showSnack(res.error, isError: true);
                    }
                  }
                : null,
            icon: Icon(
              _state.recording
                  ? Icons.stop_rounded
                  : Icons.fiber_manual_record_rounded,
              size: 16,
              color: _state.recording ? Colors.white : _p.liveRed,
            ),
            label: Text(
              _state.recording ? 'Detener grab.' : 'Iniciar grab.',
              style: const TextStyle(fontWeight: FontWeight.w700, fontSize: 12),
            ),
          ),
        ),
        const SizedBox(width: 6),
        IconButton.filledTonal(
          style: IconButton.styleFrom(
            backgroundColor: _state.replayActive ? _p.activeGreen : _p.bgButton,
            foregroundColor: _state.replayActive ? Colors.white : _p.text,
            side: BorderSide(
              color: _state.replayActive
                  ? const Color(0xFF37D247)
                  : _p.borderStrong,
            ),
            minimumSize: const Size(40, 40),
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(5),
            ),
          ),
          tooltip: _state.replayActive
              ? 'Detener Búfer Repetición'
              : 'Iniciar Búfer Repetición (30s)',
          onPressed: _state.connected
              ? () async {
                  final res = await _bridge.executeAction({
                    'action': 'toggle_replay',
                  });
                  await _refreshState();
                  if (!res.ok && res.error.isNotEmpty) {
                    _showSnack(res.error, isError: true);
                  } else {
                    _showSnack(
                      _state.replayActive
                          ? 'Búfer de repetición (30s) activo'
                          : 'Búfer detenido',
                    );
                  }
                }
              : null,
          icon: const Icon(Icons.replay_30_rounded, size: 19),
        ),
        if (_state.replayActive) ...[
          const SizedBox(width: 4),
          IconButton.filledTonal(
            style: IconButton.styleFrom(
              backgroundColor: _p.primary,
              foregroundColor: Colors.white,
              side: BorderSide(color: _p.primaryLight),
              minimumSize: const Size(40, 40),
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(5),
              ),
            ),
            tooltip: 'Guardar clip instantáneo (30s)',
            onPressed: () async {
              final res = await _bridge.executeAction({
                'action': 'save_replay',
              });
              if (res.ok) {
                _showSnack('Clip de repetición guardado en MP4');
              } else {
                _showSnack(
                  res.error.isNotEmpty ? res.error : 'No se pudo guardar clip',
                  isError: true,
                );
              }
            },
            icon: const Icon(Icons.save_alt_rounded, size: 19),
          ),
        ],
        const SizedBox(width: 6),
        IconButton.filledTonal(
          style: IconButton.styleFrom(
            backgroundColor: _state.studioMode ? _p.primary : _p.bgButton,
            foregroundColor: _state.studioMode ? Colors.white : _p.text,
            side: BorderSide(
              color: _state.studioMode ? _p.primaryLight : _p.borderStrong,
            ),
            minimumSize: const Size(40, 40),
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(5),
            ),
          ),
          tooltip: 'Modo Estudio (Doble vista)',
          onPressed: _state.connected
              ? () async {
                  await _bridge.executeAction({'action': 'toggle_studio'});
                  await _refreshState();
                }
              : null,
          icon: const Icon(Icons.view_column_rounded, size: 19),
        ),
      ],
    );
  }

  Widget _buildControlDeck() {
    return Container(
      decoration: BoxDecoration(
        color: _p.bgBase,
        borderRadius: BorderRadius.circular(5),
        border: Border.all(color: _p.borderStrong),
      ),
      child: Column(
        children: [
          Container(
            decoration: BoxDecoration(
              color: _p.bgWindow,
              border: Border(bottom: BorderSide(color: _p.border)),
            ),
            child: TabBar(
              controller: _tabController,
              isScrollable: true,
              tabAlignment: TabAlignment.start,
              indicatorColor: _p.primaryLight,
              indicatorWeight: 2.5,
              labelColor: _p.text,
              unselectedLabelColor: _p.textMuted,
              labelStyle: const TextStyle(
                fontSize: 11.5,
                fontWeight: FontWeight.w700,
              ),
              tabs: const [
                Tab(
                  height: 44,
                  icon: Icon(Icons.grid_view_rounded, size: 16),
                  text: 'Escenas',
                ),
                Tab(
                  height: 44,
                  icon: Icon(Icons.layers_rounded, size: 16),
                  text: 'Fuentes',
                ),
                Tab(
                  height: 44,
                  icon: Icon(Icons.graphic_eq_rounded, size: 16),
                  text: 'Audio',
                ),
                Tab(
                  height: 44,
                  icon: Icon(Icons.face_retouching_natural_rounded, size: 16),
                  text: 'VTuber',
                ),
                Tab(
                  height: 44,
                  icon: Icon(Icons.language_rounded, size: 16),
                  text: 'Paneles',
                ),
                Tab(
                  height: 44,
                  icon: Icon(Icons.auto_awesome_motion_rounded, size: 16),
                  text: 'Gráficos',
                ),
              ],
            ),
          ),
          Expanded(
            child: TabBarView(
              controller: _tabController,
              physics: const NeverScrollableScrollPhysics(),
              children: [
                _buildScenesTab(),
                _buildSourcesTab(),
                _buildAudioTab(),
                _buildVtuberTab(),
                _buildBrowserDocksTab(),
                LiveGraphicsPanel(palette: _p),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildScenesTab() {
    final currentTarget = (_state.studioMode && _state.previewScene.isNotEmpty)
        ? _state.previewScene
        : _state.activeScene;
    return Column(
      children: [
        Expanded(
          child: _state.scenes.isEmpty
              ? Center(
                  child: Text(
                    'Cargando colección de escenas...',
                    style: TextStyle(color: _p.textMuted),
                  ),
                )
              : GridView.builder(
                  padding: const EdgeInsets.all(8),
                  gridDelegate: const SliverGridDelegateWithMaxCrossAxisExtent(
                    maxCrossAxisExtent: 170,
                    childAspectRatio: 2.45,
                    crossAxisSpacing: 6,
                    mainAxisSpacing: 6,
                  ),
                  itemCount: _state.scenes.length,
                  itemBuilder: (ctx, i) {
                    final name = _state.scenes[i];
                    final isActive =
                        name == _state.activeScene ||
                        (_state.studioMode && name == _state.previewScene);
                    return Material(
                      color: isActive ? _p.primary : _p.bgButton,
                      borderRadius: BorderRadius.circular(4),
                      child: InkWell(
                        borderRadius: BorderRadius.circular(4),
                        onTap: () async {
                          await _bridge.executeAction({
                            'action': 'switch_scene',
                            'scene': name,
                          });
                          await _refreshState();
                        },
                        onLongPress: () => _promptRenameScene(name),
                        child: Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 9,
                            vertical: 6,
                          ),
                          decoration: BoxDecoration(
                            borderRadius: BorderRadius.circular(4),
                            border: Border.all(
                              color: isActive
                                  ? _p.primaryLight
                                  : _p.borderStrong,
                              width: isActive ? 1.5 : 1,
                            ),
                          ),
                          child: Row(
                            children: [
                              Icon(
                                isActive
                                    ? Icons.play_arrow_rounded
                                    : Icons.video_label_rounded,
                                size: 16,
                                color: isActive ? Colors.white : _p.textMuted,
                              ),
                              const SizedBox(width: 6),
                              Expanded(
                                child: Text(
                                  name,
                                  maxLines: 2,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    fontSize: 12,
                                    fontWeight: isActive
                                        ? FontWeight.w700
                                        : FontWeight.w600,
                                    color: isActive ? Colors.white : _p.text,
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
        Container(
          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
          decoration: BoxDecoration(
            color: _p.bgWindow,
            border: Border(top: BorderSide(color: _p.border)),
          ),
          child: Row(
            children: [
              OutlinedButton.icon(
                style: OutlinedButton.styleFrom(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 9,
                    vertical: 4,
                  ),
                  minimumSize: const Size(0, 30),
                ),
                onPressed: _state.connected ? _promptCreateScene : null,
                icon: Icon(Icons.add_rounded, size: 16, color: _p.primaryLight),
                label: const Text('Escena', style: TextStyle(fontSize: 11.5)),
              ),
              const SizedBox(width: 6),
              IconButton(
                visualDensity: VisualDensity.compact,
                tooltip: 'Renombrar escena actual',
                onPressed: _state.connected && currentTarget.isNotEmpty
                    ? () => _promptRenameScene(currentTarget)
                    : null,
                icon: Icon(
                  Icons.drive_file_rename_outline_rounded,
                  size: 18,
                  color: _p.textMuted,
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                tooltip: 'Eliminar escena actual',
                onPressed:
                    _state.connected &&
                        _state.scenes.length > 1 &&
                        currentTarget.isNotEmpty
                    ? () => _confirmDeleteScene(currentTarget)
                    : null,
                icon: Icon(
                  Icons.delete_outline_rounded,
                  size: 18,
                  color: _p.liveRed,
                ),
              ),
              const Spacer(),
              OutlinedButton.icon(
                style: OutlinedButton.styleFrom(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 4,
                  ),
                  minimumSize: const Size(0, 30),
                ),
                onPressed: _state.connected
                    ? () => _withDockSuspended(() async {
                        await showCollectionsSheet(
                          context: context,
                          bridge: _bridge,
                          palette: _p,
                          onSwitched: _refreshState,
                          onSnack: _showSnack,
                        );
                      })
                    : null,
                icon: Icon(
                  Icons.folder_special_rounded,
                  size: 15,
                  color: _p.primaryLight,
                ),
                label: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 110),
                  child: Text(
                    _state.sceneCollection.isNotEmpty
                        ? _state.sceneCollection
                        : 'Colección',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 11),
                  ),
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildSourcesTab() {
    return Column(
      children: [
        Expanded(
          child: _state.sources.isEmpty
              ? Center(
                  child: Text(
                    'No hay fuentes en esta escena',
                    style: TextStyle(color: _p.textMuted),
                  ),
                )
              : ListView.separated(
                  padding: const EdgeInsets.all(8),
                  itemCount: _state.sources.length,
                  separatorBuilder: (_, _) => const SizedBox(height: 4),
                  itemBuilder: (ctx, i) {
                    // Engine enumeration is bottom-to-top; present the layer
                    // stack top-to-bottom, matching Qt and Compose.
                    final src = _state.sources[_state.sources.length - 1 - i];
                    final isSelected = src.id == _selectedSourceId;
                    return Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 6,
                        vertical: 3,
                      ),
                      decoration: BoxDecoration(
                        color: isSelected
                            ? _p.primary.withValues(alpha: 0.22)
                            : _p.bgButton,
                        borderRadius: BorderRadius.circular(4),
                        border: Border.all(
                          color: isSelected
                              ? _p.liveRed
                              : (src.visible ? _p.borderStrong : _p.border),
                          width: isSelected ? 1.5 : 1,
                        ),
                      ),
                      child: Row(
                        children: [
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: src.visible ? 'Ocultar' : 'Mostrar',
                            onPressed: () async {
                              await _bridge.executeAction({
                                'action': 'set_source_visible',
                                'id': src.id,
                                'visible': !src.visible,
                              });
                              await _refreshState();
                            },
                            icon: Icon(
                              src.visible
                                  ? Icons.visibility_rounded
                                  : Icons.visibility_off_rounded,
                              size: 18,
                              color: src.visible
                                  ? _p.primaryLight
                                  : _p.textMuted,
                            ),
                          ),
                          Expanded(
                            child: InkWell(
                              onTap: () {
                                setState(() {
                                  _selectedSourceId = isSelected
                                      ? null
                                      : src.id;
                                });
                              },
                              onDoubleTap: () => _withDockSuspended(() async {
                                await showDynamicPropertiesSheet(
                                  context: context,
                                  bridge: _bridge,
                                  palette: _p,
                                  sourceName: src.name,
                                );
                                await _refreshState();
                              }),
                              child: Padding(
                                padding: const EdgeInsets.symmetric(
                                  vertical: 6,
                                ),
                                child: Text(
                                  src.name,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    fontSize: 12.5,
                                    fontWeight: isSelected
                                        ? FontWeight.w800
                                        : FontWeight.w600,
                                    color: src.visible ? _p.text : _p.textMuted,
                                  ),
                                ),
                              ),
                            ),
                          ),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: src.locked
                                ? 'Desbloquear posición'
                                : 'Bloquear posición',
                            onPressed: () async {
                              await _bridge.sceneSourceAction({
                                'action': 'set_source_locked',
                                'id': src.id,
                                'locked': !src.locked,
                              });
                              await _refreshState();
                            },
                            icon: Icon(
                              src.locked
                                  ? Icons.lock_rounded
                                  : Icons.lock_open_rounded,
                              size: 16,
                              color: src.locked
                                  ? const Color(0xFFF59E0B)
                                  : _p.textMuted,
                            ),
                          ),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: 'Propiedades',
                            onPressed: () => _withDockSuspended(() async {
                              await showDynamicPropertiesSheet(
                                context: context,
                                bridge: _bridge,
                                palette: _p,
                                sourceName: src.name,
                              );
                              await _refreshState();
                            }),
                            icon: Icon(
                              Icons.tune_rounded,
                              size: 17,
                              color: _p.text,
                            ),
                          ),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: 'Filtros',
                            onPressed: () => _withDockSuspended(() async {
                              await showSourceFiltersSheet(
                                context: context,
                                bridge: _bridge,
                                palette: _p,
                                sourceName: src.name,
                              );
                              await _refreshState();
                            }),
                            icon: Icon(
                              Icons.auto_fix_high_rounded,
                              size: 17,
                              color: _p.primaryLight,
                            ),
                          ),
                          PopupMenuButton<String>(
                            padding: EdgeInsets.zero,
                            icon: Icon(
                              Icons.more_vert_rounded,
                              size: 18,
                              color: _p.textMuted,
                            ),
                            onSelected: (cmd) async {
                              if (cmd == 'up' || cmd == 'down') {
                                await _bridge.sceneSourceAction({
                                  'action': 'move_source_order',
                                  'id': src.id,
                                  'direction': cmd,
                                });
                              } else if (cmd == 'fit') {
                                await _bridge.sceneSourceAction({
                                  'action': 'fit_source',
                                  'id': src.id,
                                });
                              } else if (cmd == 'remove') {
                                await _bridge.sceneSourceAction({
                                  'action': 'remove_source',
                                  'id': src.id,
                                });
                              }
                              await _refreshState();
                            },
                            itemBuilder: (_) => const [
                              PopupMenuItem(
                                value: 'up',
                                child: Text('Subir capa'),
                              ),
                              PopupMenuItem(
                                value: 'down',
                                child: Text('Bajar capa'),
                              ),
                              PopupMenuItem(
                                value: 'fit',
                                child: Text('Ajustar a la pantalla'),
                              ),
                              PopupMenuItem(
                                value: 'remove',
                                child: Text('Quitar de la escena'),
                              ),
                            ],
                          ),
                        ],
                      ),
                    );
                  },
                ),
        ),
        Container(
          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
          decoration: BoxDecoration(
            color: _p.bgWindow,
            border: Border(top: BorderSide(color: _p.border)),
          ),
          child: Row(
            children: [
              Expanded(
                child: OutlinedButton.icon(
                  style: OutlinedButton.styleFrom(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 10,
                      vertical: 5,
                    ),
                    minimumSize: const Size(0, 32),
                  ),
                  onPressed: _state.connected ? _openAddSource : null,
                  icon: Icon(
                    Icons.add_rounded,
                    size: 16,
                    color: _p.primaryLight,
                  ),
                  label: const Text(
                    'Agregar fuente',
                    style: TextStyle(fontSize: 12),
                  ),
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildAudioTab() {
    if (_state.audio.isEmpty) {
      return const Center(
        child: Text(
          'No hay pistas de audio activas',
          style: TextStyle(color: Color(0xFF94A3B8)),
        ),
      );
    }
    return ListView.separated(
      padding: const EdgeInsets.all(10),
      itemCount: _state.audio.length,
      separatorBuilder: (_, _) => const SizedBox(height: 8),
      itemBuilder: (ctx, i) {
        final ch = _state.audio[i];
        final vol = _draggingVolumes[ch.name] ?? ch.volume;
        final lvl = _audioLevels[ch.name] ?? const ObsAudioLevel();
        return Container(
          padding: const EdgeInsets.fromLTRB(10, 6, 8, 4),
          decoration: BoxDecoration(
            color: _p.bgButton,
            borderRadius: BorderRadius.circular(4),
            border: Border.all(color: ch.muted ? _p.liveRed : _p.borderStrong),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      ch.name,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w700,
                        color: _p.text,
                      ),
                    ),
                  ),
                  if (ch.syncOffsetMs != 0)
                    Padding(
                      padding: const EdgeInsets.only(right: 6),
                      child: Text(
                        '${ch.syncOffsetMs}ms',
                        style: TextStyle(fontSize: 10.5, color: _p.textMuted),
                      ),
                    ),
                  Text(
                    ch.muted ? 'MUTE' : '${(vol * 100).round()}%',
                    style: TextStyle(
                      fontSize: 11.5,
                      fontWeight: FontWeight.w700,
                      color: ch.muted ? _p.liveRed : _p.primaryLight,
                    ),
                  ),
                  IconButton(
                    visualDensity: VisualDensity.compact,
                    tooltip: 'Audio avanzado (Monitor / Sync / Balance)',
                    onPressed: () => _withDockSuspended(() async {
                      await showAdvancedAudioSheet(
                        context: context,
                        bridge: _bridge,
                        palette: _p,
                        channel: ch,
                        onUpdated: _refreshState,
                      );
                    }),
                    icon: Icon(
                      Icons.tune_rounded,
                      size: 17,
                      color: _p.textMuted,
                    ),
                  ),
                  IconButton(
                    visualDensity: VisualDensity.compact,
                    tooltip: 'Filtros de audio',
                    onPressed: () => _withDockSuspended(() async {
                      await showSourceFiltersSheet(
                        context: context,
                        bridge: _bridge,
                        palette: _p,
                        sourceName: ch.name,
                        audioOnly: true,
                      );
                    }),
                    icon: Icon(
                      Icons.auto_fix_high_rounded,
                      size: 17,
                      color: _p.primaryLight,
                    ),
                  ),
                  IconButton(
                    visualDensity: VisualDensity.compact,
                    tooltip: ch.muted ? 'Activar audio' : 'Silenciar',
                    onPressed: () async {
                      await _bridge.executeAction({
                        'action': 'set_mute',
                        'source': ch.name,
                        'muted': !ch.muted,
                      });
                      await _refreshState();
                    },
                    icon: Icon(
                      ch.muted
                          ? Icons.volume_off_rounded
                          : Icons.volume_up_rounded,
                      color: ch.muted ? _p.liveRed : const Color(0xFF22C55E),
                      size: 19,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 3),
              ObsVuMeterBar(level: lvl, muted: ch.muted, height: 10),
              SliderTheme(
                data: SliderTheme.of(context).copyWith(
                  trackHeight: 3.5,
                  thumbShape: const RoundSliderThumbShape(
                    enabledThumbRadius: 6.5,
                  ),
                  overlayShape: const RoundSliderOverlayShape(
                    overlayRadius: 13,
                  ),
                ),
                child: Slider(
                  value: vol.clamp(0.0, 1.0),
                  activeColor: ch.muted ? _p.textMuted : _p.primaryLight,
                  inactiveColor: _p.bgWindow,
                  onChanged: (v) {
                    setState(() => _draggingVolumes[ch.name] = v);
                    unawaited(
                      _bridge.executeAction({
                        'action': 'set_volume',
                        'source': ch.name,
                        'volume': v,
                      }),
                    );
                  },
                  onChangeEnd: (v) async {
                    await _bridge.executeAction({
                      'action': 'set_volume',
                      'source': ch.name,
                      'volume': v,
                    });
                    if (mounted) {
                      setState(() => _draggingVolumes.remove(ch.name));
                    }
                    await _refreshState();
                  },
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildVtuberTab() {
    const gestures = [
      ('wave', 'Saludar', Icons.waving_hand_rounded),
      ('happy', 'Feliz', Icons.sentiment_very_satisfied_rounded),
      ('peace', 'Victoria', Icons.emoji_emotions_rounded),
      ('clap', 'Aplaudir', Icons.celebration_rounded),
      ('think', 'Pensar', Icons.psychology_rounded),
      ('dance', 'Bailar', Icons.music_note_rounded),
    ];
    const exprs = [
      ('happy', 'Brillos'),
      ('star', 'Estrellas'),
      ('gloom', 'Gloom'),
      ('cry', 'Lágrimas'),
      ('coat', 'Capa'),
    ];
    const framings = [
      ('full', 'Completo'),
      ('bust', 'Busto'),
      ('closeup', 'Primer Plano'),
    ];

    return ListView(
      padding: const EdgeInsets.all(10),
      children: [
        const Text(
          'Gestos rápidos (1 toque)',
          style: TextStyle(
            fontSize: 12,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 6),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: gestures.map((g) {
            final selected = _activeVtuberGesture == g.$1;
            return ChoiceChip(
              avatar: Icon(
                g.$3,
                size: 16,
                color: selected ? Colors.white : const Color(0xFF38BDF8),
              ),
              label: Text(
                g.$2,
                style: const TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w600,
                ),
              ),
              selected: selected,
              selectedColor: const Color(0xFF2563EB),
              backgroundColor: const Color(0xFF1A2336),
              onSelected: (_) async {
                setState(() => _activeVtuberGesture = g.$1);
                await _bridge.triggerVtuberGesture(g.$1, durationMs: 4500);
              },
            );
          }).toList(),
        ),
        const SizedBox(height: 12),
        const Text(
          'Expresiones Live2D (Toggle)',
          style: TextStyle(
            fontSize: 12,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 6),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: [
            ...exprs.map((e) {
              final on = _vtuberExpr[e.$1] ?? false;
              return FilterChip(
                label: Text(
                  e.$2,
                  style: const TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                  ),
                ),
                selected: on,
                selectedColor: const Color(0xFF7C3AED),
                backgroundColor: const Color(0xFF1A2336),
                onSelected: (val) async {
                  setState(() => _vtuberExpr[e.$1] = val);
                  await _bridge.setVtuberExpression(e.$1, val);
                },
              );
            }),
            ActionChip(
              avatar: const Icon(Icons.refresh_rounded, size: 16),
              label: const Text('Neutral', style: TextStyle(fontSize: 12)),
              backgroundColor: const Color(0xFF334155),
              onPressed: () async {
                setState(() {
                  _activeVtuberGesture = '';
                  for (final k in _vtuberExpr.keys) {
                    _vtuberExpr[k] = false;
                  }
                });
                await _bridge.triggerVtuberGesture('reset', durationMs: 500);
              },
            ),
          ],
        ),
        const SizedBox(height: 12),
        const Text(
          'Encuadre de cámara VTuber',
          style: TextStyle(
            fontSize: 12,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 6),
        Row(
          children: framings.map((f) {
            return Expanded(
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 3),
                child: OutlinedButton(
                  style: OutlinedButton.styleFrom(
                    foregroundColor: Colors.white,
                    backgroundColor: const Color(0xFF1A2336),
                    side: const BorderSide(color: Color(0xFF2B3A55)),
                    padding: const EdgeInsets.symmetric(vertical: 10),
                  ),
                  onPressed: () async {
                    await _bridge.setVtuberFraming(f.$1);
                    _showSnack('Encuadre: ${f.$2}');
                  },
                  child: Text(f.$2, style: const TextStyle(fontSize: 11.5)),
                ),
              ),
            );
          }).toList(),
        ),
      ],
    );
  }

  Widget _buildBrowserDocksTab() {
    final hasDocks = _browserDocks.isNotEmpty;
    final active = hasDocks
        ? _browserDocks[_selectedDockIndex.clamp(0, _browserDocks.length - 1)]
        : null;

    return Column(
      children: [
        // Saved docks selector + add button
        Container(
          padding: const EdgeInsets.fromLTRB(8, 5, 8, 4),
          color: _p.bgWindow,
          child: Row(
            children: [
              if (_dockExpanded) ...[
                OutlinedButton.icon(
                  style: OutlinedButton.styleFrom(
                    backgroundColor: _p.bgButton,
                    foregroundColor: _p.text,
                    side: BorderSide(color: _p.borderStrong),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(4),
                    ),
                    padding: const EdgeInsets.symmetric(
                      horizontal: 10,
                      vertical: 4,
                    ),
                    minimumSize: const Size(0, 30),
                  ),
                  onPressed: () {
                    setState(() => _dockExpanded = false);
                    _scheduleBrowserDockSync();
                  },
                  icon: Icon(
                    Icons.close_fullscreen_rounded,
                    size: 14,
                    color: _p.primaryLight,
                  ),
                  label: const Text(
                    'Volver',
                    style: TextStyle(
                      fontSize: 11.5,
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                ),
                const SizedBox(width: 6),
              ],
              Expanded(
                child: SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  child: Row(
                    children: [
                      for (int i = 0; i < _browserDocks.length; i++) ...[
                        Padding(
                          padding: const EdgeInsets.only(right: 5),
                          child: ChoiceChip(
                            visualDensity: VisualDensity.compact,
                            label: Text(
                              _browserDocks[i].title,
                              style: TextStyle(
                                fontSize: 11.5,
                                fontWeight: FontWeight.w700,
                                color: i == _selectedDockIndex
                                    ? Colors.white
                                    : _p.text,
                              ),
                            ),
                            selected: i == _selectedDockIndex,
                            selectedColor: _p.primary,
                            backgroundColor: _p.bgButton,
                            onSelected: (_) {
                              setState(() => _selectedDockIndex = i);
                              _scheduleBrowserDockSync();
                            },
                          ),
                        ),
                      ],
                      ActionChip(
                        visualDensity: VisualDensity.compact,
                        avatar: Icon(
                          Icons.add_rounded,
                          size: 15,
                          color: _p.primaryLight,
                        ),
                        label: Text(
                          'Nuevo',
                          style: TextStyle(
                            fontSize: 11.5,
                            fontWeight: FontWeight.w700,
                            color: _p.text,
                          ),
                        ),
                        backgroundColor: _p.bgButton,
                        onPressed: () => _openBrowserDockEditor(null),
                      ),
                    ],
                  ),
                ),
              ),
            ],
          ),
        ),
        if (active != null) ...[
          // Browser controls bar (Back, Forward, Reload, PC/Mobile, Edit, Expand)
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
            decoration: BoxDecoration(
              color: _p.bgBase,
              border: Border(bottom: BorderSide(color: _p.border)),
            ),
            child: Row(
              children: [
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: 'Atrás',
                  onPressed: () =>
                      _bridge.browserDockNavigate(active.nativeId, 1),
                  icon: const Icon(Icons.arrow_back_rounded, size: 18),
                ),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: 'Adelante',
                  onPressed: () =>
                      _bridge.browserDockNavigate(active.nativeId, 2),
                  icon: const Icon(Icons.arrow_forward_rounded, size: 18),
                ),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: 'Recargar',
                  onPressed: () =>
                      _bridge.browserDockNavigate(active.nativeId, 0),
                  icon: const Icon(Icons.refresh_rounded, size: 18),
                ),
                TextButton(
                  style: TextButton.styleFrom(
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                    minimumSize: const Size(0, 30),
                  ),
                  onPressed: () async {
                    setState(() => active.desktop = !active.desktop);
                    await _bridge.browserDockNavigate(active.nativeId, 3);
                    await _bridge.saveBrowserDocks(_browserDocks);
                  },
                  child: Text(
                    active.desktop ? 'PC' : 'Móvil',
                    style: const TextStyle(
                      fontSize: 11.5,
                      fontWeight: FontWeight.w800,
                      color: Color(0xFF38BDF8),
                    ),
                  ),
                ),
                const Spacer(),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: 'Editar panel',
                  onPressed: () => _openBrowserDockEditor(_selectedDockIndex),
                  icon: const Icon(Icons.edit_rounded, size: 17),
                ),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: _dockExpanded ? 'Reducir' : 'Pantalla completa',
                  onPressed: () {
                    setState(() => _dockExpanded = !_dockExpanded);
                    _scheduleBrowserDockSync();
                  },
                  icon: Icon(
                    _dockExpanded
                        ? Icons.close_fullscreen_rounded
                        : Icons.open_in_full_rounded,
                    size: 17,
                    color: const Color(0xFF38BDF8),
                  ),
                ),
              ],
            ),
          ),
          // Native Mozilla GeckoView renders into this exact rectangle!
          Expanded(
            child: Container(
              key: _browserSlotKey,
              color: const Color(0xFF181A20),
              alignment: Alignment.center,
              child: const Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  SizedBox(
                    width: 24,
                    height: 24,
                    child: CircularProgressIndicator(strokeWidth: 2.2),
                  ),
                  SizedBox(height: 10),
                  Text(
                    'Cargando Mozilla Firefox (GeckoView)...',
                    style: TextStyle(fontSize: 12, color: Color(0xFF94A3B8)),
                  ),
                ],
              ),
            ),
          ),
        ] else
          Expanded(
            child: Center(
              child: Padding(
                padding: const EdgeInsets.all(20),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    const Icon(
                      Icons.language_rounded,
                      size: 42,
                      color: Color(0xFF475569),
                    ),
                    const SizedBox(height: 10),
                    const Text(
                      'No tenés paneles de navegador guardados',
                      style: TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                    const SizedBox(height: 6),
                    const Text(
                      'Agregá YouTube Studio, Facebook, Twitch o tu chat (sincronizados con Escritorio y con motor Firefox GeckoView).',
                      textAlign: TextAlign.center,
                      style: TextStyle(fontSize: 12, color: Color(0xFF94A3B8)),
                    ),
                    const SizedBox(height: 14),
                    FilledButton.icon(
                      onPressed: () => _openBrowserDockEditor(null),
                      icon: const Icon(Icons.add_rounded),
                      label: const Text('Agregar panel navegador'),
                    ),
                  ],
                ),
              ),
            ),
          ),
      ],
    );
  }

  Future<void> _openBrowserDockEditor(int? editIndex) async {
    await _withDockSuspended(() async {
      final existing =
          (editIndex != null &&
              editIndex >= 0 &&
              editIndex < _browserDocks.length)
          ? _browserDocks[editIndex]
          : null;
      final titleCtrl = TextEditingController(text: existing?.title ?? '');
      final urlCtrl = TextEditingController(text: existing?.url ?? 'https://');
      bool desktop = existing?.desktop ?? true;

      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: const Color(0xFF0E1525),
        shape: const RoundedRectangleBorder(
          borderRadius: BorderRadius.vertical(top: Radius.circular(20)),
        ),
        builder: (ctx) {
          return StatefulBuilder(
            builder: (ctx, setSheet) {
              final mq = MediaQuery.of(ctx);
              final kb = mq.viewInsets.bottom;
              final maxH = (mq.size.height - kb - mq.viewPadding.top - 16)
                  .clamp(110.0, mq.size.height * 0.9);
              return Padding(
                padding: EdgeInsets.only(bottom: kb),
                child: SafeArea(
                  top: false,
                  child: ConstrainedBox(
                    constraints: BoxConstraints(maxHeight: maxH),
                    child: SingleChildScrollView(
                      padding: const EdgeInsets.fromLTRB(18, 14, 18, 18),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              const Icon(
                                Icons.language_rounded,
                                color: Color(0xFF38BDF8),
                              ),
                              const SizedBox(width: 8),
                              Text(
                                existing == null
                                    ? 'Nuevo panel navegador'
                                    : 'Editar panel navegador',
                                style: const TextStyle(
                                  fontSize: 16,
                                  fontWeight: FontWeight.w800,
                                ),
                              ),
                              const Spacer(),
                              if (existing != null)
                                TextButton.icon(
                                  onPressed: () async {
                                    final delId = existing.nativeId;
                                    setState(() {
                                      _browserDocks.removeAt(editIndex!);
                                      _startedDockIds.remove(delId);
                                      if (_selectedDockIndex >=
                                          _browserDocks.length) {
                                        _selectedDockIndex =
                                            _browserDocks.isEmpty
                                            ? 0
                                            : _browserDocks.length - 1;
                                      }
                                    });
                                    await _bridge.browserDockDestroy(delId);
                                    await _bridge.saveBrowserDocks(
                                      _browserDocks,
                                    );
                                    if (ctx.mounted) Navigator.pop(ctx);
                                    _showSnack('Panel eliminado');
                                  },
                                  icon: const Icon(
                                    Icons.delete_outline_rounded,
                                    size: 17,
                                    color: Color(0xFFEF4444),
                                  ),
                                  label: const Text(
                                    'Eliminar',
                                    style: TextStyle(color: Color(0xFFEF4444)),
                                  ),
                                ),
                              IconButton(
                                onPressed: () => Navigator.pop(ctx),
                                icon: const Icon(Icons.close_rounded),
                              ),
                            ],
                          ),
                          const SizedBox(height: 10),
                          TextField(
                            controller: titleCtrl,
                            decoration: InputDecoration(
                              labelText:
                                  'Nombre del panel (ej. YouTube, Chat, Facebook)',
                              filled: true,
                              fillColor: const Color(0xFF0B1220),
                              border: OutlineInputBorder(
                                borderRadius: BorderRadius.circular(10),
                              ),
                              isDense: true,
                            ),
                          ),
                          const SizedBox(height: 10),
                          TextField(
                            controller: urlCtrl,
                            keyboardType: TextInputType.url,
                            decoration: InputDecoration(
                              labelText: 'URL (ej. https://studio.youtube.com)',
                              filled: true,
                              fillColor: const Color(0xFF0B1220),
                              border: OutlineInputBorder(
                                borderRadius: BorderRadius.circular(10),
                              ),
                              isDense: true,
                            ),
                          ),
                          const SizedBox(height: 8),
                          SwitchListTile(
                            dense: true,
                            contentPadding: EdgeInsets.zero,
                            title: const Text(
                              'Modo Escritorio (PC)',
                              style: TextStyle(fontSize: 13),
                            ),
                            subtitle: const Text(
                              'Recomendado para YouTube Studio y paneles web',
                              style: TextStyle(
                                fontSize: 11,
                                color: Color(0xFF94A3B8),
                              ),
                            ),
                            value: desktop,
                            onChanged: (v) => setSheet(() => desktop = v),
                          ),
                          const SizedBox(height: 10),
                          SizedBox(
                            width: double.infinity,
                            child: FilledButton.icon(
                              onPressed: () async {
                                final t = titleCtrl.text.trim();
                                final u = urlCtrl.text.trim();
                                if (t.isEmpty || u.isEmpty) {
                                  _showSnack(
                                    'Completa nombre y URL',
                                    isError: true,
                                  );
                                  return;
                                }
                                if (existing != null) {
                                  setState(() {
                                    existing.title = t;
                                    existing.url = u;
                                    existing.desktop = desktop;
                                  });
                                  await _bridge.browserDockUpsert(
                                    existing.nativeId,
                                    existing.url,
                                    existing.desktop,
                                  );
                                } else {
                                  final created = ObsBrowserDock(
                                    uuid:
                                        '${DateTime.now().microsecondsSinceEpoch.toRadixString(16)}dock',
                                    title: t,
                                    url: u,
                                    desktop: desktop,
                                  );
                                  setState(() {
                                    _browserDocks.add(created);
                                    _selectedDockIndex =
                                        _browserDocks.length - 1;
                                  });
                                }
                                await _bridge.saveBrowserDocks(_browserDocks);
                                if (ctx.mounted) Navigator.pop(ctx);
                                _showSnack(
                                  'Panel guardado (sincronizado con Escritorio)',
                                );
                              },
                              icon: const Icon(Icons.check_rounded),
                              label: const Text('Guardar panel'),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              );
            },
          );
        },
      );
      Future<void>.delayed(const Duration(milliseconds: 600), () {
        titleCtrl.dispose();
        urlCtrl.dispose();
      });
    });
  }
}

/// Full OBS Studio Settings screen (shared directly with OBS basic.ini & service.json).
class ObsSettingsScreen extends StatefulWidget {
  final ObsBridge bridge;
  final ObsThemePalette palette;
  final ObsDirectSettings initialSettings;
  final String initialUiMode;
  final ObsStudioState state;
  final bool hasDesktopFallback;
  final ValueChanged<String> onUiModeChanged;
  final ValueChanged<String> onThemeChanged;
  final Future<void> Function() onSwitchDesktop;
  final Future<void> Function() onSwitchCompose;
  final Future<void> Function() onOpenSafeLock;

  const ObsSettingsScreen({
    super.key,
    required this.bridge,
    required this.palette,
    required this.initialSettings,
    required this.initialUiMode,
    required this.state,
    required this.hasDesktopFallback,
    required this.onUiModeChanged,
    required this.onThemeChanged,
    required this.onSwitchDesktop,
    required this.onSwitchCompose,
    required this.onOpenSafeLock,
  });

  @override
  State<ObsSettingsScreen> createState() => _ObsSettingsScreenState();
}

class _ObsSettingsScreenState extends State<ObsSettingsScreen>
    with SingleTickerProviderStateMixin {
  late final TabController _tabs;
  late ObsDirectSettings _cfg;
  late String _uiMode;
  late TextEditingController _serverCtrl;
  late TextEditingController _keyCtrl;
  late TextEditingController _recPathCtrl;
  bool _obscureKey = true;
  bool _saving = false;
  bool _ndiBusy = false;

  @override
  void initState() {
    super.initState();
    _tabs = TabController(length: 4, vsync: this);
    _cfg = widget.initialSettings;
    _uiMode = widget.initialUiMode;
    _serverCtrl = TextEditingController(text: _cfg.server);
    _keyCtrl = TextEditingController(text: _cfg.key);
    _recPathCtrl = TextEditingController(text: _cfg.recPath);
  }

  @override
  void dispose() {
    _tabs.dispose();
    _serverCtrl.dispose();
    _keyCtrl.dispose();
    _recPathCtrl.dispose();
    super.dispose();
  }

  Future<void> _saveAll() async {
    setState(() => _saving = true);
    _cfg.server = _serverCtrl.text.trim();
    _cfg.key = _keyCtrl.text.trim();
    _cfg.recPath = _recPathCtrl.text.trim();
    final ok = await widget.bridge.saveSettings(_cfg);
    await widget.bridge.setDefaultUiMode(_uiMode);
    widget.onUiModeChanged(_uiMode);
    if (!mounted) return;
    setState(() => _saving = false);
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          ok
              ? 'Ajustes guardados en el perfil OBS'
              : 'Error al guardar ajustes',
        ),
        backgroundColor: ok ? const Color(0xFF065F46) : const Color(0xFF991B1B),
      ),
    );
    if (ok) Navigator.pop(context);
  }

  Future<void> _installNdiRuntime() async {
    final file = await widget.bridge.pickFile(
      extensions: const ['so', 'zip', 'aar', 'apk'],
    );
    if (file == null || !mounted) return;
    setState(() => _ndiBusy = true);
    final result = await widget.bridge.installNdiRuntime(file.path);
    if (!mounted) return;
    setState(() => _ndiBusy = false);
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(result.message),
        backgroundColor: result.ok
            ? const Color(0xFF065F46)
            : const Color(0xFF991B1B),
        duration: const Duration(seconds: 5),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final pal = obsThemeForId(_cfg.theme);
    return Scaffold(
      backgroundColor: pal.bgWindow,
      appBar: AppBar(
        backgroundColor: pal.bgBase,
        foregroundColor: pal.text,
        title: Row(
          children: [
            Image.asset('assets/obs_logo.png', width: 22, height: 22),
            const SizedBox(width: 8),
            const Text(
              'Ajustes de OBS Studio',
              style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
            ),
          ],
        ),
        actions: [
          Padding(
            padding: const EdgeInsets.only(right: 10),
            child: FilledButton.icon(
              onPressed: _saving ? null : _saveAll,
              icon: const Icon(Icons.save_rounded, size: 16),
              label: Text(_saving ? 'Guardando...' : 'Aplicar'),
            ),
          ),
        ],
        bottom: TabBar(
          controller: _tabs,
          indicatorColor: const Color(0xFF38BDF8),
          labelColor: const Color(0xFF38BDF8),
          unselectedLabelColor: const Color(0xFF94A3B8),
          tabs: const [
            Tab(icon: Icon(Icons.sensors_rounded, size: 18), text: 'Emisión'),
            Tab(icon: Icon(Icons.tune_rounded, size: 18), text: 'Salida'),
            Tab(
              icon: Icon(Icons.aspect_ratio_rounded, size: 18),
              text: 'Video',
            ),
            Tab(
              icon: Icon(Icons.settings_applications_rounded, size: 18),
              text: 'Audio / App',
            ),
          ],
        ),
      ),
      body: TabBarView(
        controller: _tabs,
        children: [
          _buildStreamTab(),
          _buildOutputTab(),
          _buildVideoTab(),
          _buildAudioAndGeneralTab(),
        ],
      ),
    );
  }

  Widget _buildStreamTab() {
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          'Plataforma de transmisión',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: kStreamPlatforms.map((p) {
            final active = _cfg.platform == p.id;
            return ChoiceChip(
              avatar: Icon(
                p.icon,
                size: 16,
                color: active ? Colors.white : p.accent,
              ),
              label: Text(
                p.label,
                style: const TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.w700,
                ),
              ),
              selected: active,
              selectedColor: p.accent.withValues(alpha: 0.85),
              backgroundColor: const Color(0xFF1A2336),
              onSelected: (_) {
                setState(() {
                  _cfg.platform = p.id;
                  _serverCtrl.text = p.defaultServer;
                });
              },
            );
          }).toList(),
        ),
        const SizedBox(height: 16),
        TextField(
          controller: _serverCtrl,
          decoration: InputDecoration(
            labelText: 'Servidor (RTMP / RTMPS / SRT)',
            filled: true,
            fillColor: const Color(0xFF131B2B),
            border: OutlineInputBorder(borderRadius: BorderRadius.circular(10)),
          ),
        ),
        const SizedBox(height: 12),
        TextField(
          controller: _keyCtrl,
          obscureText: _obscureKey,
          decoration: InputDecoration(
            labelText: 'Clave de transmisión (Stream Key)',
            filled: true,
            fillColor: const Color(0xFF131B2B),
            border: OutlineInputBorder(borderRadius: BorderRadius.circular(10)),
            suffixIcon: IconButton(
              onPressed: () => setState(() => _obscureKey = !_obscureKey),
              icon: Icon(
                _obscureKey
                    ? Icons.visibility_rounded
                    : Icons.visibility_off_rounded,
              ),
            ),
          ),
        ),
        const SizedBox(height: 12),
        SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: const Text('Reconexión automática'),
          subtitle: const Text('Reintenta automáticamente si cae la red'),
          value: _cfg.reconnect,
          onChanged: (v) => setState(() => _cfg.reconnect = v),
        ),
      ],
    );
  }

  Widget _buildOutputTab() {
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          'Codificador de video por hardware',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: [
            for (final opt in const [
              ('android_mediacodec_h264', 'H.264 (MediaCodec GPU)'),
              ('android_mediacodec_hevc', 'HEVC / H.265 (GPU)'),
              ('android_cpu_h264', 'H.264 (CPU Android)'),
              ('obs_x264', 'x264 (CPU PC)'),
            ])
              ChoiceChip(
                label: Text(opt.$2),
                selected: _cfg.encoder == opt.$1,
                onSelected: (_) => setState(() => _cfg.encoder = opt.$1),
              ),
          ],
        ),
        const SizedBox(height: 18),
        Row(
          children: [
            const Text(
              'Bitrate de video',
              style: TextStyle(fontWeight: FontWeight.w700),
            ),
            const Spacer(),
            Text(
              '${_cfg.vBitrate} kbps',
              style: const TextStyle(
                color: Color(0xFF38BDF8),
                fontWeight: FontWeight.w800,
              ),
            ),
          ],
        ),
        Slider(
          min: 1000,
          max: 20000,
          divisions: 38,
          value: _cfg.vBitrate.toDouble().clamp(1000, 20000),
          onChanged: (v) =>
              setState(() => _cfg.vBitrate = (v / 500).round() * 500),
        ),
        const SizedBox(height: 12),
        const Text(
          'Bitrate de audio (AAC)',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          children: [96, 128, 160, 192, 256, 320].map((b) {
            return ChoiceChip(
              label: Text('$b kbps'),
              selected: _cfg.aBitrate == b,
              onSelected: (_) => setState(() => _cfg.aBitrate = b),
            );
          }).toList(),
        ),
        const SizedBox(height: 18),
        const Text(
          'Formato de grabación',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        SegmentedButton<String>(
          segments: const [
            ButtonSegment(value: 'mp4', label: Text('MP4 Híbrido')),
            ButtonSegment(value: 'mov', label: Text('MOV')),
            ButtonSegment(value: 'flv', label: Text('FLV')),
            ButtonSegment(value: 'mkv', label: Text('MKV')),
            ButtonSegment(value: 'ts', label: Text('TS')),
          ],
          selected: {
            ({'mov', 'flv', 'mkv', 'ts'}.contains(_cfg.recFormat))
                ? _cfg.recFormat
                : 'mp4',
          },
          onSelectionChanged: (s) => setState(() => _cfg.recFormat = s.first),
        ),
        const SizedBox(height: 14),
        const Text(
          'Pistas de audio de la grabación',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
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
                  'Pista ${i + 1}',
                  style: const TextStyle(fontSize: 11),
                ),
                selected: (_cfg.recTracks & (1 << i)) != 0,
                onSelected: _cfg.recFormat == 'flv' && i > 0
                    ? null
                    : (selected) => setState(() {
                        if (selected) {
                          _cfg.recTracks |= 1 << i;
                        } else {
                          _cfg.recTracks &= ~(1 << i);
                          if (_cfg.recTracks == 0) _cfg.recTracks = 1;
                        }
                      }),
              ),
          ],
        ),
        const SizedBox(height: 4),
        Text(
          _cfg.recFormat == 'flv'
              ? 'FLV solo admite la Pista 1.'
              : 'Activa varias pistas para grabar mezclas independientes. Asigna las fuentes desde Audio > Audio avanzado.',
          style: const TextStyle(fontSize: 10.5, color: Color(0xFF94A3B8)),
        ),
        const SizedBox(height: 14),
        TextField(
          controller: _recPathCtrl,
          decoration: InputDecoration(
            labelText: 'Carpeta de grabaciones',
            suffixIcon: IconButton(
              tooltip: 'Elegir carpeta',
              icon: const Icon(Icons.folder_open),
              onPressed: () async {
                final path = await widget.bridge.pickRecordingDirectory();
                if (mounted && path != null && path.isNotEmpty) {
                  _recPathCtrl.text = path;
                }
              },
            ),
            filled: true,
            fillColor: const Color(0xFF131B2B),
            border: OutlineInputBorder(borderRadius: BorderRadius.circular(10)),
          ),
        ),
      ],
    );
  }

  Widget _buildVideoTab() {
    const resolutions = [
      (1920, 1080, '1080p Horizontal (1920×1080)'),
      (1280, 720, '720p Horizontal (1280×720)'),
      (1080, 1920, '1080p Vertical (1080×1920)'),
      (720, 1280, '720p Vertical (720×1280)'),
    ];
    final locked = widget.state.streaming || widget.state.recording;
    final renderer = _cfg.graphicsRenderer.trim();

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        if (Theme.of(context).platform == TargetPlatform.android) ...[
          const Text(
            'Controlador gráfico activo',
            style: TextStyle(
              fontSize: 13,
              fontWeight: FontWeight.w700,
              color: Color(0xFF94A3B8),
            ),
          ),
          const SizedBox(height: 4),
          Text(renderer.isEmpty ? 'Sin datos del motor gráfico' : renderer),
          Align(
            alignment: Alignment.centerLeft,
            child: TextButton.icon(
              onPressed: locked
                  ? null
                  : () async {
                      final opened = await widget.bridge
                          .openGraphicsDriverSettings();
                      if (opened || !mounted) return;
                      ScaffoldMessenger.of(context).showSnackBar(
                        const SnackBar(
                          content: Text(
                            'No se pudo abrir el selector de controlador gráfico.',
                          ),
                        ),
                      );
                    },
              icon: const Icon(Icons.settings_rounded, size: 17),
              label: const Text('Cambiar controlador gráfico'),
            ),
          ),
          const Text(
            'OBS se reinicia para aplicar el controlador seleccionado.',
            style: TextStyle(fontSize: 11, color: Color(0xFF94A3B8)),
          ),
          const Divider(height: 24),
        ],
        if (locked)
          Container(
            margin: const EdgeInsets.only(bottom: 12),
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: const Color(0xFF78350F).withValues(alpha: 0.4),
              borderRadius: BorderRadius.circular(10),
              border: Border.all(color: const Color(0xFFF59E0B)),
            ),
            child: const Text(
              'Detené la transmisión/grabación para aplicar cambios de resolución o FPS en vivo.',
              style: TextStyle(fontSize: 12, color: Color(0xFFFDE68A)),
            ),
          ),
        const Text(
          'Resolución de lienzo (Base)',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        ...resolutions.map((r) {
          final sel = _cfg.baseW == r.$1 && _cfg.baseH == r.$2;
          return ListTile(
            dense: true,
            leading: Icon(
              sel ? Icons.radio_button_checked : Icons.radio_button_off,
              color: sel ? const Color(0xFF3B82F6) : const Color(0xFF64748B),
              size: 20,
            ),
            title: Text(r.$3, style: const TextStyle(fontSize: 13)),
            onTap: () => setState(() {
              _cfg.baseW = r.$1;
              _cfg.baseH = r.$2;
            }),
          );
        }),
        const Divider(height: 24),
        const Text(
          'Resolución de salida (Stream / Grabación)',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        ...resolutions.map((r) {
          final sel = _cfg.outW == r.$1 && _cfg.outH == r.$2;
          return ListTile(
            dense: true,
            leading: Icon(
              sel ? Icons.radio_button_checked : Icons.radio_button_off,
              color: sel ? const Color(0xFF3B82F6) : const Color(0xFF64748B),
              size: 20,
            ),
            title: Text(r.$3, style: const TextStyle(fontSize: 13)),
            onTap: () => setState(() {
              _cfg.outW = r.$1;
              _cfg.outH = r.$2;
            }),
          );
        }),
        const Divider(height: 24),
        const Text(
          'Fotogramas por segundo (FPS)',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        SegmentedButton<int>(
          segments: const [
            ButtonSegment(value: 30, label: Text('30 FPS')),
            ButtonSegment(value: 60, label: Text('60 FPS')),
          ],
          selected: {_cfg.fps >= 45 ? 60 : 30},
          onSelectionChanged: (s) => setState(() => _cfg.fps = s.first),
        ),
      ],
    );
  }

  Widget _buildAudioAndGeneralTab() {
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          'Frecuencia de muestreo de audio',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        SegmentedButton<int>(
          segments: const [
            ButtonSegment(value: 48000, label: Text('48 kHz')),
            ButtonSegment(value: 44100, label: Text('44.1 kHz')),
          ],
          selected: {_cfg.sampleRate == 44100 ? 44100 : 48000},
          onSelectionChanged: (s) => setState(() => _cfg.sampleRate = s.first),
        ),
        const SizedBox(height: 16),
        const Text(
          'Canales de audio',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        SegmentedButton<String>(
          segments: const [
            ButtonSegment(value: 'Stereo', label: Text('Estéreo')),
            ButtonSegment(value: 'Mono', label: Text('Mono')),
          ],
          selected: {_cfg.channels == 'Mono' ? 'Mono' : 'Stereo'},
          onSelectionChanged: (s) => setState(() => _cfg.channels = s.first),
        ),
        const Divider(height: 28),
        const Text(
          'NDI',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 4),
        const Text(
          'Instala el runtime ARM64 para recibir fuentes NDI por red. Selecciona libndi.so o un ZIP, AAR o APK que la incluya.',
          style: TextStyle(fontSize: 11.5, color: Color(0xFF94A3B8)),
        ),
        const SizedBox(height: 8),
        OutlinedButton.icon(
          onPressed: _ndiBusy ? null : _installNdiRuntime,
          icon: _ndiBusy
              ? const SizedBox(
                  width: 16,
                  height: 16,
                  child: CircularProgressIndicator(strokeWidth: 2),
                )
              : const Icon(Icons.install_mobile_rounded),
          label: Text(_ndiBusy ? 'Instalando NDI…' : 'Instalar runtime NDI'),
        ),
        const Divider(height: 28),
        Text(
          'Tema de OBS Studio (sincronizado con Escritorio)',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: obsThemeForId(_cfg.theme).textMuted,
          ),
        ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: [
            for (final th in kObsThemes)
              InkWell(
                borderRadius: BorderRadius.circular(5),
                onTap: () async {
                  setState(() => _cfg.theme = th.id);
                  widget.onThemeChanged(th.id);
                  await widget.bridge.executeAction({
                    'action': 'set_theme',
                    'theme': th.id,
                  });
                },
                child: Container(
                  width: 112,
                  padding: const EdgeInsets.symmetric(
                    horizontal: 10,
                    vertical: 8,
                  ),
                  decoration: BoxDecoration(
                    color: th.bgBase,
                    borderRadius: BorderRadius.circular(5),
                    border: Border.all(
                      color: obsThemeForId(_cfg.theme).id == th.id
                          ? th.primaryLight
                          : th.borderStrong,
                      width: obsThemeForId(_cfg.theme).id == th.id ? 2 : 1,
                    ),
                  ),
                  child: Row(
                    children: [
                      Container(
                        width: 14,
                        height: 14,
                        decoration: BoxDecoration(
                          color: th.primary,
                          borderRadius: BorderRadius.circular(3),
                          border: Border.all(color: th.primaryLight),
                        ),
                      ),
                      const SizedBox(width: 7),
                      Expanded(
                        child: Text(
                          th.label,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 11.5,
                            fontWeight: FontWeight.w700,
                            color: th.text,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
          ],
        ),
        const Divider(height: 28),
        const Text(
          'Interfaz predeterminada al abrir OBS',
          style: TextStyle(
            fontSize: 13,
            fontWeight: FontWeight.w700,
            color: Color(0xFF94A3B8),
          ),
        ),
        const SizedBox(height: 8),
        SegmentedButton<String>(
          segments: const [
            ButtonSegment(
              value: 'flutter',
              icon: Icon(Icons.phone_android_rounded),
              label: Text('Flutter'),
            ),
            ButtonSegment(
              value: 'compose',
              icon: Icon(Icons.bolt_rounded),
              label: Text('Compose'),
            ),
            ButtonSegment(
              value: 'qt',
              icon: Icon(Icons.desktop_windows_rounded),
              label: Text('Qt'),
            ),
          ],
          selected: {_uiMode},
          onSelectionChanged: (s) => setState(() => _uiMode = s.first),
        ),
        const SizedBox(height: 16),
        FilledButton.tonalIcon(
          onPressed: () async {
            Navigator.pop(context);
            await widget.onOpenSafeLock();
          },
          icon: const Icon(Icons.lock_outline_rounded),
          label: const Text('Modo Directo Seguro (Bloquear pantalla)'),
        ),
        const SizedBox(height: 8),
        OutlinedButton.icon(
          onPressed: widget.bridge.openWebRemoteQr,
          icon: const Icon(Icons.qr_code_2_rounded),
          label: const Text('Control Remoto Web (QR Wi-Fi)'),
        ),
        const SizedBox(height: 8),
        OutlinedButton.icon(
          onPressed: widget.bridge.toggleFloatingOverlay,
          icon: const Icon(Icons.picture_in_picture_alt_rounded),
          label: const Text('Mostrar / ocultar Overlay Flotante'),
        ),
        const SizedBox(height: 8),
        OutlinedButton.icon(
          onPressed: widget.bridge.openFloatingChat,
          icon: const Icon(Icons.chat_bubble_outline_rounded),
          label: const Text('Chat Flotante (Modo Gaming)'),
        ),
        const SizedBox(height: 12),
        FilledButton.tonalIcon(
          onPressed: () async {
            Navigator.pop(context);
            await widget.onSwitchCompose();
          },
          icon: const Icon(Icons.bolt_rounded),
          label: const Text('Cambiar ahora a Compose KMP (Nativo)'),
        ),
        const SizedBox(height: 8),
        if (widget.hasDesktopFallback)
          FilledButton.tonalIcon(
            onPressed: () async {
              Navigator.pop(context);
              await widget.onSwitchDesktop();
            },
            icon: const Icon(Icons.desktop_windows_rounded),
            label: const Text(
              'Cambiar ahora a modo Escritorio (Qt independiente)',
            ),
          ),
        const SizedBox(height: 18),
        Container(
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: const Color(0xFF0B1220),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: const Color(0xFF1F2D45)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text(
                'Estado del motor (Proceso independiente)',
                style: TextStyle(
                  fontWeight: FontWeight.w700,
                  fontSize: 12.5,
                  color: Color(0xFF38BDF8),
                ),
              ),
              const SizedBox(height: 6),
              Text(
                'Arquitectura: libobs directo (Qt6 apagado · 0 MB Qt)',
                style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1)),
              ),
              Text(
                'FPS activos: ${widget.state.fps.toStringAsFixed(1)} · Render: ${widget.state.renderMs.toStringAsFixed(1)} ms',
                style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1)),
              ),
              if (widget.state.tempC > 0 || widget.state.ramMb > 0)
                Text(
                  'Temp: ${widget.state.tempC.toStringAsFixed(1)} °C · Batería: ${widget.state.battery}% · RAM: ${widget.state.ramMb} MB',
                  style: const TextStyle(
                    fontSize: 12,
                    color: Color(0xFFFBBF24),
                  ),
                ),
            ],
          ),
        ),
      ],
    );
  }
}

/// Full-screen OLED Safe Live Lock overlay for long events (matches Qt SafeLock + Compose KMP).
/// Blocks all accidental touches, dims screen brightness, pauses preview GPU rendering,
/// applies subtle minute-by-minute anti-burn-in pixel shift, and unlocks via a 1.2 s long hold.
class _SafeLiveLockOverlay extends StatefulWidget {
  final ObsStudioState state;
  final int extraLiveCount;
  final bool pausePreview;
  final bool dimScreen;
  final ValueChanged<bool> onPausePreviewChanged;
  final ValueChanged<bool> onDimScreenChanged;
  final VoidCallback onUnlock;

  const _SafeLiveLockOverlay({
    required this.state,
    required this.extraLiveCount,
    required this.pausePreview,
    required this.dimScreen,
    required this.onPausePreviewChanged,
    required this.onDimScreenChanged,
    required this.onUnlock,
  });

  @override
  State<_SafeLiveLockOverlay> createState() => _SafeLiveLockOverlayState();
}

class _SafeLiveLockOverlayState extends State<_SafeLiveLockOverlay> {
  static const _driftOffsets = <Offset>[
    Offset(0, 0),
    Offset(6, -4),
    Offset(-6, 4),
    Offset(4, 6),
    Offset(-4, -6),
    Offset(8, 2),
    Offset(-8, -2),
    Offset(0, 5),
  ];

  Timer? _clockTimer;
  Timer? _holdTimer;
  String _clockText = '';
  int _elapsedSecs = 0;
  bool _holding = false;
  double _holdProgress = 0.0;

  @override
  void initState() {
    super.initState();
    _clockText = _formatNow();
    _clockTimer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (!mounted) return;
      setState(() {
        _clockText = _formatNow();
        _elapsedSecs++;
      });
    });
  }

  @override
  void dispose() {
    _clockTimer?.cancel();
    _holdTimer?.cancel();
    super.dispose();
  }

  static String _formatNow() {
    final now = DateTime.now();
    String p2(int v) => v < 10 ? '0$v' : '$v';
    return '${p2(now.hour)}:${p2(now.minute)}:${p2(now.second)}';
  }

  void _startHold() {
    _holdTimer?.cancel();
    setState(() {
      _holding = true;
      _holdProgress = 0.0;
    });
    const totalSteps = 60; // 60 * 20 ms = 1200 ms (matches Qt SafeLock)
    int step = 0;
    _holdTimer = Timer.periodic(const Duration(milliseconds: 20), (t) {
      step++;
      if (!mounted || !_holding) {
        t.cancel();
        return;
      }
      if (step >= totalSteps) {
        t.cancel();
        setState(() {
          _holding = false;
          _holdProgress = 1.0;
        });
        widget.onUnlock();
      } else {
        setState(() => _holdProgress = step / totalSteps);
      }
    });
  }

  void _cancelHold() {
    _holdTimer?.cancel();
    if (_holding || _holdProgress > 0.0) {
      setState(() {
        _holding = false;
        _holdProgress = 0.0;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final st = widget.state;
    final totalLive = (st.streaming ? 1 : 0) + widget.extraLiveCount;
    final anyLive = totalLive > 0;
    final rec = st.recording;

    final String badgeText;
    final Color badgeColor;
    if (anyLive && rec) {
      badgeText = totalLive > 1
          ? '● EN VIVO ×$totalLive  ·  ● GRABANDO  ·  PANTALLA BLOQUEADA'
          : '● EN VIVO  ·  ● GRABANDO  ·  PANTALLA BLOQUEADA';
      badgeColor = const Color(0xFFF87171);
    } else if (anyLive) {
      badgeText = totalLive > 1
          ? '● EN VIVO ×$totalLive  ·  PANTALLA BLOQUEADA'
          : '● EN VIVO  ·  PANTALLA BLOQUEADA';
      badgeColor = const Color(0xFFF87171);
    } else if (rec) {
      badgeText = '● GRABANDO  ·  PANTALLA BLOQUEADA';
      badgeColor = const Color(0xFFFBBF24);
    } else {
      badgeText = 'MODO DIRECTO SEGURO  ·  TOQUES BLOQUEADOS';
      badgeColor = const Color(0xFF60A5FA);
    }

    final dim = widget.dimScreen;
    final textAlpha = dim ? 0.78 : 1.0;
    final drift = _driftOffsets[(_elapsedSecs ~/ 60) % _driftOffsets.length];

    final healthParts = <String>[if (st.appVersion.isNotEmpty) st.appVersion];
    if (st.battery >= 0) {
      healthParts.add('Batería: ${st.battery}%${st.charging ? "+" : ""}');
    }
    if (st.tempC > 0) {
      healthParts.add('Temp: ${st.tempC.toStringAsFixed(1)} °C');
    }
    if (st.fps > 0) {
      healthParts.add('${st.fps.round()} FPS');
    }
    if (st.streaming && st.streamBitrateKbps > 0) {
      healthParts.add('${st.streamBitrateKbps.round()} kbps');
    }

    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: () {},
      child: Material(
        color: dim ? Colors.black : const Color(0xFF020617),
        child: SafeArea(
          child: Center(
            child: SingleChildScrollView(
              padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 20),
              child: Transform.translate(
                offset: drift,
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 460),
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 14,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: badgeColor.withValues(alpha: 0.16),
                          borderRadius: BorderRadius.circular(999),
                          border: Border.all(
                            color: badgeColor.withValues(alpha: 0.7),
                          ),
                        ),
                        child: Text(
                          badgeText,
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            color: badgeColor.withValues(alpha: textAlpha),
                            fontWeight: FontWeight.w700,
                            fontSize: 12,
                          ),
                        ),
                      ),
                      const SizedBox(height: 14),
                      Text(
                        _clockText,
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          color: const Color(
                            0xFFF8FAFC,
                          ).withValues(alpha: textAlpha),
                          fontSize: 44,
                          fontWeight: FontWeight.w700,
                          fontFeatures: const [FontFeature.tabularFigures()],
                        ),
                      ),
                      if (st.streaming || st.recording) ...[
                        const SizedBox(height: 10),
                        Wrap(
                          spacing: 10,
                          runSpacing: 6,
                          alignment: WrapAlignment.center,
                          children: [
                            if (st.streaming)
                              _lockTimerChip(
                                'EN VIVO ${formatDurationHms(st.streamSec)}',
                                const Color(0xFFF87171),
                                textAlpha,
                              ),
                            if (st.recording)
                              _lockTimerChip(
                                'REC ${formatDurationHms(st.recSec)}',
                                const Color(0xFFFBBF24),
                                textAlpha,
                              ),
                          ],
                        ),
                      ],
                      if (st.activeScene.isNotEmpty) ...[
                        const SizedBox(height: 12),
                        Text(
                          'Escena activa: ${st.activeScene}',
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            color: const Color(
                              0xFF94A3B8,
                            ).withValues(alpha: textAlpha),
                            fontSize: 15,
                            fontWeight: FontWeight.w500,
                          ),
                        ),
                      ],
                      if (healthParts.isNotEmpty) ...[
                        const SizedBox(height: 8),
                        Text(
                          healthParts.join('  ·  '),
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            color: const Color(
                              0xFFCBD5E1,
                            ).withValues(alpha: textAlpha),
                            fontSize: 13,
                          ),
                        ),
                      ],
                      const SizedBox(height: 18),
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: const Color(
                            0xFF0F172A,
                          ).withValues(alpha: dim ? 0.55 : 0.85),
                          borderRadius: BorderRadius.circular(14),
                          border: Border.all(
                            color: const Color(
                              0xFF334155,
                            ).withValues(alpha: 0.6),
                          ),
                        ),
                        child: Column(
                          children: [
                            CheckboxListTile(
                              dense: true,
                              contentPadding: const EdgeInsets.symmetric(
                                horizontal: 4,
                              ),
                              controlAffinity: ListTileControlAffinity.leading,
                              value: widget.pausePreview,
                              onChanged: (v) =>
                                  widget.onPausePreviewChanged(v ?? true),
                              title: Text(
                                'Pausar vista previa principal',
                                style: TextStyle(
                                  color: const Color(
                                    0xFFE2E8F0,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 13,
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                              subtitle: Text(
                                'Ahorra GPU, batería y calor (emisión y grabación siguen activas)',
                                style: TextStyle(
                                  color: const Color(
                                    0xFF94A3B8,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 11,
                                ),
                              ),
                            ),
                            CheckboxListTile(
                              dense: true,
                              contentPadding: const EdgeInsets.symmetric(
                                horizontal: 4,
                              ),
                              controlAffinity: ListTileControlAffinity.leading,
                              value: widget.dimScreen,
                              onChanged: (v) =>
                                  widget.onDimScreenChanged(v ?? true),
                              title: Text(
                                'Atenuar brillo al mínimo (OLED negro)',
                                style: TextStyle(
                                  color: const Color(
                                    0xFFE2E8F0,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 13,
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                              subtitle: Text(
                                'Ideal para eventos largos en trípode o bolsillo',
                                style: TextStyle(
                                  color: const Color(
                                    0xFF94A3B8,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 11,
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(height: 20),
                      Listener(
                        onPointerDown: (_) => _startHold(),
                        onPointerUp: (_) => _cancelHold(),
                        onPointerCancel: (_) => _cancelHold(),
                        child: ClipRRect(
                          borderRadius: BorderRadius.circular(28),
                          child: Container(
                            width: double.infinity,
                            height: 56,
                            decoration: BoxDecoration(
                              color: const Color(
                                0xFF1E293B,
                              ).withValues(alpha: 0.9),
                              borderRadius: BorderRadius.circular(28),
                              border: Border.all(
                                width: 1.2,
                                color: _holding
                                    ? const Color(0xFF60A5FA)
                                    : const Color(
                                        0xFF94A3B8,
                                      ).withValues(alpha: 0.5),
                              ),
                            ),
                            child: Stack(
                              alignment: Alignment.center,
                              children: [
                                if (_holdProgress > 0.0)
                                  Align(
                                    alignment: Alignment.centerLeft,
                                    child: FractionallySizedBox(
                                      widthFactor: _holdProgress.clamp(
                                        0.0,
                                        1.0,
                                      ),
                                      heightFactor: 1.0,
                                      child: Container(
                                        color: const Color(
                                          0xFF1D4ED8,
                                        ).withValues(alpha: 0.85),
                                      ),
                                    ),
                                  ),
                                Padding(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 18,
                                  ),
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      Icon(
                                        _holding
                                            ? Icons.lock_open_rounded
                                            : Icons.lock_outline_rounded,
                                        size: 18,
                                        color: Colors.white.withValues(
                                          alpha: textAlpha,
                                        ),
                                      ),
                                      const SizedBox(width: 8),
                                      Flexible(
                                        child: Text(
                                          _holding
                                              ? 'Manteniendo... soltá para cancelar'
                                              : 'Mantener pulsado 1.2 s para desbloquear',
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: TextStyle(
                                            color: Colors.white.withValues(
                                              alpha: textAlpha,
                                            ),
                                            fontSize: 14,
                                            fontWeight: FontWeight.w700,
                                          ),
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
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
          ),
        ),
      ),
    );
  }

  Widget _lockTimerChip(String label, Color color, double alpha) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 3),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.18),
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: color.withValues(alpha: 0.75)),
      ),
      child: Text(
        label,
        style: TextStyle(
          color: color.withValues(alpha: alpha),
          fontSize: 11.5,
          fontWeight: FontWeight.w700,
        ),
      ),
    );
  }
}
