// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';

import '../main.dart' show kObsTransitions, normalizePreviewMaxEdge;
import '../services/obs_bridge.dart';
import '../services/stream_platforms.dart';
import '../theme/obs_theme.dart';
import '../theme/tc_theme.dart';
import 'tc_controls.dart';

/// TC Studio-styled fullscreen General Settings screen wired completely to
/// OBS Studio (`basic.ini` / `service.json` / `user.ini` / Android host),
/// featuring the prominent Flutter ↔ Qt interface switcher requested by the user.
class TcGeneralSettingsScreen extends StatefulWidget {
  const TcGeneralSettingsScreen({
    super.key,
    required this.bridge,
    required this.initialSettings,
    required this.initialUiMode,
    required this.state,
    required this.hasDesktopFallback,
    required this.operatorDockEnabled,
    required this.oneHandEnabled,
    this.previewMaxEdge = 1920,
    this.hotkeysEnabled = true,
    required this.onClose,
    required this.onSettingsSaved,
    required this.onUiModeChanged,
    required this.onOperatorDockChanged,
    required this.onOneHandChanged,
    this.onPreviewMaxEdgeChanged,
    this.onHotkeysEnabledChanged,
    required this.onSwitchToQt,
    required this.onOpenMultistream,
    required this.onOpenSafeLock,
    required this.onOpenPcRemote,
    required this.onOpenPerformance,
    required this.onOpenStats,
    required this.onSnack,
  });

  final ObsBridge bridge;
  final ObsDirectSettings initialSettings;
  final String initialUiMode;
  final ObsStudioState state;
  final bool hasDesktopFallback;
  final bool operatorDockEnabled;
  final bool oneHandEnabled;
  final int previewMaxEdge;
  final bool hotkeysEnabled;
  final VoidCallback onClose;
  final Future<void> Function() onSettingsSaved;
  final ValueChanged<String> onUiModeChanged;
  final ValueChanged<bool> onOperatorDockChanged;
  final Future<void> Function(bool enabled) onOneHandChanged;
  final ValueChanged<int>? onPreviewMaxEdgeChanged;
  final ValueChanged<bool>? onHotkeysEnabledChanged;
  final Future<void> Function() onSwitchToQt;
  final Future<void> Function() onOpenMultistream;
  final Future<void> Function() onOpenSafeLock;
  final Future<void> Function() onOpenPcRemote;
  final Future<void> Function() onOpenPerformance;
  final Future<void> Function() onOpenStats;
  final void Function(String msg, {bool isError}) onSnack;

  @override
  State<TcGeneralSettingsScreen> createState() =>
      _TcGeneralSettingsScreenState();
}

class _TcGeneralSettingsScreenState extends State<TcGeneralSettingsScreen> {
  late ObsDirectSettings _cfg;
  late String _uiMode;
  late bool _operatorDock;
  late bool _oneHand;
  late int _previewMaxEdge;
  late bool _hotkeysEnabled;
  late String _transitionId;
  late double _transitionDuration;
  late String _stingerPath;
  late double _stingerPoint;
  late final TextEditingController _serverCtrl;
  late final TextEditingController _keyCtrl;
  late final TextEditingController _recPathCtrl;
  bool _obscureKey = true;
  bool _saving = false;
  bool _ndiBusy = false;
  bool _backupBusy = false;
  bool _remuxBusy = false;
  bool _backupIncludeKeys = false;
  Map<String, dynamic> _encoderCaps = const {};
  String _hlsBaseUrl = '';
  List<Map<String, dynamic>> _onDemandModules = const [];
  String? _installingModuleId;

  @override
  void initState() {
    super.initState();
    _cfg = ObsDirectSettings.fromJson(widget.initialSettings.toJson());
    _uiMode = widget.initialUiMode;
    _operatorDock = widget.operatorDockEnabled;
    _oneHand = widget.oneHandEnabled;
    _previewMaxEdge = normalizePreviewMaxEdge(widget.previewMaxEdge);
    _hotkeysEnabled = widget.hotkeysEnabled;
    _transitionId = widget.state.transitionId;
    _transitionDuration = widget.state.transitionDuration.toDouble().clamp(
      50,
      3000,
    );
    _stingerPath = widget.state.stingerPath;
    _stingerPoint = widget.state.stingerPointMs.toDouble().clamp(0, 5000);
    _cfg.server = normalizeStreamServer(_cfg.server, platformId: _cfg.platform);
    _cfg.key = _cfg.key.trim();
    if (_cfg.server.isEmpty && _cfg.key.isEmpty) {
      final saved = _cfg.profileFor(_cfg.platform);
      _cfg.server = normalizeStreamServer(
        saved.server,
        platformId: _cfg.platform,
      );
      _cfg.key = saved.key;
    } else if (!_cfg.hasSavedProfile(_cfg.platform)) {
      _cfg.setProfile(_cfg.platform, server: _cfg.server, key: _cfg.key);
    }
    _serverCtrl = TextEditingController(text: _cfg.server);
    _keyCtrl = TextEditingController(text: _cfg.key);
    _recPathCtrl = TextEditingController(text: _cfg.recPath);
    _serverCtrl.addListener(_onStreamFieldChanged);
    _keyCtrl.addListener(_onStreamFieldChanged);
    _loadHardwareCapabilities();
  }

  Future<void> _loadHardwareCapabilities() async {
    final caps = await widget.bridge.getEncoderCapabilities();
    final hls = await widget.bridge.getHlsBaseUrl();
    final modules = await widget.bridge.getOnDemandModules();
    if (!mounted) return;
    setState(() {
      _encoderCaps = caps;
      _hlsBaseUrl = hls;
      _onDemandModules = modules;
    });
  }

  Future<void> _installModule(String moduleId) async {
    if (_installingModuleId != null) return;
    setState(() => _installingModuleId = moduleId);
    final res = await widget.bridge.installOnDemandModule(moduleId);
    final refreshed = await widget.bridge.getOnDemandModules();
    if (!mounted) return;
    setState(() {
      _installingModuleId = null;
      _onDemandModules = refreshed;
    });
    widget.onSnack(res.message, isError: !res.ok);
  }

  Future<void> _runRemux() async {
    if (_remuxBusy) return;
    setState(() => _remuxBusy = true);
    try {
      final res = await widget.bridge.remuxRecording();
      if (!mounted) return;
      final ok = res['ok'] == true;
      final msg = (res['message'] as String?) ??
          (ok ? 'Remux MP4 completado.' : 'No se pudo completar el Remux.');
      widget.onSnack(msg, isError: !ok);
    } finally {
      if (mounted) setState(() => _remuxBusy = false);
    }
  }

