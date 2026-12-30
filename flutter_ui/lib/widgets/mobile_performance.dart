// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import '../main.dart' show normalizePreviewMaxEdge;
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';

class MobilePerformanceSheet extends StatefulWidget {
  final ObsBridge bridge;
  final ObsThemePalette palette;
  final bool oneHand;
  final int previewMaxEdge;
  final ValueChanged<bool> onLayout;
  final ValueChanged<int>? onPreviewMaxEdgeChanged;
  const MobilePerformanceSheet({
    super.key,
    required this.bridge,
    required this.palette,
    required this.oneHand,
    this.previewMaxEdge = 1920,
    required this.onLayout,
    this.onPreviewMaxEdgeChanged,
  });
  @override
  State<MobilePerformanceSheet> createState() => _MobilePerformanceState();
}

class _MobilePerformanceState extends State<MobilePerformanceSheet>
    with WidgetsBindingObserver {
  Map<String, String> get names => {
    'AUTO': tr('Automático'),
    'ECO': tr('Eco'),
    'BALANCED': tr('Equilibrado'),
    'PRO': tr('Pro'),
  };
  late bool oneHand = widget.oneHand;
  late int previewMaxEdge = normalizePreviewMaxEdge(widget.previewMaxEdge);
  Map<String, dynamic> policy = {};
  List<Map<String, dynamic>> rows = [];
  String? error;
  Timer? poll;
  Timer? deadline;
  bool busy = false;
  bool saving = false;
  bool sharingLog = false;
  String? diagStatus;
  int generation = 0;
  bool get measuring => deadline != null;
  ObsThemePalette get p => widget.palette;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(refresh());
    poll = Timer.periodic(const Duration(seconds: 2), (_) => refresh());
  }

  static double cost(Map<String, dynamic> r) =>
      ((r['tickMs'] as num? ?? 0) + (r['renderMs'] as num? ?? 0)).toDouble();

  Future<void> refresh() async {
    if (busy || saving) return;
    busy = true;
    final id = generation;
    try {
      final next = await widget.bridge.mobilePolicy();
      if (!mounted || id != generation) return;
      final list = measuring ? await widget.bridge.sourceTimings(true) : null;
      if (!mounted || id != generation) return;
      list?.sort((a, b) => cost(b).compareTo(cost(a)));
      setState(() {
        policy = next;
        if (list != null) rows = list;
        error = null;
      });
    } catch (_) {
      if (mounted && generation == id) {
        setState(() => error = tr('No se pudo leer el motor local.'));
      }
    } finally {
      busy = false;
    }
  }

  Future<void> save({String? profile, bool? layout}) async {
    if (saving) return;
    generation++;
    setState(() => saving = true);
    try {
      if (layout != null) {
        final value = await widget.bridge.oneHand(layout);
        if (!mounted) return;
        oneHand = value;
        widget.onLayout(value);
      } else {
        final next = await widget.bridge.mobilePolicy(profile);
        if (!mounted) return;
        policy = next;
      }
      error = null;
    } catch (_) {
      error = tr('No se pudo guardar el ajuste.');
    } finally {
      if (mounted) setState(() => saving = false);
    }
  }

  Future<void> release() async {
    try {
      await widget.bridge.sourceTimings(false);
    } catch (_) {
      // The native watchdog also shuts sampling down after six seconds.
    }
  }

  void stop() {
    if (!measuring) return;
    generation++;
    deadline?.cancel();
    deadline = null;
    unawaited(release());
  }

  void toggle() {
    if (measuring) {
      setState(stop);
      return;
    }
    setState(() {
      generation++;
      rows = [];
      deadline = Timer(const Duration(seconds: 20), () {
        if (mounted) setState(stop);
      });
    });
    unawaited(refresh());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      poll ??= Timer.periodic(const Duration(seconds: 2), (_) => refresh());
    } else {
      poll?.cancel();
      poll = null;
      if (measuring) setState(stop);
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    poll?.cancel();
    stop();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final profileNames = names;
    final effective = policy['effective'];
    final forecast = policy['forecast'] as num?;
    final hints = TextStyle(color: p.textMuted, fontSize: 13, height: 1.4);
    final title = TextStyle(
      color: p.text,
      fontSize: 17,
      fontWeight: FontWeight.w700,
    );
    return FractionallySizedBox(
      heightFactor: .9,
      child: SafeArea(
        top: false,
        child: ListView(
          padding: const EdgeInsets.fromLTRB(18, 12, 18, 18),
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(tr('Rendimiento del celular'), style: title),
                ),
                IconButton(
                  tooltip: tr('Cerrar'),
                  onPressed: () => Navigator.pop(context),
                  icon: Icon(Icons.close, color: p.text),
                ),
              ],
            ),
            if (error != null)
              Text(error!, style: TextStyle(color: p.recAmber)),
            if (policy.isEmpty && error == null)
              const LinearProgressIndicator(),
            if (policy.isNotEmpty) ...[
              Text(
                tr('{soc} · {cores} núcleos · {ram} GB', {
                  'soc': policy['soc'],
                  'cores': policy['cores'],
                  'ram': ((policy['ram'] as num) / 1024).toStringAsFixed(1),
                }),
                style: hints,
              ),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 4,
                children: [
                  for (final item in profileNames.entries)
                    ChoiceChip(
                      label: Text(item.value),
                      selected: policy['selected'] == item.key,
                      onSelected: saving
                          ? null
                          : (_) => save(profile: item.key),
                    ),
                ],
              ),
              const SizedBox(height: 10),
              Text(
                tr(
                  '{profile} · Vista previa hasta {preview} FPS · Web hasta {browser} FPS',
                  {
                    'profile': profileNames[effective],
                    'preview': policy['preview'],
                    'browser': policy['browser'],
                  },
                ),
                style: TextStyle(color: p.text, fontWeight: FontWeight.w600),
              ),
              const SizedBox(height: 5),
              Text(switch (effective) {
                'ECO' => tr(
                  'Reduce el trabajo de cámara, pantalla, gráficos y fuentes web. La cámara puede requerir una reapertura al terminar el directo.',
                ),
                'PRO' => tr(
                  'Permite hasta 60 FPS en fuentes web si hay margen térmico.',
                ),
                _ => tr(
                  'Limita la vista previa a 24 FPS y las fuentes web a 30 FPS.',
                ),
              }, style: hints),
              Text(
                tr(
                  'Se conservan los FPS configurados de salida. USB mantiene su propio límite de vista previa.',
                ),
                style: hints,
              ),
              const SizedBox(height: 14),
              Container(
                padding: const EdgeInsets.all(12),
                decoration: BoxDecoration(
                  color: p.bgButton,
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      policy['guard'] == true
                          ? tr('Protección anticipada activa')
                          : tr('Nivel térmico Android {thermal}/6', {
                              'thermal': policy['thermal'],
                            }),
                      style: TextStyle(
                        color: policy['guard'] == true ? p.recAmber : p.text,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    Text(
                      forecast == null
                          ? tr('Pronóstico térmico no disponible')
                          : tr(
                              'Pronóstico a 10 s · {forecast} del umbral severo',
                              {'forecast': forecast.toStringAsFixed(2)},
                            ),
                      style: hints,
                    ),
                  ],
                ),
              ),
            ],
            const SizedBox(height: 12),
            Text(
              tr('Resolución de vista previa (solo pantalla)'),
              style: TextStyle(color: p.text, fontWeight: FontWeight.w600),
            ),
            const SizedBox(height: 4),
            Text(
              tr(
                'Reduce RAM gráfica y carga de GPU sin bajar la calidad de emisión ni grabación.',
              ),
              style: hints,
            ),
            const SizedBox(height: 8),
            SegmentedButton<int>(
              key: const ValueKey('perf-preview-resolution'),
              segments: [
                ButtonSegment(value: 1920, label: Text(tr('1080p'))),
                ButtonSegment(value: 1280, label: Text(tr('720p · Ahorro'))),
                ButtonSegment(value: 960, label: Text(tr('540p · Eco'))),
              ],
              selected: {previewMaxEdge},
              onSelectionChanged: (s) {
                final next = normalizePreviewMaxEdge(s.first);
                setState(() => previewMaxEdge = next);
                widget.onPreviewMaxEdgeChanged?.call(next);
              },
            ),
            const SizedBox(height: 6),
            SwitchListTile.adaptive(
              contentPadding: EdgeInsets.zero,
              value: oneHand,
              title: Text(tr('Modo de una mano'), style: TextStyle(color: p.text)),
              subtitle: Text(
                tr(
                  'Accesos inferiores y controles de emisión al alcance del pulgar en vertical.',
                ),
                style: hints,
              ),
              onChanged: saving ? null : (value) => save(layout: value),
            ),
            Divider(color: p.border),
            Text(tr('Fuentes y filtros'), style: title),
            Text(
              tr(
                'Tiempo medio de actualización y dibujo por cuadro en OBS local. Las mediciones pueden solaparse. No indican el porcentaje de GPU.',
              ),
              style: hints,
            ),
            const SizedBox(height: 10),
            FilledButton.icon(
              onPressed: toggle,
              icon: Icon(measuring ? Icons.stop : Icons.speed),
              label: Text(
                measuring
                    ? tr('Detener medición')
                    : tr('Medir durante 20 segundos'),
              ),
            ),
            if (measuring && rows.isEmpty)
              Text(tr('Esperando muestras de las fuentes…'), style: hints),
            for (final r in rows)
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(
                  [
                    if ((r['parent'] ?? '') != '') r['parent'],
                    r['name'],
                  ].join(' › '),
                  style: TextStyle(color: p.text),
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                ),
                subtitle: Text(
                  tr('Actualización {tick} · Dibujo {render} ms', {
                    'tick': (r['tickMs'] as num).toStringAsFixed(2),
                    'render': (r['renderMs'] as num).toStringAsFixed(2),
                  }),
                  style: hints,
                ),
                trailing: Text(
                  '${cost(r).toStringAsFixed(2)} ms',
                  style: TextStyle(
                    color: p.primaryLight,
                    fontWeight: FontWeight.bold,
                  ),
                ),
              ),
            Divider(color: p.border),
            Text(tr('Diagnóstico y registro de errores (Logs)'), style: title),
            const SizedBox(height: 4),
            Text(
              tr(
                'Incluye errores, cámaras, consumo, RAM, térmica y logcat sin claves privadas.',
              ),
              style: hints,
            ),
            const SizedBox(height: 10),
            FilledButton.tonalIcon(
              key: const ValueKey('perf-share-diag-log-btn'),
              onPressed: sharingLog
                  ? null
                  : () async {
                      setState(() {
                        sharingLog = true;
                        diagStatus = null;
                      });
                      final res = await widget.bridge.shareDiagnosticLog();
                      if (!mounted) return;
                      setState(() {
                        sharingLog = false;
                        diagStatus = res.message;
                      });
                    },
              icon: Icon(
                sharingLog ? Icons.hourglass_top_rounded : Icons.share_rounded,
              ),
              label: Text(
                sharingLog
                    ? tr('Generando log...')
                    : tr('Compartir log de diagnóstico'),
              ),
            ),
            if (diagStatus != null) ...[
              const SizedBox(height: 6),
              Text(diagStatus!, style: hints),
            ],
          ],
        ),
      ),
    );
  }
}
