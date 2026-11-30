// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'services/obs_bridge.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
  runApp(const ObsMobileStudioApp());
}

class ObsMobileStudioApp extends StatelessWidget {
  const ObsMobileStudioApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'OBS Studio Mobile',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        brightness: Brightness.dark,
        useMaterial3: true,
        scaffoldBackgroundColor: const Color(0xFF0A0E17),
        colorScheme: const ColorScheme.dark(
          primary: Color(0xFF38BDF8),
          secondary: Color(0xFF818CF8),
          surface: Color(0xFF111827),
          error: Color(0xFFEF4444),
        ),
        cardTheme: CardThemeData(
          color: const Color(0xFF131B2B),
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(14),
            side: const BorderSide(color: Color(0xFF1F2D45)),
          ),
        ),
      ),
      home: const StudioHomeScreen(),
    );
  }
}

class StudioHomeScreen extends StatefulWidget {
  const StudioHomeScreen({super.key});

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
  bool _hasQtFallback = true;
  String _defaultUiMode = 'flutter';
  String _activeVtuberGesture = '';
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

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _tabController = TabController(length: 4, vsync: this);
    _initSession();
  }

  Future<void> _initSession() async {
    final mode = await _bridge.getDefaultUiMode();
    final hasQt = await _bridge.hasQtFallback();
    if (mounted) {
      setState(() {
        _defaultUiMode = mode;
        _hasQtFallback = hasQt;
      });
    }
    await _refreshState();
    _pollTimer = Timer.periodic(const Duration(milliseconds: 700), (_) {
      _refreshState();
    });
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
    if (_previewTextureId != null || _attachingPreview || !_state.connected) {
      return;
    }
    _attachingPreview = true;
    try {
      final id = await _bridge.attachPreview(width: 1280, height: 720);
      if (mounted && id != null && id >= 0) {
        setState(() => _previewTextureId = id);
      }
    } finally {
      _attachingPreview = false;
    }
  }

  Future<void> _detachPreview() async {
    if (_previewTextureId == null) return;
    setState(() => _previewTextureId = null);
    await _bridge.detachPreview();
  }

  Future<void> _refreshState() async {
    if (_pollBusy || !mounted) return;
    _pollBusy = true;
    try {
      final next = await _bridge.getState();
      if (!mounted) return;
      setState(() => _state = next);
      if (next.connected && _previewTextureId == null) {
        unawaited(_ensurePreviewAttached());
      }
    } finally {
      _pollBusy = false;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _pollTimer?.cancel();
    _tabController.dispose();
    _bridge.detachPreview();
    super.dispose();
  }

  void _showSnack(String msg) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).clearSnackBars();
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(msg),
        duration: const Duration(milliseconds: 1400),
        behavior: SnackBarBehavior.floating,
        backgroundColor: const Color(0xFF1E293B),
      ),
    );
  }

  Future<void> _openSettingsSheet() async {
    await showModalBottomSheet<void>(
      context: context,
      backgroundColor: const Color(0xFF111827),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(20)),
      ),
      builder: (ctx) {
        return StatefulBuilder(
          builder: (ctx, setSheetState) {
            return SafeArea(
              child: Padding(
                padding: const EdgeInsets.fromLTRB(20, 16, 20, 24),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        const Icon(Icons.tune_rounded, color: Color(0xFF38BDF8)),
                        const SizedBox(width: 10),
                        const Text(
                          'Interfaz y Ajustes de Estudio',
                          style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700),
                        ),
                        const Spacer(),
                        IconButton(
                          onPressed: () => Navigator.pop(ctx),
                          icon: const Icon(Icons.close_rounded),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    const Text(
                      'Interfaz predeterminada al abrir la app',
                      style: TextStyle(color: Color(0xFF94A3B8), fontSize: 13),
                    ),
                    const SizedBox(height: 10),
                    SegmentedButton<String>(
                      segments: const [
                        ButtonSegment(
                          value: 'flutter',
                          icon: Icon(Icons.phone_android_rounded),
                          label: Text('Modo Móvil (Flutter)'),
                        ),
                        ButtonSegment(
                          value: 'qt',
                          icon: Icon(Icons.desktop_windows_rounded),
                          label: Text('OBS Clásico (Qt)'),
                        ),
                      ],
                      selected: {_defaultUiMode},
                      onSelectionChanged: (sel) async {
                        final chosen = sel.first;
                        setSheetState(() => _defaultUiMode = chosen);
                        setState(() => _defaultUiMode = chosen);
                        await _bridge.setDefaultUiMode(chosen);
                        _showSnack(chosen == 'flutter'
                            ? 'Al abrir iniciará en Modo Móvil (Flutter)'
                            : 'Al abrir iniciará en OBS Clásico (Qt)');
                      },
                    ),
                    const SizedBox(height: 16),
                    if (_hasQtFallback)
                      SizedBox(
                        width: double.infinity,
                        child: FilledButton.tonalIcon(
                          icon: const Icon(Icons.open_in_new_rounded),
                          label: const Text('Abrir OBS Clásico (Qt) ahora — Filtros, Plugins y Propiedades'),
                          onPressed: () async {
                            Navigator.pop(ctx);
                            await _detachPreview();
                            await _bridge.switchToQt();
                          },
                        ),
                      ),
                    const SizedBox(height: 12),
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.all(12),
                      decoration: BoxDecoration(
                        color: const Color(0xFF0B1220),
                        borderRadius: BorderRadius.circular(12),
                        border: Border.all(color: const Color(0xFF1F2D45)),
                      ),
                      child: Wrap(
                        spacing: 16,
                        runSpacing: 6,
                        children: [
                          Text('Motor: ${_state.connected ? "Conectado" : "Iniciando..."}',
                              style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1))),
                          Text('FPS: ${_state.fps.toStringAsFixed(1)}',
                              style: const TextStyle(fontSize: 12, color: Color(0xFF38BDF8))),
                          Text('Render: ${_state.renderMs.toStringAsFixed(1)} ms',
                              style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1))),
                          if (_state.tempC > 0)
                            Text('Temp: ${_state.tempC.toStringAsFixed(1)} °C',
                                style: const TextStyle(fontSize: 12, color: Color(0xFFFBBF24))),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
            );
          },
        );
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    final size = MediaQuery.of(context).size;
    final isLandscape = size.width > size.height * 1.15;

    return Scaffold(
      body: SafeArea(
        child: Column(
          children: [
            _buildTopBar(),
            Expanded(
              child: isLandscape
                  ? Row(
                      children: [
                        Expanded(
                          flex: 11,
                          child: Padding(
                            padding: const EdgeInsets.fromLTRB(10, 6, 6, 10),
                            child: Column(
                              children: [
                                Expanded(child: _buildPreviewCard()),
                                const SizedBox(height: 8),
                                _buildTransportBar(),
                              ],
                            ),
                          ),
                        ),
                        Expanded(
                          flex: 10,
                          child: Padding(
                            padding: const EdgeInsets.fromLTRB(6, 6, 10, 10),
                            child: _buildControlDeck(),
                          ),
                        ),
                      ],
                    )
                  : Column(
                      children: [
                        Padding(
                          padding: const EdgeInsets.fromLTRB(10, 6, 10, 6),
                          child: AspectRatio(
                            aspectRatio: 16 / 9,
                            child: _buildPreviewCard(),
                          ),
                        ),
                        Padding(
                          padding: const EdgeInsets.symmetric(horizontal: 10),
                          child: _buildTransportBar(),
                        ),
                        const SizedBox(height: 8),
                        Expanded(
                          child: Padding(
                            padding: const EdgeInsets.fromLTRB(10, 0, 10, 10),
                            child: _buildControlDeck(),
                          ),
                        ),
                      ],
                    ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildTopBar() {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
      decoration: const BoxDecoration(
        color: Color(0xFF0E1525),
        border: Border(bottom: BorderSide(color: Color(0xFF1E293B))),
      ),
      child: Row(
        children: [
          Container(
            width: 10,
            height: 10,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: _state.streaming
                  ? const Color(0xFFEF4444)
                  : (_state.connected ? const Color(0xFF10B981) : const Color(0xFFF59E0B)),
            ),
          ),
          const SizedBox(width: 8),
          const Text(
            'OBS Studio',
            style: TextStyle(fontWeight: FontWeight.w800, fontSize: 15, letterSpacing: 0.2),
          ),
          const SizedBox(width: 8),
          if (_state.streaming)
            _statusPill(_state.reconnecting ? 'RECONECTANDO' : 'EN VIVO', const Color(0xFFDC2626)),
          if (_state.recording) ...[
            const SizedBox(width: 6),
            _statusPill('REC', const Color(0xFFD97706)),
          ],
          const SizedBox(width: 8),
          if (_state.connected)
            Text(
              '${_state.fps.toStringAsFixed(0)} FPS'
              '${_state.tempC > 0 ? " · ${_state.tempC.toStringAsFixed(0)}°C" : ""}',
              style: const TextStyle(color: Color(0xFF94A3B8), fontSize: 12),
            )
          else
            const Text(
              'Iniciando motor OBS...',
              style: TextStyle(color: Color(0xFFFBBF24), fontSize: 12),
            ),
          const Spacer(),
          if (_hasQtFallback)
            FilledButton.tonalIcon(
              style: FilledButton.styleFrom(
                backgroundColor: const Color(0xFF1E293B),
                foregroundColor: const Color(0xFF38BDF8),
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                minimumSize: const Size(0, 34),
              ),
              onPressed: () async {
                await _detachPreview();
                await _bridge.switchToQt();
              },
              icon: const Icon(Icons.desktop_windows_rounded, size: 16),
              label: const Text('OBS Qt', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700)),
            ),
          const SizedBox(width: 4),
          IconButton(
            tooltip: 'Ajustes de interfaz',
            onPressed: _openSettingsSheet,
            icon: const Icon(Icons.tune_rounded, size: 20),
          ),
        ],
      ),
    );
  }

  Widget _statusPill(String text, Color bg) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: bg,
        borderRadius: BorderRadius.circular(20),
      ),
      child: Text(
        text,
        style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w800, color: Colors.white),
      ),
    );
  }

  Widget _buildPreviewCard() {
    return Container(
      decoration: BoxDecoration(
        color: Colors.black,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(
          color: _state.streaming ? const Color(0xFFEF4444) : const Color(0xFF24324B),
          width: _state.streaming ? 2 : 1,
        ),
      ),
      clipBehavior: Clip.antiAlias,
      child: Stack(
        fit: StackFit.expand,
        children: [
          if (_previewTextureId != null)
            Center(
              child: AspectRatio(
                aspectRatio: 16 / 9,
                child: Texture(
                  textureId: _previewTextureId!,
                  filterQuality: FilterQuality.medium,
                ),
              ),
            )
          else
            Center(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const SizedBox(
                    width: 28,
                    height: 28,
                    child: CircularProgressIndicator(strokeWidth: 2.5),
                  ),
                  const SizedBox(height: 10),
                  Text(
                    _state.connected
                        ? 'Conectando vista previa GPU...'
                        : 'Cargando libobs y plugins...',
                    style: const TextStyle(color: Color(0xFF94A3B8), fontSize: 13),
                  ),
                ],
              ),
            ),
          Positioned(
            left: 10,
            top: 8,
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
              decoration: BoxDecoration(
                color: Colors.black.withValues(alpha: 0.65),
                borderRadius: BorderRadius.circular(8),
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Icon(Icons.videocam_rounded, size: 14, color: Color(0xFF38BDF8)),
                  const SizedBox(width: 6),
                  Text(
                    _state.activeScene.isNotEmpty ? _state.activeScene : 'Programa',
                    style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
                  ),
                ],
              ),
            ),
          ),
          if (_state.studioMode)
            Positioned(
              right: 10,
              bottom: 10,
              child: FilledButton.icon(
                style: FilledButton.styleFrom(
                  backgroundColor: const Color(0xFF2563EB),
                  padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                ),
                onPressed: () async {
                  await _bridge.executeAction({'action': 'transition'});
                  await _refreshState();
                },
                icon: const Icon(Icons.compare_arrows_rounded, size: 18),
                label: const Text('Transición', style: TextStyle(fontWeight: FontWeight.w700)),
              ),
            ),
        ],
      ),
    );
  }

  Widget _buildTransportBar() {
    return Row(
      children: [
        Expanded(
          child: FilledButton.icon(
            style: FilledButton.styleFrom(
              backgroundColor: _state.streaming ? const Color(0xFFDC2626) : const Color(0xFF1E293B),
              foregroundColor: Colors.white,
              padding: const EdgeInsets.symmetric(vertical: 12),
              shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
            ),
            onPressed: _state.connected
                ? () async {
                    await _bridge.executeAction({'action': 'toggle_stream'});
                    await _refreshState();
                  }
                : null,
            icon: Icon(_state.streaming ? Icons.stop_circle_rounded : Icons.sensors_rounded, size: 18),
            label: Text(
              _state.streaming ? 'DETENER LIVE' : 'EN VIVO',
              style: const TextStyle(fontWeight: FontWeight.w800, fontSize: 12),
            ),
          ),
        ),
        const SizedBox(width: 8),
        Expanded(
          child: FilledButton.icon(
            style: FilledButton.styleFrom(
              backgroundColor: _state.recording ? const Color(0xFFD97706) : const Color(0xFF1E293B),
              foregroundColor: Colors.white,
              padding: const EdgeInsets.symmetric(vertical: 12),
              shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
            ),
            onPressed: _state.connected
                ? () async {
                    await _bridge.executeAction({'action': 'toggle_record'});
                    await _refreshState();
                  }
                : null,
            icon: Icon(_state.recording ? Icons.stop_rounded : Icons.fiber_manual_record_rounded,
                size: 18, color: _state.recording ? Colors.white : const Color(0xFFEF4444)),
            label: Text(
              _state.recording ? 'PARAR REC' : 'GRABAR',
              style: const TextStyle(fontWeight: FontWeight.w800, fontSize: 12),
            ),
          ),
        ),
        const SizedBox(width: 8),
        IconButton.filledTonal(
          style: IconButton.styleFrom(
            backgroundColor: _state.studioMode ? const Color(0xFF2563EB) : const Color(0xFF1E293B),
            foregroundColor: Colors.white,
            minimumSize: const Size(46, 44),
            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
          ),
          tooltip: 'Modo Estudio',
          onPressed: _state.connected
              ? () async {
                  await _bridge.executeAction({'action': 'toggle_studio'});
                  await _refreshState();
                }
              : null,
          icon: const Icon(Icons.view_column_rounded, size: 20),
        ),
      ],
    );
  }

  Widget _buildControlDeck() {
    return Container(
      decoration: BoxDecoration(
        color: const Color(0xFF111827),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: const Color(0xFF1F2D45)),
      ),
      child: Column(
        children: [
          TabBar(
            controller: _tabController,
            indicatorColor: const Color(0xFF38BDF8),
            labelColor: const Color(0xFF38BDF8),
            unselectedLabelColor: const Color(0xFF94A3B8),
            labelStyle: const TextStyle(fontSize: 12, fontWeight: FontWeight.w700),
            tabs: const [
              Tab(icon: Icon(Icons.grid_view_rounded, size: 18), text: 'Escenas'),
              Tab(icon: Icon(Icons.layers_rounded, size: 18), text: 'Fuentes'),
              Tab(icon: Icon(Icons.graphic_eq_rounded, size: 18), text: 'Audio'),
              Tab(icon: Icon(Icons.face_retouching_natural_rounded, size: 18), text: 'VTuber'),
            ],
          ),
          Expanded(
            child: TabBarView(
              controller: _tabController,
              children: [
                _buildScenesTab(),
                _buildSourcesTab(),
                _buildAudioTab(),
                _buildVtuberTab(),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildScenesTab() {
    if (_state.scenes.isEmpty) {
      return const Center(
        child: Text('Sin escenas cargadas aún...', style: TextStyle(color: Color(0xFF94A3B8))),
      );
    }
    return GridView.builder(
      padding: const EdgeInsets.all(10),
      gridDelegate: const SliverGridDelegateWithMaxCrossAxisExtent(
        maxCrossAxisExtent: 170,
        childAspectRatio: 2.25,
        crossAxisSpacing: 8,
        mainAxisSpacing: 8,
      ),
      itemCount: _state.scenes.length,
      itemBuilder: (ctx, i) {
        final name = _state.scenes[i];
        final isActive = name == _state.activeScene ||
            (_state.studioMode && name == _state.previewScene);
        return Material(
          color: isActive ? const Color(0xFF1D4ED8) : const Color(0xFF1A2336),
          borderRadius: BorderRadius.circular(12),
          child: InkWell(
            borderRadius: BorderRadius.circular(12),
            onTap: () async {
              await _bridge.executeAction({'action': 'switch_scene', 'scene': name});
              await _refreshState();
            },
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
              decoration: BoxDecoration(
                borderRadius: BorderRadius.circular(12),
                border: Border.all(
                  color: isActive ? const Color(0xFF60A5FA) : const Color(0xFF2B3A55),
                  width: isActive ? 1.8 : 1,
                ),
              ),
              child: Row(
                children: [
                  Icon(
                    isActive ? Icons.play_circle_filled_rounded : Icons.video_label_rounded,
                    size: 18,
                    color: isActive ? Colors.white : const Color(0xFF94A3B8),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      name,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: isActive ? FontWeight.w800 : FontWeight.w600,
                        color: Colors.white,
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }

  Widget _buildSourcesTab() {
    return Column(
      children: [
        Expanded(
          child: _state.sources.isEmpty
              ? const Center(
                  child: Text('No hay fuentes en esta escena',
                      style: TextStyle(color: Color(0xFF94A3B8))),
                )
              : ListView.separated(
                  padding: const EdgeInsets.all(10),
                  itemCount: _state.sources.length,
                  separatorBuilder: (_, _) => const SizedBox(height: 6),
                  itemBuilder: (ctx, i) {
                    final src = _state.sources[i];
                    return Container(
                      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                      decoration: BoxDecoration(
                        color: const Color(0xFF1A2336),
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(
                          color: src.visible ? const Color(0xFF2B3A55) : const Color(0xFF1F2937),
                        ),
                      ),
                      child: Row(
                        children: [
                          Icon(
                            src.visible ? Icons.visibility_rounded : Icons.visibility_off_rounded,
                            size: 18,
                            color: src.visible ? const Color(0xFF38BDF8) : const Color(0xFF64748B),
                          ),
                          const SizedBox(width: 10),
                          Expanded(
                            child: Text(
                              src.name,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w600,
                                color: src.visible ? Colors.white : const Color(0xFF64748B),
                              ),
                            ),
                          ),
                          Switch(
                            value: src.visible,
                            activeThumbColor: const Color(0xFF38BDF8),
                            onChanged: (v) async {
                              await _bridge.executeAction({
                                'action': 'set_source_visible',
                                'id': src.id,
                                'visible': v,
                              });
                              await _refreshState();
                            },
                          ),
                        ],
                      ),
                    );
                  },
                ),
        ),
        if (_hasQtFallback)
          Padding(
            padding: const EdgeInsets.fromLTRB(10, 0, 10, 8),
            child: SizedBox(
              width: double.infinity,
              child: OutlinedButton.icon(
                style: OutlinedButton.styleFrom(
                  foregroundColor: const Color(0xFF94A3B8),
                  side: const BorderSide(color: Color(0xFF334155)),
                ),
                onPressed: () async {
                  await _detachPreview();
                  await _bridge.switchToQt();
                },
                icon: const Icon(Icons.add_box_outlined, size: 16),
                label: const Text('Agregar fuentes, filtros y plugins en OBS Qt',
                    style: TextStyle(fontSize: 12)),
              ),
            ),
          ),
      ],
    );
  }

  Widget _buildAudioTab() {
    if (_state.audio.isEmpty) {
      return const Center(
        child: Text('No hay pistas de audio activas', style: TextStyle(color: Color(0xFF94A3B8))),
      );
    }
    return ListView.separated(
      padding: const EdgeInsets.all(10),
      itemCount: _state.audio.length,
      separatorBuilder: (_, _) => const SizedBox(height: 8),
      itemBuilder: (ctx, i) {
        final ch = _state.audio[i];
        final vol = _draggingVolumes[ch.name] ?? ch.volume;
        return Container(
          padding: const EdgeInsets.fromLTRB(12, 8, 12, 4),
          decoration: BoxDecoration(
            color: const Color(0xFF1A2336),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(
              color: ch.muted ? const Color(0xFF7F1D1D) : const Color(0xFF2B3A55),
            ),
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
                      style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w700),
                    ),
                  ),
                  Text(
                    ch.muted ? 'MUTE' : '${(vol * 100).round()}%',
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w700,
                      color: ch.muted ? const Color(0xFFEF4444) : const Color(0xFF38BDF8),
                    ),
                  ),
                  const SizedBox(width: 6),
                  IconButton(
                    visualDensity: VisualDensity.compact,
                    onPressed: () async {
                      await _bridge.executeAction({
                        'action': 'set_mute',
                        'source': ch.name,
                        'muted': !ch.muted,
                      });
                      await _refreshState();
                    },
                    icon: Icon(
                      ch.muted ? Icons.volume_off_rounded : Icons.volume_up_rounded,
                      color: ch.muted ? const Color(0xFFEF4444) : const Color(0xFF10B981),
                      size: 20,
                    ),
                  ),
                ],
              ),
              SliderTheme(
                data: SliderTheme.of(context).copyWith(
                  trackHeight: 4,
                  thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 7),
                ),
                child: Slider(
                  value: vol.clamp(0.0, 1.0),
                  activeColor: ch.muted ? const Color(0xFF64748B) : const Color(0xFF38BDF8),
                  inactiveColor: const Color(0xFF0F172A),
                  onChanged: (v) {
                    setState(() => _draggingVolumes[ch.name] = v);
                    unawaited(_bridge.executeAction({
                      'action': 'set_volume',
                      'source': ch.name,
                      'volume': v,
                    }));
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
        const Text('Gestos rápidos (1 toque)',
            style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Color(0xFF94A3B8))),
        const SizedBox(height: 6),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: gestures.map((g) {
            final selected = _activeVtuberGesture == g.$1;
            return ChoiceChip(
              avatar: Icon(g.$3, size: 16, color: selected ? Colors.white : const Color(0xFF38BDF8)),
              label: Text(g.$2, style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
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
        const Text('Expresiones Live2D (Toggle)',
            style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Color(0xFF94A3B8))),
        const SizedBox(height: 6),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: [
            ...exprs.map((e) {
              final on = _vtuberExpr[e.$1] ?? false;
              return FilterChip(
                label: Text(e.$2, style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600)),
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
        const Text('Encuadre de cámara VTuber',
            style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Color(0xFF94A3B8))),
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
}