  void _onStreamFieldChanged() {
    if (!mounted) return;
    _cfg.setProfile(
      _cfg.platform,
      server: _serverCtrl.text,
      key: _keyCtrl.text,
    );
  }

  void _selectStreamPlatform(StreamPlatformPreset p) {
    final currentServer = normalizeStreamServer(
      _serverCtrl.text,
      platformId: _cfg.platform,
    );
    final currentKey = _keyCtrl.text.trim();
    _cfg.setProfile(_cfg.platform, server: currentServer, key: currentKey);

    final nextSaved = _cfg.profileFor(p.id);
    final nextServer = normalizeStreamServer(
      nextSaved.server,
      platformId: p.id,
    );
    final nextKey = nextSaved.key;

    setState(() {
      _cfg.platform = p.id;
      _cfg.server = nextServer;
      _cfg.key = nextKey;
      _serverCtrl.value = TextEditingValue(
        text: nextServer,
        selection: TextSelection.collapsed(offset: nextServer.length),
      );
      _keyCtrl.value = TextEditingValue(
        text: nextKey,
        selection: TextSelection.collapsed(offset: nextKey.length),
      );
    });
  }

  @override
  void dispose() {
    _serverCtrl.removeListener(_onStreamFieldChanged);
    _keyCtrl.removeListener(_onStreamFieldChanged);
    _serverCtrl.dispose();
    _keyCtrl.dispose();
    _recPathCtrl.dispose();
    super.dispose();
  }

  Future<void> _saveAll() async {
    setState(() => _saving = true);
    _cfg.server = normalizeStreamServer(
      _serverCtrl.text,
      platformId: _cfg.platform,
    );
    _serverCtrl.text = _cfg.server;
    _cfg.key = _keyCtrl.text.trim();
    _cfg.setProfile(_cfg.platform, server: _cfg.server, key: _cfg.key);
    _cfg.recPath = _recPathCtrl.text.trim();
    final ok = await widget.bridge.saveSettings(_cfg);
    await widget.bridge.setDefaultUiMode(_uiMode);
    widget.onUiModeChanged(_uiMode);

    final transitionChanged =
        _transitionId != widget.state.transitionId ||
        _transitionDuration.round() != widget.state.transitionDuration ||
        _stingerPath != widget.state.stingerPath ||
        _stingerPoint.round() != widget.state.stingerPointMs;
    if (transitionChanged && widget.state.connected) {
      final payload = <String, dynamic>{
        'action': 'set_transition',
        'id': _transitionId,
        'duration': _transitionDuration.round(),
        if (_transitionId == 'obs_stinger_transition') ...{
          'stingerPath': _stingerPath,
          'stingerPointMs': _stingerPoint.round(),
        },
      };
      await widget.bridge.executeAction(payload);
    }
    await widget.onSettingsSaved();
    if (!mounted) return;
    setState(() => _saving = false);
    widget.onSnack(
      ok ? 'Ajustes guardados en el perfil OBS' : 'Error al guardar ajustes',
      isError: !ok,
    );
    if (ok) widget.onClose();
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
    widget.onSnack(result.message, isError: !result.ok);
  }

  Future<void> _exportBackup() async {
    if (_backupBusy) return;
    setState(() => _backupBusy = true);
    final res = await widget.bridge.exportStudioBackup(
      includeStreamKeys: _backupIncludeKeys,
    );
    if (!mounted) return;
    setState(() => _backupBusy = false);
    widget.onSnack(res.message, isError: !res.ok);
  }

