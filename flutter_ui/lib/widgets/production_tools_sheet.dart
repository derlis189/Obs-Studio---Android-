// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';

Future<void> showProductionToolsSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required List<String> sceneSources,
  required VoidCallback onOpenWebRemoteQr,
  int initialTab = 0,
}) async {
  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(10)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) => FractionallySizedBox(
      heightFactor: 0.88,
      child: ProductionToolsPanel(
        bridge: bridge,
        palette: palette,
        sceneSources: sceneSources,
        onOpenWebRemoteQr: onOpenWebRemoteQr,
        initialTab: initialTab,
      ),
    ),
  );
}

class ProductionToolsPanel extends StatefulWidget {
  final ObsBridge bridge;
  final ObsThemePalette palette;
  final List<String> sceneSources;
  final VoidCallback onOpenWebRemoteQr;
  final bool embedded;
  final int initialTab;

  const ProductionToolsPanel({
    super.key,
    required this.bridge,
    required this.palette,
    required this.sceneSources,
    required this.onOpenWebRemoteQr,
    this.embedded = false,
    this.initialTab = 0,
  });

  @override
  State<ProductionToolsPanel> createState() => _ProductionToolsPanelState();
}

class _ProductionToolsPanelState extends State<ProductionToolsPanel>
    with SingleTickerProviderStateMixin {
  late final TabController _tabs;
  Timer? _pollTimer;

  Map<String, dynamic> _diag = const {};
  Map<String, dynamic> _replay = const {};
  Map<String, dynamic> _iso = const {};
  Map<String, dynamic> _srt = const {};
  Map<String, dynamic> _ndi = const {};
  List<Map<String, dynamic>> _displays = const [];
  Map<String, dynamic> _ptz = const {};
  String _notice = '';
  bool _busy = false;

  // Replay / ISO
  int _replayMaxSec = 30;
  bool _isoMosaic = true;
  late final Set<String> _isoSelectedSources;

  // SRT / NDI
  String _srtMode = 'caller';
  final _srtHost = TextEditingController();
  final _srtPort = TextEditingController(text: '9999');
  final _srtLatency = TextEditingController(text: '250');
  final _srtBitrate = TextEditingController(text: '3500');
  final _srtPassphrase = TextEditingController();
  final _ndiName = TextEditingController(text: 'OBS Android');

  // PTZ add camera
  final _ptzName = TextEditingController(text: tr('Cámara PTZ 1'));
  final _ptzHost = TextEditingController();
  final _ptzPort = TextEditingController(text: '52381');
  String _ptzProto = 'visca_udp';

  ObsThemePalette get _p => widget.palette;

  @override
  void initState() {
    super.initState();
    _tabs = TabController(
      length: 4,
      vsync: this,
      initialIndex: widget.initialTab.clamp(0, 3),
    );
    _isoSelectedSources = widget.sceneSources.take(4).toSet();
    _refreshAll();
    _pollTimer = Timer.periodic(
      const Duration(seconds: 2),
      (_) => _refreshLiveStatus(),
    );
  }

  bool _pollingLive = false;

  @override
  void dispose() {
    _pollTimer?.cancel();
    _tabs.dispose();
    for (final c in [
      _srtHost,
      _srtPort,
      _srtLatency,
      _srtBitrate,
      _srtPassphrase,
      _ndiName,
      _ptzName,
      _ptzHost,
      _ptzPort,
    ]) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> _refreshAll() async {
    final results = await Future.wait([
      widget.bridge.getDiagnostics(),
      widget.bridge.replayAction('status'),
      widget.bridge.isoAction('status'),
      widget.bridge.srtAction('status'),
      widget.bridge.ndiAction('status'),
      widget.bridge.hdmiAction('list'),
      widget.bridge.ptzGetState(),
    ]);
    if (!mounted) return;
    setState(() {
      _diag = results[0];
      _replay = _mapOf(results[1]['stats']);
      _iso = _mapOf(results[2]['stats']);
      _srt = _mapOf(results[3]['status']);
      _ndi = _mapOf(results[4]['status']);
      final rawD = results[5]['displays'];
      _displays = rawD is List
          ? rawD.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList()
          : const [];
      _ptz = results[6];
    });
  }

  Future<void> _refreshLiveStatus() async {
    if (!mounted || _busy || _pollingLive) return;
    final idx = _tabs.index;
    // Tab 0 (Diagnostics) runs expensive MediaCodecList/NetworkInterface probes — refresh on manual tap only.
    if (idx == 0) return;
    _pollingLive = true;
    try {
      if (idx == 1) {
        final r = await widget.bridge.replayAction('status');
        final i = await widget.bridge.isoAction('status');
        if (mounted) {
          setState(() {
            _replay = _mapOf(r['stats']);
            _iso = _mapOf(i['stats']);
          });
        }
      } else if (idx == 2) {
        final s = await widget.bridge.srtAction('status');
        final n = await widget.bridge.ndiAction('status');
        if (mounted) {
          setState(() {
            _srt = _mapOf(s['status']);
            _ndi = _mapOf(n['status']);
          });
        }
      }
    } finally {
      _pollingLive = false;
    }
  }

  Map<String, dynamic> _mapOf(dynamic v) =>
      v is Map ? Map<String, dynamic>.from(v) : const {};

  Future<void> _run(Future<void> Function() task) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await task();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Widget _card(String title, Widget child, {Widget? trailing}) => Container(
        width: double.infinity,
        margin: const EdgeInsets.only(bottom: 10),
        padding: const EdgeInsets.all(11),
        decoration: BoxDecoration(
          color: _p.bgWindow,
          borderRadius: BorderRadius.circular(8),
          border: Border.all(color: _p.borderStrong),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    title,
                    style: TextStyle(
                      color: _p.text,
                      fontSize: 13,
                      fontWeight: FontWeight.w800,
                    ),
                  ),
                ),
                ?trailing,
              ],
            ),
            const SizedBox(height: 8),
            child,
          ],
        ),
      );

  Widget _banner(String text, {bool warn = false}) => Container(
        width: double.infinity,
        margin: const EdgeInsets.only(bottom: 8),
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
        decoration: BoxDecoration(
          color: (warn ? _p.recAmber : _p.primaryLight).withValues(alpha: 0.14),
          borderRadius: BorderRadius.circular(6),
          border: Border.all(
            color: (warn ? _p.recAmber : _p.primaryLight).withValues(alpha: 0.45),
          ),
        ),
        child: Text(
          text,
          style: TextStyle(
            color: warn ? _p.recAmber : _p.text,
            fontSize: 11.5,
          ),
        ),
      );

  Widget _buildDiagnosticsTab() {
    final codecs = (_diag['codecs'] as List?)
            ?.whereType<Map>()
            .map((e) => Map<String, dynamic>.from(e))
            .toList() ??
        const <Map<String, dynamic>>[];
    final net = _mapOf(_diag['network']);
    final audio = _mapOf(_diag['audio']);
    final runtimes = _mapOf(_diag['runtimes']);
    final omtList = (_diag['omtMdnsSources'] as List?)
            ?.whereType<Map>()
            .map((e) => Map<String, dynamic>.from(e))
            .toList() ??
        const <Map<String, dynamic>>[];
    final ndiList = (_diag['ndiMdnsSources'] as List?)
            ?.whereType<Map>()
            .map((e) => Map<String, dynamic>.from(e))
            .toList() ??
        const <Map<String, dynamic>>[];
    final cgnatWarn = (net['cgnatWarning'] as String?) ?? '';
    final audioWarn = (audio['playbackWarning'] as String?) ?? '';
    final codecAdvice = (_diag['codecAdvice'] as String?) ?? '';
    final ips = ((net['ipv4List'] as List?) ?? const []).join(', ');
    final ndiInstalled = runtimes['ndiInstalled'] == true;
    final cubismInstalled = runtimes['cubismInstalled'] == true;

    return ListView(
      padding: const EdgeInsets.all(12),
      children: [
        if (audioWarn.isNotEmpty) _banner(trDynamic(audioWarn), warn: true),
        if (cgnatWarn.isNotEmpty) _banner(trDynamic(cgnatWarn), warn: true),
        _card(
          tr('Dispositivo, RAM y Presupuesto Replay'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '${_diag['deviceModel'] ?? 'Android'} · ABI ${_diag['abi'] ?? 'arm64-v8a'} · API ${_diag['sdkInt'] ?? ''}',
                style: TextStyle(color: _p.text, fontSize: 12.5),
              ),
              const SizedBox(height: 4),
              Text(
                tr(
                  'RAM libre: {avail} MB / {total} MB · Límite Replay dinámico: {budget} MiB',
                  {
                    'avail': _diag['ramAvailMb'] ?? 0,
                    'total': _diag['ramTotalMb'] ?? 0,
                    'budget': _diag['replayBudgetMb'] ?? 96,
                  },
                ),
                style: TextStyle(color: _p.textMuted, fontSize: 11.5),
              ),
            ],
          ),
          trailing: IconButton(
            visualDensity: VisualDensity.compact,
            onPressed: _refreshAll,
            icon: Icon(Icons.refresh_rounded, size: 18, color: _p.primaryLight),
          ),
        ),
        _card(
          tr('Codificadores MediaCodec (Hardware)'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (codecAdvice.isNotEmpty) _banner(trDynamic(codecAdvice)),
              for (final c in codecs)
                Padding(
                  padding: const EdgeInsets.only(bottom: 5),
                  child: Row(
                    children: [
                      Icon(
                        c['supported'] == true
                            ? (c['hardware'] == true
                                ? Icons.memory_rounded
                                : Icons.code_rounded)
                            : Icons.block_rounded,
                        size: 16,
                        color: c['supported'] == true
                            ? (c['hardware'] == true
                                ? _p.activeGreen
                                : _p.recAmber)
                            : _p.textMuted,
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Builder(
                          builder: (_) {
                            final detail = c['supported'] == true
                                ? tr('{mode} · máx {max} inst.', {
                                    'mode': c['hardware'] == true ? 'HW' : 'SW',
                                    'max': c['maxInstances'],
                                  })
                                : tr('No disponible');
                            final dims = (c['maxWidth'] as num? ?? 0) > 0
                                ? ' · ${c['maxWidth']}×${c['maxHeight']}'
                                : '';
                            return Text(
                              '${c['label']}: $detail$dims',
                              style: TextStyle(color: _p.text, fontSize: 11.5),
                            );
                          },
                        ),
                      ),
                    ],
                  ),
                ),
            ],
          ),
        ),
        _card(
          tr('Red LAN, OMT y NDI (mDNS automático)'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Builder(
                builder: (_) {
                  final wifi = net['wifi'] == true ? 'Wi-Fi' : '';
                  final eth = net['ethernet'] == true ? ' Ethernet' : '';
                  final cellLabel = tr('Datos móviles');
                  final cell = net['cellular'] == true ? ' $cellLabel' : '';
                  return Text(
                    tr('Transporte: {transport} · IPv4: {ipv4}', {
                      'transport': '$wifi$eth$cell',
                      'ipv4': ips.isEmpty ? tr('ninguna') : ips,
                    }),
                    style: TextStyle(color: _p.textMuted, fontSize: 11.5),
                  );
                },
              ),
              const SizedBox(height: 6),
              Text(
                tr('Fuentes OMT detectadas (_omt._tcp): {sources}', {
                  'sources': omtList.isEmpty
                      ? tr('ninguna en LAN')
                      : omtList.map((e) => '${e['name']} (${e['url']})').join(', '),
                }),
                style: TextStyle(color: _p.text, fontSize: 11.5),
              ),
              const SizedBox(height: 4),
              Text(
                tr('Fuentes NDI detectadas (_ndi._tcp): {sources}', {
                  'sources': ndiList.isEmpty
                      ? tr('ninguna en LAN')
                      : ndiList.map((e) => '${e['name']} (${e['address']})').join(', '),
                }),
                style: TextStyle(color: _p.text, fontSize: 11.5),
              ),
              const SizedBox(height: 8),
              OutlinedButton.icon(
                onPressed: widget.onOpenWebRemoteQr,
                icon: const Icon(Icons.qr_code_2_rounded, size: 16),
                label: Text(tr('Abrir Control Remoto Web (QR)')),
              ),
            ],
          ),
        ),
        _card(
          tr('Runtimes opcionales externos (NDI y Live2D)'),
          Column(
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      tr('NDI ARM64 (libndi.so): {status}', {
                        'status': ndiInstalled
                            ? tr('Instalado')
                            : tr('No instalado'),
                      }),
                      style: TextStyle(
                        color: ndiInstalled ? _p.activeGreen : _p.text,
                        fontSize: 12,
                      ),
                    ),
                  ),
                  FilledButton.tonal(
                    onPressed: () => _run(() async {
                      final picked = await widget.bridge.pickFile(
                        extensions: const ['so', 'zip'],
                      );
                      if (picked != null && picked.path.isNotEmpty) {
                        final r = await widget.bridge.installNdiRuntime(picked.path);
                        if (mounted) {
                          setState(() => _notice = r.message);
                        }
                        await _refreshAll();
                      }
                    }),
                    child: Text(tr('Importar NDI')),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              Row(
                children: [
                  Expanded(
                    child: Text(
                      tr('Live2D Cubism Core: {status}', {
                        'status': cubismInstalled
                            ? tr('Instalado')
                            : tr('No instalado'),
                      }),
                      style: TextStyle(
                        color: cubismInstalled ? _p.activeGreen : _p.text,
                        fontSize: 12,
                      ),
                    ),
                  ),
                  FilledButton.tonal(
                    onPressed: () async {
                      await widget.bridge.pickCubismCore();
                    },
                    child: Text(tr('Importar Cubism')),
                  ),
                ],
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildReplayIsoTab() {
    final replayActive = _replay['active'] == true;
    final bufferedSec = (_replay['bufferedSec'] as num?)?.toDouble() ?? 0.0;
    final bufferedMb = (_replay['bufferedMb'] as num?)?.toDouble() ?? 0.0;
    final budgetMb = (_replay['budgetMb'] as num?)?.toInt() ?? 96;
    final isoActive = _iso['active'] == true;
    final isoElapsed = (_iso['elapsedSec'] as num?)?.toInt() ?? 0;

    return ListView(
      padding: const EdgeInsets.all(12),
      children: [
        _card(
          tr('Repetición Instantánea (Instant Replay)'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                replayActive
                    ? tr('ACTIVO · {sec} s en RAM ({used} / {budget} MiB)', {
                        'sec': bufferedSec.toStringAsFixed(1),
                        'used': bufferedMb.toStringAsFixed(1),
                        'budget': budgetMb,
                      })
                    : tr('Detenido · Presupuesto dinámico: {budget} MiB', {
                        'budget': budgetMb,
                      }),
                style: TextStyle(
                  color: replayActive ? _p.activeGreen : _p.textMuted,
                  fontSize: 12,
                  fontWeight: FontWeight.w700,
                ),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 6,
                children: [
                  for (final sec in [15, 30, 60])
                    ChoiceChip(
                      label: Text('${sec}s'),
                      selected: _replayMaxSec == sec,
                      onSelected: replayActive
                          ? null
                          : (_) => setState(() => _replayMaxSec = sec),
                    ),
                ],
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  FilledButton.icon(
                    onPressed: _busy
                        ? null
                        : () => _run(() async {
                              final r = await widget.bridge.replayAction(
                                replayActive ? 'stop' : 'start',
                                maxSec: _replayMaxSec,
                              );
                              if (mounted) {
                                setState(() {
                                  _replay = _mapOf(r['stats']);
                                  _notice = (r['message'] as String?) ?? '';
                                });
                              }
                            }),
                    style: FilledButton.styleFrom(
                      backgroundColor: replayActive ? _p.liveRed : null,
                    ),
                    icon: Icon(
                      replayActive ? Icons.stop_rounded : Icons.replay_rounded,
                      size: 16,
                    ),
                    label: Text(
                      replayActive
                          ? tr('Detener buffer')
                          : tr('Iniciar buffer'),
                    ),
                  ),
                  if (replayActive) ...[
                    FilledButton.tonalIcon(
                      onPressed: _busy
                          ? null
                          : () => _run(() async {
                                final r = await widget.bridge.replayAction(
                                  'save',
                                  clipSec: 15,
                                );
                                if (mounted) {
                                  setState(() => _notice = (r['message'] as String?) ?? '');
                                }
                              }),
                      icon: const Icon(Icons.save_alt_rounded, size: 16),
                      label: Text(tr('Guardar 15s')),
                    ),
                    FilledButton.tonalIcon(
                      onPressed: _busy
                          ? null
                          : () => _run(() async {
                                final r = await widget.bridge.replayAction(
                                  'save',
                                  clipSec: 30,
                                );
                                if (mounted) {
                                  setState(() => _notice = (r['message'] as String?) ?? '');
                                }
                              }),
                      icon: const Icon(Icons.save_alt_rounded, size: 16),
                      label: Text(tr('Guardar 30s')),
                    ),
                  ],
                ],
              ),
            ],
          ),
        ),
        _card(
          tr('Grabación ISO (Multi-fuente / Mosaico 2×2)'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                isoActive
                    ? tr('GRABANDO ISO · {sec}s', {'sec': isoElapsed})
                    : tr('Elige hasta 4 fuentes de la escena actual:'),
                style: TextStyle(
                  color: isoActive ? _p.liveRed : _p.textMuted,
                  fontSize: 12,
                  fontWeight: FontWeight.w700,
                ),
              ),
              SwitchListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                title: Text(
                  tr('Modo Mosaico 2×2 (1 encoder GPU · 75% menos carga térmica)'),
                  style: const TextStyle(fontSize: 12),
                ),
                value: _isoMosaic,
                onChanged: isoActive ? null : (v) => setState(() => _isoMosaic = v),
              ),
              if (widget.sceneSources.isEmpty)
                Text(
                  tr('Agregá fuentes a la escena para grabar en ISO.'),
                  style: TextStyle(color: _p.textMuted, fontSize: 11.5),
                )
              else
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    for (final s in widget.sceneSources)
                      FilterChip(
                        label: Text(s, style: const TextStyle(fontSize: 11.5)),
                        selected: _isoSelectedSources.contains(s),
                        onSelected: isoActive
                            ? null
                            : (sel) => setState(() {
                                  if (sel && _isoSelectedSources.length < 4) {
                                    _isoSelectedSources.add(s);
                                  } else {
                                    _isoSelectedSources.remove(s);
                                  }
                                }),
                      ),
                  ],
                ),
              const SizedBox(height: 10),
              FilledButton.icon(
                onPressed: _busy
                    ? null
                    : () => _run(() async {
                          final r = await widget.bridge.isoAction(
                            isoActive ? 'stop' : 'start',
                            config: isoActive
                                ? null
                                : {
                                    'sources': _isoSelectedSources.toList(),
                                    'mosaic': _isoMosaic,
                                    'width': 1280,
                                    'height': 720,
                                    'bitrate': 4500,
                                    'includeAudio': true,
                                  },
                          );
                          if (mounted) {
                            setState(() {
                              _iso = _mapOf(r['stats']);
                              _notice = (r['message'] as String?) ?? '';
                            });
                          }
                        }),
                style: FilledButton.styleFrom(
                  backgroundColor: isoActive ? _p.liveRed : null,
                ),
                icon: Icon(
                  isoActive ? Icons.stop_rounded : Icons.fiber_manual_record_rounded,
                  size: 16,
                ),
                label: Text(
                  isoActive
                      ? tr('Detener ISO')
                      : tr('Iniciar grabación ISO'),
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildOutputsTab() {
    final srtActive = _srt['active'] == true;
    final ndiActive = _ndi['active'] == true;
    final net = _mapOf(_diag['network']);
    final likelyCgnat = net['likelyCgnat'] == true;

    return ListView(
      padding: const EdgeInsets.all(12),
      children: [
        _card(
          tr('Salida SRT (Caller / Listener)'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (likelyCgnat && _srtMode == 'listener')
                _banner(
                  tr('Estás en datos móviles (CGNAT): SRT Listener probablemente no recibirá conexiones entrantes. Cambiá a modo Caller.'),
                  warn: true,
                ),
              SegmentedButton<String>(
                segments: [
                  ButtonSegment(value: 'caller', label: Text(tr('Caller'))),
                  ButtonSegment(value: 'listener', label: Text(tr('Listener'))),
                  ButtonSegment(value: 'srtla', label: Text(tr('SRTLA'))),
                ],
                selected: {_srtMode},
                onSelectionChanged: srtActive
                    ? null
                    : (s) => setState(() => _srtMode = s.first),
              ),
              const SizedBox(height: 8),
              if (_srtMode == 'srtla' || _srt.containsKey('bondedPaths'))
                Text(
                  tr(
                    'SRTLA experimental · Wi-Fi y datos móviles. Requiere un receptor SRTLA. Puede generar cargos. Rutas conectadas: {paths}/2.',
                    {'paths': _srt['bondedPaths'] ?? 0},
                  ),
                ),
              if (_srtMode != 'listener')
                TextField(
                  controller: _srtHost,
                  enabled: !srtActive,
                  decoration: InputDecoration(
                    labelText: tr('Host / IP destino SRT'),
                    isDense: true,
                  ),
                ),
              const SizedBox(height: 8),
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _srtPort,
                      enabled: !srtActive,
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                        labelText: tr('Puerto'),
                        isDense: true,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: TextField(
                      controller: _srtLatency,
                      enabled: !srtActive,
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                        labelText: tr('Latencia ms'),
                        isDense: true,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: TextField(
                      controller: _srtBitrate,
                      enabled: !srtActive,
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                        labelText: tr('kbps'),
                        isDense: true,
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              TextField(
                controller: _srtPassphrase,
                enabled: !srtActive,
                obscureText: true,
                decoration: InputDecoration(
                  labelText: tr('Passphrase cifrado (opcional, 10-79 caracteres)'),
                  isDense: true,
                ),
              ),
              const SizedBox(height: 10),
              FilledButton.icon(
                onPressed: _busy
                    ? null
                    : () => _run(() async {
                          final r = await widget.bridge.srtAction(
                            srtActive ? 'stop' : 'start',
                            mode: _srtMode,
                            host: _srtHost.text.trim(),
                            port: int.tryParse(_srtPort.text.trim()) ?? 9999,
                            latencyMs: int.tryParse(_srtLatency.text.trim()) ?? 250,
                            passphrase: _srtPassphrase.text.trim(),
                            bitrateKbps: int.tryParse(_srtBitrate.text.trim()) ?? 3500,
                          );
                          if (mounted) {
                            setState(() {
                              _srt = _mapOf(r['status']);
                              _notice = (r['message'] as String?) ?? '';
                            });
                          }
                        }),
                style: FilledButton.styleFrom(
                  backgroundColor: srtActive ? _p.liveRed : null,
                ),
                icon: Icon(srtActive ? Icons.stop_rounded : Icons.podcasts_rounded, size: 16),
                label: Text(
                  srtActive ? tr('Detener SRT') : tr('Iniciar salida SRT'),
                ),
              ),
            ],
          ),
        ),
        _card(
          tr('Salida NDI en red'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              TextField(
                controller: _ndiName,
                enabled: !ndiActive,
                decoration: InputDecoration(
                  labelText: tr('Nombre del canal NDI'),
                  isDense: true,
                ),
              ),
              const SizedBox(height: 8),
              FilledButton.icon(
                onPressed: _busy
                    ? null
                    : () => _run(() async {
                          final r = await widget.bridge.ndiAction(
                            ndiActive ? 'stop' : 'start',
                            name: _ndiName.text.trim(),
                          );
                          if (mounted) {
                            setState(() {
                              _ndi = _mapOf(r['status']);
                              _notice = (r['message'] as String?) ?? '';
                            });
                          }
                        }),
                style: FilledButton.styleFrom(
                  backgroundColor: ndiActive ? _p.liveRed : null,
                ),
                icon: Icon(ndiActive ? Icons.stop_rounded : Icons.cast_rounded, size: 16),
                label: Text(
                  ndiActive
                      ? tr('Detener salida NDI')
                      : tr('Iniciar salida NDI'),
                ),
              ),
            ],
          ),
        ),
        _card(
          tr('Salida HDMI / Pantalla externa (Miracast)'),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (_displays.isEmpty)
                Text(
                  tr('No se detectan pantallas HDMI/USB-C o Wi-Fi conectadas.'),
                  style: TextStyle(color: _p.textMuted, fontSize: 12),
                )
              else
                for (final d in _displays)
                  ListTile(
                    dense: true,
                    contentPadding: EdgeInsets.zero,
                    title: Text('${d['name']} (${d['width']}×${d['height']})'),
                    trailing: FilledButton.tonal(
                      onPressed: _busy
                          ? null
                          : () => _run(() async {
                                final active = d['active'] == true;
                                final r = await widget.bridge.hdmiAction(
                                  active ? 'stop' : 'start',
                                  displayId: (d['id'] as num?)?.toInt() ?? -1,
                                );
                                final rawD = r['displays'];
                                if (mounted) {
                                  setState(() {
                                    _displays = rawD is List
                                        ? rawD.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList()
                                        : const [];
                                  });
                                }
                              }),
                      child: Text(
                        d['active'] == true ? tr('Detener') : tr('Enviar'),
                      ),
                    ),
                  ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildPtzTab() {
    final cams = (_ptz['cameras'] as List?)
            ?.whereType<Map>()
            .map((e) => Map<String, dynamic>.from(e))
            .toList() ??
        const <Map<String, dynamic>>[];
    final activeIndex = ((_ptz['activeIndex'] as num?)?.toInt() ?? 0)
        .clamp(0, cams.isEmpty ? 0 : cams.length - 1);
    final status = (_ptz['status'] as String?) ?? '';

    Future<void> ptzSend(Map<String, dynamic> act) async {
      final res = await widget.bridge.ptzAction(act);
      final st = await widget.bridge.ptzGetState();
      if (mounted) {
        setState(() {
          _ptz = st;
          final m = res['message'] as String?;
          if (m != null && m.isNotEmpty) _notice = m;
        });
      }
    }

    return ListView(
      padding: const EdgeInsets.all(12),
      children: [
        if (status.isNotEmpty) _banner(trDynamic(status)),
        _card(
          tr('Cámara PTZ activa ({count})', {'count': cams.length}),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (cams.isNotEmpty)
                DropdownButtonFormField<int>(
                  key: ValueKey('ptz_${activeIndex}_${cams.length}'),
                  initialValue: activeIndex,
                  isExpanded: true,
                  isDense: true,
                  decoration: InputDecoration(
                    labelText: tr('Cámara seleccionada'),
                  ),
                  items: [
                    for (var i = 0; i < cams.length; i++)
                      DropdownMenuItem<int>(
                        value: i,
                        child: Text('${cams[i]['name']} (${cams[i]['protocol']} · ${cams[i]['host']})'),
                      ),
                  ],
                  onChanged: (v) {
                    if (v != null) ptzSend({'action': 'select_camera', 'index': v});
                  },
                )
              else
                Text(
                  tr('Agregá una cámara IP (VISCA / ONVIF / Pelco-D) o pulsá Descubrir ONVIF.'),
                  style: TextStyle(color: _p.textMuted, fontSize: 12),
                ),
              const SizedBox(height: 10),
              Center(
                child: Column(
                  children: [
                    IconButton.filledTonal(
                      onPressed: () => ptzSend({'action': 'move', 'pan': 0, 'tilt': 0.5}),
                      icon: const Icon(Icons.keyboard_arrow_up_rounded),
                    ),
                    Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        IconButton.filledTonal(
                          onPressed: () => ptzSend({'action': 'move', 'pan': -0.5, 'tilt': 0}),
                          icon: const Icon(Icons.keyboard_arrow_left_rounded),
                        ),
                        const SizedBox(width: 8),
                        FilledButton(
                          onPressed: () => ptzSend({'action': 'stop'}),
                          child: Text(tr('STOP')),
                        ),
                        const SizedBox(width: 8),
                        IconButton.filledTonal(
                          onPressed: () => ptzSend({'action': 'move', 'pan': 0.5, 'tilt': 0}),
                          icon: const Icon(Icons.keyboard_arrow_right_rounded),
                        ),
                      ],
                    ),
                    IconButton.filledTonal(
                      onPressed: () => ptzSend({'action': 'move', 'pan': 0, 'tilt': -0.5}),
                      icon: const Icon(Icons.keyboard_arrow_down_rounded),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 6,
                children: [
                  OutlinedButton.icon(
                    onPressed: () => ptzSend({'action': 'move', 'pan': 0, 'tilt': 0, 'zoom': 0.5}),
                    icon: const Icon(Icons.zoom_in_rounded, size: 16),
                    label: Text(tr('Zoom +')),
                  ),
                  OutlinedButton.icon(
                    onPressed: () => ptzSend({'action': 'move', 'pan': 0, 'tilt': 0, 'zoom': -0.5}),
                    icon: const Icon(Icons.zoom_out_rounded, size: 16),
                    label: Text(tr('Zoom -')),
                  ),
                  OutlinedButton.icon(
                    onPressed: () => ptzSend({'action': 'home'}),
                    icon: const Icon(Icons.home_rounded, size: 16),
                    label: Text(tr('Home')),
                  ),
                  OutlinedButton.icon(
                    onPressed: () => ptzSend({'action': 'discover_onvif'}),
                    icon: const Icon(Icons.radar_rounded, size: 16),
                    label: Text(tr('Descubrir ONVIF')),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (var p = 1; p <= 6; p++)
                    ActionChip(
                      label: Text(tr('Preset {n}', {'n': p})),
                      onPressed: () => ptzSend({'action': 'preset_recall', 'preset': p}),
                    ),
                ],
              ),
            ],
          ),
        ),
        _card(
          tr('Agregar cámara PTZ'),
          Column(
            children: [
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _ptzName,
                      decoration: InputDecoration(
                        labelText: tr('Nombre'),
                        isDense: true,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: DropdownButtonFormField<String>(
                      key: ValueKey('proto_$_ptzProto'),
                      initialValue: _ptzProto,
                      isDense: true,
                      decoration: InputDecoration(labelText: tr('Protocolo')),
                      items: const [
                        DropdownMenuItem(value: 'visca_udp', child: Text('VISCA UDP')),
                        DropdownMenuItem(value: 'visca_tcp', child: Text('VISCA TCP')),
                        DropdownMenuItem(value: 'onvif', child: Text('ONVIF')),
                        DropdownMenuItem(value: 'pelco_d_udp', child: Text('Pelco-D UDP')),
                      ],
                      onChanged: (v) {
                        if (v != null) setState(() => _ptzProto = v);
                      },
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              Row(
                children: [
                  Expanded(
                    flex: 2,
                    child: TextField(
                      controller: _ptzHost,
                      decoration: InputDecoration(
                        labelText: tr('IP LAN (ej. 192.168.1.50)'),
                        isDense: true,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: TextField(
                      controller: _ptzPort,
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                        labelText: tr('Puerto'),
                        isDense: true,
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              SizedBox(
                width: double.infinity,
                child: FilledButton.icon(
                  onPressed: () => ptzSend({
                    'action': 'add_camera',
                    'name': _ptzName.text.trim(),
                    'protocol': _ptzProto,
                    'host': _ptzHost.text.trim(),
                    'port': int.tryParse(_ptzPort.text.trim()) ?? 52381,
                  }),
                  icon: const Icon(Icons.add_rounded, size: 16),
                  label: Text(tr('Guardar cámara PTZ')),
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final content = Column(
      children: [
        if (!widget.embedded)
          Padding(
            padding: const EdgeInsets.fromLTRB(14, 10, 6, 4),
            child: Row(
              children: [
                Icon(Icons.handyman_rounded, color: _p.primaryLight, size: 20),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    tr('Herramientas de Producción'),
                    style: TextStyle(
                      color: _p.text,
                      fontSize: 15,
                      fontWeight: FontWeight.w800,
                    ),
                  ),
                ),
                IconButton(
                  onPressed: () => Navigator.pop(context),
                  icon: Icon(Icons.close_rounded, color: _p.textMuted),
                ),
              ],
            ),
          ),
        TabBar(
          controller: _tabs,
          isScrollable: true,
          tabAlignment: TabAlignment.start,
          indicatorColor: _p.primaryLight,
          labelColor: _p.text,
          unselectedLabelColor: _p.textMuted,
          tabs: [
            Tab(
              icon: const Icon(Icons.monitor_heart_rounded, size: 16),
              text: tr('Diagnóstico'),
            ),
            Tab(
              icon: const Icon(Icons.replay_rounded, size: 16),
              text: tr('Replay / ISO'),
            ),
            Tab(
              icon: const Icon(Icons.podcasts_rounded, size: 16),
              text: tr('SRT / NDI / HDMI'),
            ),
            Tab(
              icon: const Icon(Icons.control_camera_rounded, size: 16),
              text: tr('PTZ'),
            ),
          ],
        ),
        if (_notice.isNotEmpty)
          Container(
            width: double.infinity,
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
            color: _p.primaryLight.withValues(alpha: 0.14),
            child: Text(
              trDynamic(_notice),
              style: TextStyle(color: _p.text, fontSize: 11.5),
            ),
          ),
        Expanded(
          child: TabBarView(
            controller: _tabs,
            children: [
              _buildDiagnosticsTab(),
              _buildReplayIsoTab(),
              _buildOutputsTab(),
              _buildPtzTab(),
            ],
          ),
        ),
      ],
    );
    return widget.embedded ? content : SafeArea(child: content);
  }
}