  Future<void> _importBackup() async {
    if (_backupBusy) return;
    if (widget.state.streaming || widget.state.recording) {
      widget.onSnack(
        'Detené la transmisión o grabación antes de restaurar un backup.',
        isError: true,
      );
      return;
    }
    final confirm = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Restaurar backup del estudio'),
        content: const Text(
          'Se reemplazarán tus escenas, fuentes, perfiles y moscas actuales con el contenido del archivo .zip seleccionado. Tus claves de stream se conservarán si el backup no las incluye.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('Elegir archivo .zip'),
          ),
        ],
      ),
    );
    if (confirm != true || !mounted) return;
    setState(() => _backupBusy = true);
    final res = await widget.bridge.importStudioBackup();
    if (res.ok) {
      await widget.onSettingsSaved();
    }
    if (!mounted) return;
    setState(() => _backupBusy = false);
    widget.onSnack(res.message, isError: !res.ok);
  }

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    final locked = widget.state.streaming || widget.state.recording;
    final renderer = _cfg.graphicsRenderer.trim();

    return ColoredBox(
      key: const ValueKey('general-settings-screen'),
      color: palette.matteBlack,
      child: SafeArea(
        child: Column(
          children: [
            // Header bar
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 10, 10, 8),
              child: Row(
                children: [
                  Expanded(
                    child: TcPanelTitle(
                      title: widget.state.pcRemoteMode
                          ? 'Ajustes generales · OBS PC (${widget.state.pcRemoteHost})'
                          : 'Ajustes generales',
                      icon: Icons.settings_rounded,
                    ),
                  ),
                  FilledButton.icon(
                    key: const ValueKey('settings-apply-button'),
                    onPressed: _saving ? null : _saveAll,
                    icon: const Icon(Icons.save_rounded, size: 16),
                    label: Text(_saving ? 'Guardando...' : 'Aplicar'),
                  ),
                  const SizedBox(width: 6),
                  IconButton(
                    key: const ValueKey('settings-close-button'),
                    tooltip: 'Cerrar ajustes',
                    onPressed: widget.onClose,
                    icon: const Icon(Icons.close_rounded),
                  ),
                ],
              ),
            ),
            Divider(height: 1, color: palette.borderGray),
            Expanded(
              child: SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(16, 12, 16, 24),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    // 1. INTERFAZ DE USUARIO (MÓVIL / ESCRITORIO)
                    TcSettingsSection(
                      key: const ValueKey('settings-qt-interface-section'),
                      title: 'Interfaz de usuario',
                      children: [
                        Text(
                          'Elige qué interfaz abre OBS al iniciar o cambia en este momento al modo Escritorio.',
                          style: TextStyle(
                            fontSize: 12,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 10),
                        SegmentedButton<String>(
                          key: const ValueKey('settings-default-ui-mode'),
                          segments: const [
                            ButtonSegment(
                              value: 'flutter',
                              icon: Icon(Icons.phone_android_rounded, size: 16),
                              label: Text('Móvil'),
                            ),
                            ButtonSegment(
                              value: 'qt',
                              icon: Icon(
                                Icons.desktop_windows_rounded,
                                size: 16,
                              ),
                              label: Text('Escritorio'),
                            ),
                          ],
                          selected: {_uiMode == 'qt' ? 'qt' : 'flutter'},
                          onSelectionChanged: (s) async {
                            final next = s.first;
                            setState(() => _uiMode = next);
                            await widget.bridge.setDefaultUiMode(next);
                            widget.onUiModeChanged(next);
                          },
                        ),
                        if (widget.hasDesktopFallback) ...[
                          const SizedBox(height: 10),
                          FilledButton.icon(
                            key: const ValueKey('settings-switch-to-qt'),
                            onPressed: () async {
                              widget.onClose();
                              await widget.onSwitchToQt();
                            },
                            icon: const Icon(
                              Icons.desktop_windows_rounded,
                              size: 18,
                            ),
                            label: const Text('Cambiar ahora a Escritorio'),
                          ),
                        ],
                      ],
                    ),

                    // 2. VISTA FLOTANTE Y OVERLAYS
                    TcSettingsSection(
                      title: 'Vista flotante y controles rápidos',
                      children: [
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            TcDarkButton(
                              label: 'Vista flotante de Program (PiP)',
                              icon: Icons.picture_in_picture_alt_rounded,
                              onPressed: () =>
                                  widget.bridge.openPictureInPicture(mode: 0),
                            ),
                            TcDarkButton(
                              label: 'Modo Directo Seguro (OLED)',
                              icon: Icons.lock_outline_rounded,
                              onPressed: () async {
                                widget.onClose();
                                await widget.onOpenSafeLock();
                              },
                            ),
                            TcDarkButton(
                              label: 'Overlay flotante',
                              icon: Icons.layers_outlined,
                              onPressed: widget.bridge.toggleFloatingOverlay,
                            ),
                            TcDarkButton(
                              label: 'Chat flotante (Gaming)',
                              icon: Icons.chat_bubble_outline_rounded,
                              onPressed: widget.bridge.openFloatingChat,
                            ),
                            TcDarkButton(
                              label: 'Rendimiento y perfilador',
                              icon: Icons.speed_rounded,
                              onPressed: () async {
                                widget.onClose();
                                await widget.onOpenPerformance();
                              },
                            ),
                          ],
                        ),
                      ],
                    ),

                    // 3. TEMA (TC STUDIO PALETTES + OBS QT SYNCED THEME)
                    TcSettingsSection(
                      key: const ValueKey('settings-theme-section'),
                      title: 'Tema de la interfaz',
                      children: [
                        Text(
                          'Elige la paleta visual del estudio móvil (TC Studio).',
                          style: TextStyle(
                            fontSize: 12,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 8),
                        ValueListenableBuilder<TcThemeId>(
                          valueListenable: TcThemeController.instance,
                          builder: (context, activeTheme, _) => Wrap(
                            spacing: 8,
                            runSpacing: 8,
                            children: [
                              for (final option in TcThemeId.values)
                                TcThemeOptionChip(
                                  theme: option,
                                  selected: activeTheme == option,
                                  onTap: () => TcThemeController.instance
                                      .setTheme(option),
                                ),
                            ],
                          ),
                        ),
                        const SizedBox(height: 12),
                        Text(
                          'Tema sincronizado para Escritorio (Qt user.ini):',
                          style: TextStyle(
                            fontSize: 11.5,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final th in kObsThemes)
                              ChoiceChip(
                                label: Text(th.label),
                                selected:
                                    obsThemeForId(_cfg.theme).id == th.id,
                                onSelected: (_) async {
                                  setState(() => _cfg.theme = th.id);
                                  await widget.bridge.executeAction({
                                    'action': 'set_theme',
                                    'theme': th.id,
                                  });
                                },
                              ),
                          ],
                        ),
                      ],
                    ),

                    // 4. DOCK DE OPERAR Y ERGONOMÍA
                    TcSettingsSection(
                      key: const ValueKey('settings-operator-dock-section'),
                      title: 'Dock de operar y ergonomía',
                      children: [
                        SwitchListTile(
                          key: const ValueKey('settings-operator-dock-toggle'),
                          contentPadding: EdgeInsets.zero,
                          title: const Text('Mostrar dock de operar'),
                          subtitle: Text(
                            _operatorDock
                                ? 'Barra inferior rápida con Operar y escenas visible'
                                : 'Oculto para vista limpia del lienzo',
                          ),
                          value: _operatorDock,
                          onChanged: (v) {
                            setState(() => _operatorDock = v);
                            widget.onOperatorDockChanged(v);
                          },
                        ),
                        SwitchListTile(
                          contentPadding: EdgeInsets.zero,
                          title: const Text('Modo de una mano'),
                          subtitle: const Text(
                            'Mantiene accesos rápidos al alcance del pulgar en vertical',
                          ),
                          value: _oneHand,
                          onChanged: (v) async {
                            setState(() => _oneHand = v);
                            await widget.onOneHandChanged(v);
                          },
                        ),
                      ],
                    ),

                    // 4B. ATAJOS DE TECLADO BLUETOOTH / USB Y PEDALERA
                    TcSettingsSection(
                      key: const ValueKey('settings-hotkeys-section'),
                      title: 'Teclado Bluetooth / USB y pedalera',
                      children: [
                        SwitchListTile(
                          key: const ValueKey('settings-hotkeys-toggle'),
                          contentPadding: EdgeInsets.zero,
                          title: const Text('Activar atajos de teclado físico'),
                          subtitle: const Text(
                            'Controla escenas, grabación y Multiview desde teclados externos o pedales HID',
                          ),
                          value: _hotkeysEnabled,
                          onChanged: (v) {
                            setState(() => _hotkeysEnabled = v);
                            widget.onHotkeysEnabledChanged?.call(v);
                          },
                        ),
                        const SizedBox(height: 4),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final item in const [
                              ('1–9', 'Escenas'),
                              ('Espacio / Enter', 'Take'),
                              ('C', 'Corte'),
                              ('M', 'Mutear Mic'),
                              ('R', 'Grabar'),
                              ('P', 'Pausar Rec'),
                              ('F10', 'Replay'),
                              ('F11', 'Multiview'),
                              ('F12', 'Estudio'),
                              ('RePág / AvPág', 'Escena ant/sig'),
                            ])
                              Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 8,
                                  vertical: 4,
                                ),
                                decoration: BoxDecoration(
                                  color: palette.panelRaised,
                                  borderRadius: BorderRadius.circular(8),
                                  border: Border.all(color: palette.borderGray),
                                ),
                                child: RichText(
                                  text: TextSpan(
                                    style: TextStyle(
                                      fontSize: 11,
                                      color: palette.textSecondary,
                                    ),
                                    children: [
                                      TextSpan(
                                        text: '${item.$1} ',
                                        style: TextStyle(
                                          fontWeight: FontWeight.w800,
                                          color: palette.accent,
                                        ),
                                      ),
                                      TextSpan(text: item.$2),
                                    ],
                                  ),
                                ),
                              ),
                          ],
                        ),
                      ],
                    ),

                    // 5. EMISIÓN Y PLATAFORMA
                    TcSettingsSection(
                      title: 'Emisión y plataforma',
                      trailing: TextButton.icon(
                        onPressed: () async {
                          widget.onClose();
                          await widget.onOpenMultistream();
                        },
                        icon: const Icon(Icons.hub_rounded, size: 15),
                        label: const Text('Multistream'),
                      ),
                      children: [
                        ListenableBuilder(
                          listenable: Listenable.merge([_serverCtrl, _keyCtrl]),
                          builder: (_, _) => Wrap(
                            spacing: 6,
                            runSpacing: 6,
                            children: [
                              for (final p in kStreamPlatforms)
                                Builder(
                                  builder: (_) {
                                    final selected = _cfg.platform == p.id;
                                    final hasSaved = selected
                                        ? (_serverCtrl.text.trim().isNotEmpty ||
                                              _keyCtrl.text.trim().isNotEmpty)
                                        : _cfg.hasSavedProfile(p.id);
                                    return ChoiceChip(
                                      key: ValueKey('settings-platform-${p.id}'),
                                      avatar: Icon(
                                        hasSaved
                                            ? Icons.check_circle_rounded
                                            : p.icon,
                                        size: 15,
                                        color: hasSaved
                                            ? const Color(0xFF37D247)
                                            : (selected
                                                  ? palette.accent
                                                  : p.accent),
                                      ),
                                      label: Text(p.label),
                                      selected: selected,
                                      onSelected: (_) =>
                                          _selectStreamPlatform(p),
                                    );
                                  },
                                ),
                            ],
                          ),
                        ),
                        const SizedBox(height: 8),
                        Text(
                          'Cada plataforma inicia vacía la primera vez y guarda su servidor y clave de forma independiente cuando los cargas.',
                          style: TextStyle(
                            fontSize: 11,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 10),
                        TextField(
                          key: const ValueKey('settings-stream-server'),
                          controller: _serverCtrl,
                          autocorrect: false,
                          enableSuggestions: false,
                          decoration: InputDecoration(
                            labelText:
                                'Servidor (RTMP / RTMPS / SRT / RIST / WHIP)',
                            hintText: presetForId(_cfg.platform).serverHint,
                          ),
                        ),
                        ListenableBuilder(
                          listenable: _serverCtrl,
                          builder: (_, _) {
                            if (_serverCtrl.text.trim().isNotEmpty ||
                                !presetForId(_cfg.platform).hasOfficialServer) {
                              return const SizedBox.shrink();
                            }
                            return Padding(
                              padding: const EdgeInsets.only(top: 4),
                              child: Align(
                                alignment: Alignment.centerLeft,
                                child: TextButton.icon(
                                  key: const ValueKey(
                                    'settings-fill-official-server',
                                  ),
                                  style: TextButton.styleFrom(
                                    visualDensity: VisualDensity.compact,
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 8,
                                      vertical: 4,
                                    ),
                                  ),
                                  onPressed: () {
                                    final official = presetForId(
                                      _cfg.platform,
                                    ).defaultServer;
                                    _serverCtrl.value = TextEditingValue(
                                      text: official,
                                      selection: TextSelection.collapsed(
                                        offset: official.length,
                                      ),
                                    );
                                  },
                                  icon: const Icon(Icons.bolt_rounded, size: 15),
                                  label: Text(
                                    'Usar servidor oficial de ${presetForId(_cfg.platform).label}',
                                    style: const TextStyle(fontSize: 11.5),
                                  ),
                                ),
                              ),
                            );
                          },
                        ),
                        const SizedBox(height: 10),
                        TextField(
                          key: const ValueKey('settings-stream-key'),
                          controller: _keyCtrl,
                          obscureText: _obscureKey,
                          autocorrect: false,
                          enableSuggestions: false,
                          decoration: InputDecoration(
                            labelText: 'Clave de transmisión (Stream Key)',
                            hintText: 'Pega aquí tu clave de emisión',
                            suffixIcon: IconButton(
                              onPressed: () =>
                                  setState(() => _obscureKey = !_obscureKey),
                              icon: Icon(
                                _obscureKey
                                    ? Icons.visibility_rounded
                                    : Icons.visibility_off_rounded,
                              ),
                            ),
                          ),
                        ),
                        ListenableBuilder(
                          listenable: Listenable.merge([_serverCtrl, _keyCtrl]),
                          builder: (_, _) {
                            if (_serverCtrl.text.trim().isEmpty &&
                                _keyCtrl.text.trim().isEmpty) {
                              return const SizedBox.shrink();
                            }
                            return Align(
                              alignment: Alignment.centerRight,
                              child: TextButton.icon(
                                style: TextButton.styleFrom(
                                  visualDensity: VisualDensity.compact,
                                  foregroundColor: palette.textSecondary,
                                ),
                                onPressed: () {
                                  _serverCtrl.clear();
                                  _keyCtrl.clear();
                                  _cfg.setProfile(
                                    _cfg.platform,
                                    server: '',
                                    key: '',
                                  );
                                },
                                icon: const Icon(
                                  Icons.delete_outline_rounded,
                                  size: 15,
                                ),
                                label: Text(
                                  'Limpiar ${presetForId(_cfg.platform).label}',
                                  style: const TextStyle(fontSize: 11.5),
                                ),
                              ),
                            );
                          },
                        ),
                        if (_cfg.platform == 'hls_lan' && _hlsBaseUrl.isNotEmpty) ...[
                          const SizedBox(height: 6),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 10,
                              vertical: 8,
                            ),
                            decoration: BoxDecoration(
                              color: palette.panelRaised,
                              borderRadius: BorderRadius.circular(10),
                              border: Border.all(
                                color: const Color(0xFF14B8A6).withValues(alpha: .45),
                              ),
                            ),
                            child: Row(
                              children: [
                                const Icon(
                                  Icons.wifi_tethering_rounded,
                                  size: 16,
                                  color: Color(0xFF14B8A6),
                                ),
                                const SizedBox(width: 8),
                                Expanded(
                                  child: Text(
                                    'URL LAN en vivo (VLC/Safari): ${_hlsBaseUrl}live.m3u8',
                                    style: const TextStyle(fontSize: 11.5),
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ],
                        const SizedBox(height: 6),
                        SwitchListTile(
                          contentPadding: EdgeInsets.zero,
                          title: const Text('Reconexión automática'),
                          subtitle: const Text(
                            'Reintenta automáticamente si cae la red',
                          ),
                          value: _cfg.reconnect,
                          onChanged: (v) => setState(() => _cfg.reconnect = v),
                        ),
                      ],
                    ),

                    // 6. SALIDA, CODIFICADOR Y GRABACIÓN
                    TcSettingsSection(
                      title: 'Calidad de salida, codificador y grabación',
                      children: [
                        Text(
                          'Codificador de video',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final opt in const [
                              (
                                'android_mediacodec_h264',
                                'H.264 (MediaCodec GPU)',
                              ),
                              (
                                'android_mediacodec_hevc',
                                'HEVC / H.265 (GPU)',
                              ),
                              ('android_mediacodec_av1', 'AV1 (GPU)'),
                              ('android_cpu_h264', 'H.264 (CPU Android)'),
                              ('obs_x264', 'x264 (CPU PC)'),
                            ])
                              ChoiceChip(
                                label: Text(opt.$2),
                                selected: _cfg.encoder == opt.$1,
                                onSelected: (_) =>
                                    setState(() => _cfg.encoder = opt.$1),
                              ),
                          ],
                        ),
                        if (_encoderCaps.isNotEmpty) ...[
                          const SizedBox(height: 8),
                          Wrap(
                            spacing: 6,
                            runSpacing: 4,
                            children: [
                              for (final entry in const [
                                ('h264', 'H.264'),
                                ('hevc', 'HEVC'),
                                ('av1', 'AV1'),
                              ])
                                if (_encoderCaps[entry.$1] is Map)
                                  Builder(
                                    builder: (_) {
                                      final m =
                                          _encoderCaps[entry.$1] as Map;
                                      final hw = m['hardware'] == true;
                                      final hdr = m['hdr10'] == true;
                                      final codec =
                                          (m['codec'] as String?) ?? '';
                                      final tag = hdr
                                          ? '${entry.$2} 10-bit HDR (HW)'
                                          : hw
                                          ? '${entry.$2} HW'
                                          : '${entry.$2} SW';
                                      return Chip(
                                        visualDensity: VisualDensity.compact,
                                        avatar: Icon(
                                          hdr
                                              ? Icons.hdr_on_rounded
                                              : hw
                                              ? Icons.memory_rounded
                                              : Icons.code_rounded,
                                          size: 14,
                                          color: hdr
                                              ? const Color(0xFFF59E0B)
                                              : hw
                                              ? const Color(0xFF10B981)
                                              : palette.textSecondary,
                                        ),
                                        label: Text(
                                          codec.isNotEmpty
                                              ? '$tag · $codec'
                                              : tag,
                                          style: const TextStyle(fontSize: 10.5),
                                        ),
                                      );
                                    },
                                  ),
                              if (_encoderCaps['singleAppCapture'] == true)
                                const Chip(
                                  visualDensity: VisualDensity.compact,
                                  avatar: Icon(
                                    Icons.app_shortcut_rounded,
                                    size: 14,
                                    color: Color(0xFF38BDF8),
                                  ),
                                  label: Text(
                                    'Captura App Única (Android 14+)',
                                    style: TextStyle(fontSize: 10.5),
                                  ),
                                ),
                            ],
                          ),
                        ],
                        if (_cfg.encoder == 'android_mediacodec_hevc' ||
                            _cfg.encoder == 'android_mediacodec_av1') ...[
                          const SizedBox(height: 8),
                          Builder(
                            builder: (_) {
                              final capKey = _cfg.encoder == 'android_mediacodec_av1'
                                  ? 'av1'
                                  : 'hevc';
                              final capMap = _encoderCaps[capKey] is Map
                                  ? _encoderCaps[capKey] as Map
                                  : null;
                              final hdrSupported =
                                  capMap == null || capMap['hdr10'] == true;
                              return Column(
                                crossAxisAlignment: CrossAxisAlignment.stretch,
                                children: [
                                  SwitchListTile(
                                    contentPadding: EdgeInsets.zero,
                                    title: const Text('HDR 10-bit (Main10 · BT.2020)'),
                                    subtitle: Text(
                                      hdrSupported
                                          ? 'Codificación 10-bit PQ/HLG en dispositivos compatibles (fallback automático a 8-bit SDR)'
                                          : 'Este dispositivo no anuncia perfil 10-bit HDR hardware para ${capKey.toUpperCase()}',
                                    ),
                                    value: hdrSupported ? _cfg.hdr10 : false,
                                    onChanged: hdrSupported
                                        ? (v) => setState(() => _cfg.hdr10 = v)
                                        : null,
                                  ),
                                  if (hdrSupported && _cfg.hdr10)
                                    SegmentedButton<String>(
                                      segments: const [
                                        ButtonSegment(
                                          value: 'pq',
                                          label: Text('Rec.2100 PQ (ST.2084)'),
                                        ),
                                        ButtonSegment(
                                          value: 'hlg',
                                          label: Text('Rec.2100 HLG'),
                                        ),
                                      ],
                                      selected: {
                                        _cfg.hdrTransfer == 'hlg' ? 'hlg' : 'pq',
                                      },
                                      onSelectionChanged: (s) => setState(
                                        () => _cfg.hdrTransfer = s.first,
                                      ),
                                    ),
                                ],
                              );
                            },
                          ),
                        ],
                        const SizedBox(height: 8),
                        SwitchListTile(
                          contentPadding: EdgeInsets.zero,
                          title: const Text('Video Multipista (Multitrack ABR)'),
                          subtitle: Text(
                            _hlsBaseUrl.isNotEmpty
                                ? 'Genera pista secundaria 720p/sub + playlist adaptativa en ${_hlsBaseUrl}master.m3u8'
                                : 'Genera pista secundaria adaptativa de respaldo simultánea (Enhanced Broadcasting)',
                          ),
                          value: _cfg.multitrackVideo,
                          onChanged: (v) =>
                              setState(() => _cfg.multitrackVideo = v),
                        ),
                        if (_cfg.multitrackVideo) ...[
                          Row(
                            children: [
                              const Expanded(
                                child: Text('Bitrate pista secundaria (720p)'),
                              ),
                              Text(
                                '${_cfg.multitrackSubBitrate} kbps',
                                style: TextStyle(
                                  color: palette.accent,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                            ],
                          ),
                          Slider(
                            min: 600,
                            max: 4500,
                            divisions: 39,
                            value: _cfg.multitrackSubBitrate
                                .toDouble()
                                .clamp(600, 4500),
                            onChanged: (v) => setState(
                              () => _cfg.multitrackSubBitrate =
                                  (v / 100).round() * 100,
                            ),
                          ),
                        ],
                        const SizedBox(height: 12),
                        Row(
                          children: [
                            const Expanded(child: Text('Bitrate de video')),
                            Text(
                              '${_cfg.vBitrate} kbps',
                              style: TextStyle(
                                color: palette.accent,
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
                          onChanged: (v) => setState(
                            () => _cfg.vBitrate = (v / 500).round() * 500,
                          ),
                        ),
                        const SizedBox(height: 8),
                        Text(
                          'Bitrate de audio (AAC)',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final b in const [96, 128, 160, 192, 256, 320])
                              ChoiceChip(
                                label: Text('$b kbps'),
                                selected: _cfg.aBitrate == b,
                                onSelected: (_) =>
                                    setState(() => _cfg.aBitrate = b),
                              ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        Text(
                          'Formato de grabación (Hybrid MP4/MOV resiste cortes de batería)',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final fmt in const [
                              ('hybrid_mp4', 'Hybrid MP4 ★'),
                              ('hybrid_mov', 'Hybrid MOV'),
                              ('mkv', 'MKV'),
                              ('mp4', 'MP4'),
                              ('flv', 'FLV'),
                              ('ts', 'MPEG-TS'),
                              ('hls', 'HLS (.m3u8)'),
                            ])
                              ChoiceChip(
                                label: Text(fmt.$2),
                                selected: _cfg.recFormat == fmt.$1,
                                onSelected: (_) =>
                                    setState(() => _cfg.recFormat = fmt.$1),
                              ),
                          ],
                        ),
                        const SizedBox(height: 10),
                        SizedBox(
                          width: double.infinity,
                          child: OutlinedButton.icon(
                            onPressed: _remuxBusy ? null : _runRemux,
                            icon: _remuxBusy
                                ? const SizedBox(
                                    width: 16,
                                    height: 16,
                                    child: CircularProgressIndicator(
                                      strokeWidth: 2,
                                    ),
                                  )
                                : const Icon(Icons.movie_filter_rounded),
                            label: Text(
                              _remuxBusy
                                  ? 'Remuxeando a MP4 en Movies/OBS...'
                                  : 'Remuxear grabación (MKV/FLV/TS → MP4 en Movies/OBS)',
                            ),
                          ),
                        ),
                        const SizedBox(height: 10),
                        Text(
                          'Pistas de audio de grabación',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: palette.textSecondary,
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
                                label: Text('Pista ${i + 1}'),
                                selected: (_cfg.recTracks & (1 << i)) != 0,
                                onSelected: _cfg.recFormat == 'flv' && i > 0
                                    ? null
                                    : (selected) => setState(() {
                                        if (selected) {
                                          _cfg.recTracks |= 1 << i;
                                        } else {
                                          _cfg.recTracks &= ~(1 << i);
                                          if (_cfg.recTracks == 0) {
                                            _cfg.recTracks = 1;
                                          }
                                        }
                                      }),
                              ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        TextField(
                          controller: _recPathCtrl,
                          decoration: InputDecoration(
                            labelText: 'Carpeta de grabaciones',
                            suffixIcon: IconButton(
                              tooltip: 'Elegir carpeta',
                              icon: const Icon(Icons.folder_open_rounded),
                              onPressed: () async {
                                final path = await widget.bridge
                                    .pickRecordingDirectory();
                                if (mounted &&
                                    path != null &&
                                    path.isNotEmpty) {
                                  _recPathCtrl.text = path;
                                }
                              },
                            ),
                          ),
                        ),
                      ],
                    ),

                    // 7. VIDEO, LIENZO Y CONTROLADOR GRÁFICO
                    TcSettingsSection(
                      title: 'Video, lienzo y FPS',
                      children: [
                        if (locked)
                          Container(
                            margin: const EdgeInsets.only(bottom: 10),
                            padding: const EdgeInsets.all(10),
                            decoration: BoxDecoration(
                              color: palette.statusWarn.withValues(alpha: 0.14),
                              borderRadius: BorderRadius.circular(10),
                              border: Border.all(color: palette.statusWarn),
                            ),
                            child: Text(
                              'Detén la emisión/grabación para aplicar cambios de resolución o FPS en vivo.',
                              style: TextStyle(
                                fontSize: 12,
                                color: palette.statusWarn,
                              ),
                            ),
                          ),
                        Text(
                          'Resolución de lienzo (Base)',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final r in const [
                              (1920, 1080, '1080p 16:9'),
                              (1280, 720, '720p 16:9'),
                              (1080, 1920, '1080p 9:16'),
                              (720, 1280, '720p 9:16'),
                            ])
                              ChoiceChip(
                                label: Text(r.$3),
                                selected:
                                    _cfg.baseW == r.$1 && _cfg.baseH == r.$2,
                                onSelected: (_) => setState(() {
                                  _cfg.baseW = r.$1;
                                  _cfg.baseH = r.$2;
                                }),
                              ),
                          ],
                        ),
                        const SizedBox(height: 10),
                        Text(
                          'Resolución de salida',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final r in const [
                              (1920, 1080, '1080p 16:9'),
                              (1280, 720, '720p 16:9'),
                              (1080, 1920, '1080p 9:16'),
                              (720, 1280, '720p 9:16'),
                            ])
                              ChoiceChip(
                                label: Text(r.$3),
                                selected:
                                    _cfg.outW == r.$1 && _cfg.outH == r.$2,
                                onSelected: (_) => setState(() {
                                  _cfg.outW = r.$1;
                                  _cfg.outH = r.$2;
                                }),
                              ),
                          ],
                        ),
                        const SizedBox(height: 10),
                        SegmentedButton<int>(
                          segments: const [
                            ButtonSegment(value: 30, label: Text('30 FPS')),
                            ButtonSegment(value: 60, label: Text('60 FPS')),
                          ],
                          selected: {_cfg.fps >= 45 ? 60 : 30},
                          onSelectionChanged: (s) =>
                              setState(() => _cfg.fps = s.first),
                        ),
                        const SizedBox(height: 14),
                        Text(
                          'Resolución de vista previa (solo pantalla)',
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 4),
                        Text(
                          'Reduce el uso de GPU, RAM gráfica y batería en la pantalla del celular. No afecta la calidad del directo ni la grabación y se puede cambiar incluso en vivo.',
                          style: TextStyle(
                            fontSize: 11.5,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 8),
                        SegmentedButton<int>(
                          key: const ValueKey('settings-preview-resolution'),
                          segments: const [
                            ButtonSegment(
                              value: 1920,
                              label: Text('1080p'),
                            ),
                            ButtonSegment(
                              value: 1280,
                              label: Text('720p · Ahorro'),
                            ),
                            ButtonSegment(
                              value: 960,
                              label: Text('540p · Eco'),
                            ),
                          ],
                          selected: {_previewMaxEdge},
                          onSelectionChanged: (s) {
                            final next = normalizePreviewMaxEdge(s.first);
                            setState(() => _previewMaxEdge = next);
                            widget.onPreviewMaxEdgeChanged?.call(next);
                          },
                        ),
                        if (Theme.of(context).platform ==
                            TargetPlatform.android) ...[
                          const SizedBox(height: 12),
                          Text(
                            'Controlador gráfico: ${renderer.isEmpty ? "OpenGL ES 3.2 (EGL)" : renderer}',
                            style: TextStyle(
                              fontSize: 12,
                              color: palette.textSecondary,
                            ),
                          ),
                          const SizedBox(height: 6),
                          Align(
                            alignment: Alignment.centerLeft,
                            child: TcDarkButton(
                              label: 'Cambiar controlador gráfico',
                              icon: Icons.memory_rounded,
                              onPressed: locked
                                  ? null
                                  : () async {
                                      final opened = await widget.bridge
                                          .openGraphicsDriverSettings();
                                      if (!opened && mounted) {
                                        widget.onSnack(
                                          'No se pudo abrir el selector de controlador gráfico.',
                                          isError: true,
                                        );
                                      }
                                    },
                            ),
                          ),
                        ],
                      ],
                    ),

                    // 8. TRANSICIONES DE ESCENA
                    TcSettingsSection(
                      key: const ValueKey('settings-transition-section'),
                      title: 'Transiciones de escena',
                      children: [
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final tr in kObsTransitions)
                              ChoiceChip(
                                avatar: Icon(tr.icon, size: 15),
                                label: Text(tr.label),
                                selected: _transitionId == tr.id,
                                onSelected: (_) =>
                                    setState(() => _transitionId = tr.id),
                              ),
                          ],
                        ),
                        if (_transitionId == 'obs_stinger_transition') ...[
                          const SizedBox(height: 10),
                          TcDarkButton(
                            label: _stingerPath.isNotEmpty
                                ? 'Stinger: ${_stingerPath.split('/').last}'
                                : 'Elegir video Stinger (MP4 / WebM / MOV)',
                            icon: Icons.movie_filter_outlined,
                            onPressed: () async {
                              final picked = await widget.bridge.pickBugMedia();
                              if (picked != null && mounted) {
                                setState(() => _stingerPath = picked.path);
                              }
                            },
                          ),
                          const SizedBox(height: 6),
                          Row(
                            children: [
                              const Expanded(
                                child: Text('Punto de transición Stinger'),
                              ),
                              Text('${_stingerPoint.round()} ms'),
                            ],
                          ),
                          Slider(
                            value: _stingerPoint,
                            min: 0,
                            max: 5000,
                            divisions: 100,
                            onChanged: (v) => setState(() => _stingerPoint = v),
                          ),
                        ] else if (_transitionId != 'cut_transition') ...[
                          const SizedBox(height: 10),
                          Row(
                            children: [
                              const Expanded(child: Text('Duración')),
                              Text(
                                '${_transitionDuration.round()} ms',
                                style: TextStyle(
                                  color: palette.accent,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                            ],
                          ),
                          Slider(
                            value: _transitionDuration,
                            min: 50,
                            max: 3000,
                            divisions: 59,
                            onChanged: (v) =>
                                setState(() => _transitionDuration = v),
                          ),
                        ],
                      ],
                    ),

                    // 9. AUDIO
                    TcSettingsSection(
                      title: 'Audio',
                      children: [
                        SegmentedButton<int>(
                          segments: const [
                            ButtonSegment(value: 48000, label: Text('48 kHz')),
                            ButtonSegment(
                              value: 44100,
                              label: Text('44.1 kHz'),
                            ),
                          ],
                          selected: {
                            _cfg.sampleRate == 44100 ? 44100 : 48000,
                          },
                          onSelectionChanged: (s) =>
                              setState(() => _cfg.sampleRate = s.first),
                        ),
                        const SizedBox(height: 8),
                        SegmentedButton<String>(
                          segments: const [
                            ButtonSegment(
                              value: 'Stereo',
                              label: Text('Estéreo'),
                            ),
                            ButtonSegment(value: 'Mono', label: Text('Mono')),
                          ],
                          selected: {
                            _cfg.channels == 'Mono' ? 'Mono' : 'Stereo',
                          },
                          onSelectionChanged: (s) =>
                              setState(() => _cfg.channels = s.first),
                        ),
                      ],
                    ),

                    // 10. CONTROL REMOTO, OBS PC Y PERFILES
                    TcSettingsSection(
                      title: 'Control remoto, OBS PC y perfiles',
                      children: [
                        if (widget.state.pcRemoteMode &&
                            _cfg.profiles.isNotEmpty) ...[
                          Text(
                            'Perfil activo en OBS Studio de PC',
                            style: TextStyle(
                              fontSize: 12,
                              color: palette.accent,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                          const SizedBox(height: 6),
                          Wrap(
                            spacing: 6,
                            runSpacing: 6,
                            children: [
                              for (final prof in _cfg.profiles)
                                ChoiceChip(
                                  label: Text(prof),
                                  selected: _cfg.profile == prof,
                                  onSelected: (_) =>
                                      setState(() => _cfg.profile = prof),
                                ),
                            ],
                          ),
                          const SizedBox(height: 10),
                        ],
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            TcDarkButton(
                              label: widget.state.pcRemoteMode
                                  ? 'OBS PC (${widget.state.pcRemoteHost})'
                                  : 'Conectar a OBS Studio de PC (Wi-Fi)',
                              icon: Icons.desktop_windows_rounded,
                              active: widget.state.pcRemoteMode,
                              activeColor: palette.statusReady,
                              onPressed: () async {
                                widget.onClose();
                                await widget.onOpenPcRemote();
                              },
                            ),
                            TcDarkButton(
                              label: 'Control Remoto Web (QR :4455)',
                              icon: Icons.qr_code_2_rounded,
                              onPressed: widget.bridge.openWebRemoteQr,
                            ),
                          ],
                        ),
                      ],
                    ),

                    // 10B. COPIA DE SEGURIDAD DEL ESTUDIO (.ZIP)
                    TcSettingsSection(
                      title: 'Copia de seguridad del estudio (.zip)',
                      children: [
                        Text(
                          'Exporta o restaura tus escenas (horizontales y verticales), fuentes, moscas y perfiles en un archivo .zip.',
                          style: TextStyle(
                            fontSize: 12,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        SwitchListTile.adaptive(
                          key: const ValueKey('backup-include-keys-switch'),
                          contentPadding: EdgeInsets.zero,
                          dense: true,
                          title: const Text(
                            'Incluir claves de stream en el backup',
                            style: TextStyle(fontSize: 12.5),
                          ),
                          subtitle: Text(
                            'Desactivado por defecto para no exponer tus claves RTMP/SRT.',
                            style: TextStyle(
                              fontSize: 11,
                              color: palette.textSecondary,
                            ),
                          ),
                          value: _backupIncludeKeys,
                          onChanged: _backupBusy
                              ? null
                              : (v) => setState(() => _backupIncludeKeys = v),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            TcDarkButton(
                              key: const ValueKey('backup-export-btn'),
                              label: _backupBusy
                                  ? 'Procesando...'
                                  : 'Exportar Backup (.zip)',
                              icon: Icons.archive_rounded,
                              onPressed: _backupBusy ? null : _exportBackup,
                            ),
                            TcDarkButton(
                              key: const ValueKey('backup-import-btn'),
                              label: 'Importar Backup (.zip)',
                              icon: Icons.unarchive_rounded,
                              onPressed: _backupBusy || locked
                                  ? null
                                  : _importBackup,
                            ),
                          ],
                        ),
                      ],
                    ),

                    // 10C. MÓDULOS BAJO DEMANDA (PLAY FEATURE DELIVERY)
                    if (_onDemandModules.isNotEmpty)
                      TcSettingsSection(
                        key: const ValueKey('settings-ondemand-modules-section'),
                        title: 'Módulos opcionales (descarga bajo demanda)',
                        children: [
                          Text(
                            'En compilaciones Google Play (AAB), Qt/Escritorio, VLC, modelos IA y NDI se descargan solo al usarlos. Firefox siempre permanece integrado para tus inicios de sesión.',
                            style: TextStyle(
                              fontSize: 11.5,
                              color: palette.textSecondary,
                            ),
                          ),
                          const SizedBox(height: 8),
                          for (final mod in _onDemandModules)
                            Builder(
                              builder: (_) {
                                final id = (mod['id'] as String?) ?? '';
                                final label = (mod['label'] as String?) ?? id;
                                final desc = (mod['description'] as String?) ?? '';
                                final sizeMb = (mod['sizeMb'] as num?)?.toInt() ?? 0;
                                final installed = mod['installed'] == true;
                                final bundled = mod['bundled'] == true;
                                final busy =
                                    _installingModuleId == id ||
                                    mod['installing'] == true;
                                return Padding(
                                  padding: const EdgeInsets.only(bottom: 6),
                                  child: Container(
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 10,
                                      vertical: 8,
                                    ),
                                    decoration: BoxDecoration(
                                      color: palette.panelRaised,
                                      borderRadius: BorderRadius.circular(10),
                                      border: Border.all(color: palette.borderGray),
                                    ),
                                    child: Row(
                                      children: [
                                        Icon(
                                          installed
                                              ? Icons.check_circle_rounded
                                              : Icons.cloud_download_rounded,
                                          size: 18,
                                          color: installed
                                              ? palette.statusReady
                                              : palette.accent,
                                        ),
                                        const SizedBox(width: 10),
                                        Expanded(
                                          child: Column(
                                            crossAxisAlignment:
                                                CrossAxisAlignment.start,
                                            children: [
                                              Text(
                                                '$label (~$sizeMb MB)',
                                                style: const TextStyle(
                                                  fontSize: 12.5,
                                                  fontWeight: FontWeight.w700,
                                                ),
                                              ),
                                              if (desc.isNotEmpty)
                                                Text(
                                                  desc,
                                                  style: TextStyle(
                                                    fontSize: 11,
                                                    color: palette.textSecondary,
                                                  ),
                                                ),
                                            ],
                                          ),
                                        ),
                                        const SizedBox(width: 8),
                                        if (installed)
                                          Text(
                                            bundled ? 'Incluido' : 'Instalado',
                                            style: TextStyle(
                                              fontSize: 11.5,
                                              fontWeight: FontWeight.w700,
                                              color: palette.statusReady,
                                            ),
                                          )
                                        else
                                          FilledButton.tonal(
                                            onPressed: busy || _installingModuleId != null
                                                ? null
                                                : () => _installModule(id),
                                            child: Text(
                                              busy ? 'Descargando...' : 'Descargar',
                                              style: const TextStyle(fontSize: 11.5),
                                            ),
                                          ),
                                      ],
                                    ),
                                  ),
                                );
                              },
                            ),
                        ],
                      ),

                    // 11. RUNTIMES NDI & LIVE2D
                    TcSettingsSection(
                      title: 'Runtimes y extensiones (NDI / Live2D)',
                      children: [
                        Text(
                          'Importa libndi.so (ARM64) o live2dcubismcore.min.js para activar NDI y modelos Live2D.',
                          style: TextStyle(
                            fontSize: 12,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 8),
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            TcDarkButton(
                              label: _ndiBusy
                                  ? 'Instalando NDI...'
                                  : 'Instalar runtime NDI',
                              icon: Icons.install_mobile_rounded,
                              onPressed: _ndiBusy ? null : _installNdiRuntime,
                            ),
                            TcDarkButton(
                              label: 'Importar Live2D Cubism Core',
                              icon: Icons.face_retouching_natural_rounded,
                              onPressed: widget.bridge.pickCubismCore,
                            ),
                          ],
                        ),
                      ],
                    ),

                    // 12. ESTADO DEL MOTOR LIBOBS
                    TcSettingsSection(
                      title: 'Estado del motor (libobs directo)',
                      trailing: TextButton(
                        onPressed: () async {
                          widget.onClose();
                          await widget.onOpenStats();
                        },
                        child: const Text('Ver estadísticas'),
                      ),
                      children: [
                        Text(
                          'Arquitectura: libobs directo (Qt6 apagado · 0 MB Qt)',
                          style: TextStyle(
                            fontSize: 12,
                            color: palette.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 4),
                        Text(
                          'FPS: ${widget.state.fps.toStringAsFixed(1)} · Render: ${widget.state.renderMs.toStringAsFixed(1)} ms',
                          style: TextStyle(
                            fontSize: 12,
                            color: palette.textPrimary,
                          ),
                        ),
                        if (widget.state.tempC > 0 || widget.state.ramMb > 0)
                          Text(
                            'Temp: ${widget.state.tempC.toStringAsFixed(1)} °C · Batería: ${widget.state.battery}% · RAM: ${widget.state.ramMb} MB',
                            style: TextStyle(
                              fontSize: 12,
                              color: palette.statusWarn,
                            ),
                          ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
