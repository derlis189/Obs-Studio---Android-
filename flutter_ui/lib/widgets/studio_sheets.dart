// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import '../services/obs_bridge.dart';
import '../services/stream_platforms.dart';
import '../theme/obs_theme.dart';

typedef SnackCallback = void Function(String msg, {bool isError});

Widget keyboardSafeSheetFrame(
  BuildContext ctx, {
  required double maxFraction,
  required Widget child,
}) {
  final mq = MediaQuery.of(ctx);
  final kb = mq.viewInsets.bottom;
  final double maxH = (mq.size.height - kb - mq.viewPadding.top - 12).clamp(
    80.0,
    mq.size.height * maxFraction,
  );
  return Padding(
    padding: EdgeInsets.only(bottom: kb),
    child: SafeArea(
      top: false,
      child: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: maxH),
        child: child,
      ),
    ),
  );
}

void _disposeAfterRoute(Iterable<ChangeNotifier> list) {
  final copy = list.toList(growable: false);
  Future<void>.delayed(const Duration(milliseconds: 600), () {
    for (final c in copy) {
      c.dispose();
    }
  });
}

// ============================================================================
// 1. MULTISTREAMING + PRINCIPAL + VERTICAL 9:16 GO-LIVE SHEET
// ============================================================================
Future<void> showMultistreamGoLiveSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsStudioState studioState,
  required Future<void> Function() onStateChanged,
  required SnackCallback onSnack,
}) async {
  var cfg = await bridge.getSettings();
  var ms = await bridge.getMultistream();
  if (!context.mounted) return;

  bool checkMain = studioState.streaming || cfg.server.isNotEmpty;
  final Map<String, bool> checkTargets = {
    for (final t in ms.targets) t.id: t.active || t.server.isNotEmpty,
  };
  bool checkVertical = ms.vertical.active;
  bool busy = false;

  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) {
      return StatefulBuilder(
        builder: (ctx, setSheet) {
          Future<void> reload() async {
            cfg = await bridge.getSettings();
            ms = await bridge.getMultistream();
            for (final t in ms.targets) {
              checkTargets.putIfAbsent(
                t.id,
                () => t.active || t.server.isNotEmpty,
              );
            }
            if (ctx.mounted) setSheet(() {});
          }

          final bool anyLive =
              studioState.streaming ||
              ms.targets.any((t) => t.active) ||
              ms.vertical.active;

          return keyboardSafeSheetFrame(
            ctx,
            maxFraction: 0.88,
            child: SingleChildScrollView(
              padding: const EdgeInsets.fromLTRB(14, 12, 14, 14),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Icon(
                        Icons.sensors_rounded,
                        color: palette.liveRed,
                        size: 20,
                      ),
                      const SizedBox(width: 8),
                      Text(
                        'Transmitir / Multistreaming',
                        style: TextStyle(
                          fontSize: 15.5,
                          fontWeight: FontWeight.w800,
                          color: palette.text,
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
                        onPressed: busy
                            ? null
                            : () async {
                                await _showEditTargetDialog(
                                  context: ctx,
                                  bridge: bridge,
                                  palette: palette,
                                  existing: null,
                                );
                                await reload();
                              },
                        icon: const Icon(Icons.add_rounded, size: 15),
                        label: const Text(
                          'Destino',
                          style: TextStyle(fontSize: 11.5),
                        ),
                      ),
                      IconButton(
                        visualDensity: VisualDensity.compact,
                        onPressed: () => Navigator.pop(ctx),
                        icon: Icon(
                          Icons.close_rounded,
                          color: palette.textMuted,
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Text(
                    'Seleccioná una o varias plataformas para transmitir en simultáneo (sincronizado con Escritorio):',
                    style: TextStyle(fontSize: 11.5, color: palette.textMuted),
                  ),
                  const SizedBox(height: 10),

                  // --- PRINCIPAL (service.json) ---
                  _destinationCard(
                    palette: palette,
                    checked: checkMain,
                    active: studioState.streaming,
                    reconnecting: studioState.reconnecting,
                    title: 'Principal · ${_friendlyPlatform(cfg.platform)}',
                    subtitle: cfg.server.isNotEmpty
                        ? '${cfg.server} · ${cfg.vBitrate} kbps'
                        : 'Sin servidor configurado (toca editar)',
                    badge: '16:9',
                    onCheck: (v) => setSheet(() => checkMain = v),
                    onEdit: () async {
                      await _showEditMainStreamDialog(
                        context: ctx,
                        bridge: bridge,
                        palette: palette,
                        cfg: cfg,
                      );
                      await reload();
                    },
                    onToggleSingle: busy
                        ? null
                        : () async {
                            setSheet(() => busy = true);
                            final res = await bridge.executeAction(
                              studioState.streaming
                                  ? {'action': 'stop_stream'}
                                  : {
                                      'action': 'start_stream',
                                      'platform': cfg.platform,
                                      'server': cfg.server,
                                      'key': cfg.key,
                                    },
                            );
                            await onStateChanged();
                            await reload();
                            setSheet(() => busy = false);
                            if (!res.ok && res.error.isNotEmpty) {
                              onSnack(res.error, isError: true);
                            }
                          },
                  ),

                  // --- EXTRA MULTISTREAM TARGETS (android-multistream.json) ---
                  for (final target in ms.targets)
                    _destinationCard(
                      palette: palette,
                      checked: checkTargets[target.id] ?? false,
                      active: target.active,
                      reconnecting: target.reconnecting,
                      title: target.name,
                      subtitle: '${target.server} · ${target.bitrate} kbps',
                      badge: target.vertical ? '9:16' : '16:9',
                      onCheck: (v) =>
                          setSheet(() => checkTargets[target.id] = v),
                      onEdit: () async {
                        await _showEditTargetDialog(
                          context: ctx,
                          bridge: bridge,
                          palette: palette,
                          existing: target,
                        );
                        await reload();
                      },
                      onToggleSingle: busy
                          ? null
                          : () async {
                              setSheet(() => busy = true);
                              final res = await bridge.multistreamAction({
                                'action': target.active
                                    ? 'stop_target'
                                    : 'start_target',
                                'id': target.id,
                              });
                              await onStateChanged();
                              await reload();
                              setSheet(() => busy = false);
                              if (!res.ok && res.error.isNotEmpty) {
                                onSnack(res.error, isError: true);
                              }
                            },
                    ),

                  // --- VERTICAL 9:16 ---
                  _destinationCard(
                    palette: palette,
                    checked: checkVertical,
                    active: ms.vertical.active,
                    reconnecting: ms.vertical.reconnecting,
                    title: 'Salida Vertical (Reels / TikTok / Shorts)',
                    subtitle: ms.vertical.configured
                        ? '${ms.vertical.server} · ${ms.vertical.bitrate} kbps'
                        : 'No configurada (toca editar para configurar)',
                    badge: '9:16',
                    onCheck: (v) => setSheet(() => checkVertical = v),
                    onEdit: () async {
                      await _showEditVerticalDialog(
                        context: ctx,
                        bridge: bridge,
                        palette: palette,
                        vert: ms.vertical,
                      );
                      await reload();
                    },
                    onToggleSingle: busy
                        ? null
                        : () async {
                            setSheet(() => busy = true);
                            final res = await bridge.multistreamAction({
                              'action': ms.vertical.active
                                  ? 'stop_vertical'
                                  : 'start_vertical',
                            });
                            await onStateChanged();
                            await reload();
                            setSheet(() => busy = false);
                            if (!res.ok && res.error.isNotEmpty) {
                              onSnack(res.error, isError: true);
                            }
                          },
                  ),

                  const SizedBox(height: 12),
                  Row(
                    children: [
                      if (anyLive) ...[
                        Expanded(
                          child: OutlinedButton.icon(
                            style: OutlinedButton.styleFrom(
                              foregroundColor: palette.liveRed,
                              side: BorderSide(color: palette.liveRed),
                            ),
                            onPressed: busy
                                ? null
                                : () async {
                                    setSheet(() => busy = true);
                                    await bridge.multistreamAction({
                                      'action': 'stop_all',
                                    });
                                    await onStateChanged();
                                    if (ctx.mounted) Navigator.pop(ctx);
                                    onSnack(
                                      'Todas las transmisiones detenidas',
                                    );
                                  },
                            icon: const Icon(
                              Icons.stop_circle_rounded,
                              size: 17,
                            ),
                            label: const Text(
                              'Detener todo',
                              style: TextStyle(fontSize: 12),
                            ),
                          ),
                        ),
                        const SizedBox(width: 8),
                      ],
                      Expanded(
                        flex: 2,
                        child: FilledButton.icon(
                          style: FilledButton.styleFrom(
                            backgroundColor: palette.liveRed,
                            foregroundColor: Colors.white,
                          ),
                          onPressed: busy
                              ? null
                              : () async {
                                  setSheet(() => busy = true);
                                  final List<String> errors = [];
                                  int started = 0;

                                  if (checkMain && !studioState.streaming) {
                                    final r = await bridge.executeAction({
                                      'action': 'start_stream',
                                      'platform': cfg.platform,
                                      'server': cfg.server,
                                      'key': cfg.key,
                                    });
                                    if (r.ok) {
                                      started++;
                                    } else {
                                      errors.add('Principal: ${r.error}');
                                    }
                                  }
                                  for (final t in ms.targets) {
                                    if ((checkTargets[t.id] ?? false) &&
                                        !t.active) {
                                      final r = await bridge.multistreamAction({
                                        'action': 'start_target',
                                        'id': t.id,
                                      });
                                      if (r.ok) {
                                        started++;
                                      } else {
                                        errors.add('${t.name}: ${r.error}');
                                      }
                                    }
                                  }
                                  if (checkVertical && !ms.vertical.active) {
                                    final r = await bridge.multistreamAction({
                                      'action': 'start_vertical',
                                    });
                                    if (r.ok) {
                                      started++;
                                    } else {
                                      errors.add('Vertical: ${r.error}');
                                    }
                                  }

                                  await onStateChanged();
                                  setSheet(() => busy = false);
                                  if (errors.isNotEmpty) {
                                    onSnack(errors.join(' · '), isError: true);
                                  } else if (started > 0) {
                                    if (ctx.mounted) Navigator.pop(ctx);
                                    onSnack(
                                      'Transmitiendo en $started destino(s)',
                                    );
                                  } else {
                                    onSnack(
                                      'Selecciona al menos un destino inactivo',
                                    );
                                  }
                                },
                          icon: busy
                              ? const SizedBox(
                                  width: 15,
                                  height: 15,
                                  child: CircularProgressIndicator(
                                    strokeWidth: 2,
                                    color: Colors.white,
                                  ),
                                )
                              : const Icon(Icons.sensors_rounded, size: 17),
                          label: Text(
                            busy ? 'Conectando...' : 'INICIAR SELECCIONADOS',
                            style: const TextStyle(
                              fontSize: 12,
                              fontWeight: FontWeight.w800,
                            ),
                          ),
                        ),
                      ),
                    ],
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

String _friendlyPlatform(String id) {
  for (final p in kStreamPlatforms) {
    if (p.id == id) return p.label;
  }
  return 'RTMP';
}

Widget _destinationCard({
  required ObsThemePalette palette,
  required bool checked,
  required bool active,
  required bool reconnecting,
  required String title,
  required String subtitle,
  required String badge,
  required ValueChanged<bool> onCheck,
  required VoidCallback onEdit,
  required VoidCallback? onToggleSingle,
}) {
  return Container(
    margin: const EdgeInsets.only(bottom: 7),
    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 7),
    decoration: BoxDecoration(
      color: palette.bgButton,
      borderRadius: BorderRadius.circular(5),
      border: Border.all(
        color: active ? palette.liveRed : palette.borderStrong,
        width: active ? 1.5 : 1,
      ),
    ),
    child: Row(
      children: [
        Checkbox(
          value: checked,
          visualDensity: VisualDensity.compact,
          onChanged: (v) => onCheck(v ?? false),
        ),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Flexible(
                    child: Text(
                      title,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w700,
                        color: palette.text,
                      ),
                    ),
                  ),
                  const SizedBox(width: 6),
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 5,
                      vertical: 1,
                    ),
                    decoration: BoxDecoration(
                      color: palette.bgWindow,
                      borderRadius: BorderRadius.circular(3),
                      border: Border.all(color: palette.borderStrong),
                    ),
                    child: Text(
                      badge,
                      style: TextStyle(fontSize: 9.5, color: palette.textMuted),
                    ),
                  ),
                  if (active) ...[
                    const SizedBox(width: 5),
                    Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 5,
                        vertical: 1,
                      ),
                      decoration: BoxDecoration(
                        color: palette.liveRed,
                        borderRadius: BorderRadius.circular(3),
                      ),
                      child: Text(
                        reconnecting ? 'RECON...' : 'EN VIVO',
                        style: const TextStyle(
                          fontSize: 9.5,
                          fontWeight: FontWeight.w800,
                          color: Colors.white,
                        ),
                      ),
                    ),
                  ],
                ],
              ),
              const SizedBox(height: 2),
              Text(
                subtitle,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 11, color: palette.textMuted),
              ),
            ],
          ),
        ),
        IconButton(
          visualDensity: VisualDensity.compact,
          tooltip: 'Editar',
          onPressed: onEdit,
          icon: Icon(Icons.edit_rounded, size: 17, color: palette.textMuted),
        ),
        IconButton(
          visualDensity: VisualDensity.compact,
          tooltip: active ? 'Detener' : 'Iniciar solo este',
          onPressed: onToggleSingle,
          icon: Icon(
            active ? Icons.stop_circle_rounded : Icons.play_arrow_rounded,
            size: 21,
            color: active ? palette.liveRed : const Color(0xFF37D247),
          ),
        ),
      ],
    ),
  );
}

Future<void> _showEditMainStreamDialog({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsDirectSettings cfg,
}) async {
  String plat = cfg.platform;
  final srvCtrl = TextEditingController(text: cfg.server);
  final keyCtrl = TextEditingController(text: cfg.key);
  bool obscure = true;

  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setD) => AlertDialog(
        scrollable: true,
        insetPadding: const EdgeInsets.symmetric(horizontal: 20, vertical: 12),
        title: const Text(
          'Emisión principal',
          style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
        ),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Wrap(
              spacing: 5,
              runSpacing: 5,
              children: [
                for (final p in kStreamPlatforms)
                  ChoiceChip(
                    visualDensity: VisualDensity.compact,
                    label: Text(p.label, style: const TextStyle(fontSize: 11)),
                    selected: plat == p.id,
                    onSelected: (_) => setD(() {
                      plat = p.id;
                      srvCtrl.text = p.defaultServer;
                    }),
                  ),
              ],
            ),
            const SizedBox(height: 10),
            TextField(
              controller: srvCtrl,
              decoration: const InputDecoration(
                labelText: 'Servidor RTMP / RTMPS / SRT',
              ),
            ),
            const SizedBox(height: 8),
            TextField(
              controller: keyCtrl,
              obscureText: obscure,
              decoration: InputDecoration(
                labelText: 'Clave de emisión',
                suffixIcon: IconButton(
                  icon: Icon(
                    obscure
                        ? Icons.visibility_rounded
                        : Icons.visibility_off_rounded,
                    size: 18,
                  ),
                  onPressed: () => setD(() => obscure = !obscure),
                ),
              ),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            onPressed: () async {
              cfg.platform = plat;
              cfg.server = srvCtrl.text.trim();
              cfg.key = keyCtrl.text.trim();
              await bridge.saveSettings(cfg);
              if (ctx.mounted) Navigator.pop(ctx);
            },
            child: const Text('Guardar'),
          ),
        ],
      ),
    ),
  );
  _disposeAfterRoute([srvCtrl, keyCtrl]);
}

Future<void> _showEditTargetDialog({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsMultistreamTarget? existing,
}) async {
  final nameCtrl = TextEditingController(text: existing?.name ?? 'YouTube');
  final srvCtrl = TextEditingController(
    text: existing?.server ?? 'rtmps://a.rtmp.youtube.com/live2',
  );
  final keyCtrl = TextEditingController(text: existing?.key ?? '');
  double bitrate = (existing?.bitrate ?? 4000).toDouble().clamp(500, 15000);
  bool vertical = existing?.vertical ?? false;
  bool obscure = true;

  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setD) => AlertDialog(
        scrollable: true,
        insetPadding: const EdgeInsets.symmetric(horizontal: 20, vertical: 12),
        title: Text(
          existing == null ? 'Agregar destino Multistream' : 'Editar destino',
          style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
        ),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Wrap(
              spacing: 5,
              runSpacing: 5,
              children: [
                for (final p in kStreamPlatforms.where((e) => e.id != 'srt'))
                  ActionChip(
                    visualDensity: VisualDensity.compact,
                    label: Text(p.label, style: const TextStyle(fontSize: 11)),
                    onPressed: () => setD(() {
                      nameCtrl.text = p.label;
                      srvCtrl.text = p.defaultServer;
                    }),
                  ),
              ],
            ),
            const SizedBox(height: 10),
            TextField(
              controller: nameCtrl,
              decoration: const InputDecoration(
                labelText: 'Nombre (ej. YouTube, Kick)',
              ),
            ),
            const SizedBox(height: 8),
            TextField(
              controller: srvCtrl,
              decoration: const InputDecoration(
                labelText: 'Servidor RTMP / RTMPS',
              ),
            ),
            const SizedBox(height: 8),
            TextField(
              controller: keyCtrl,
              obscureText: obscure,
              decoration: InputDecoration(
                labelText: 'Clave de emisión',
                suffixIcon: IconButton(
                  icon: Icon(
                    obscure
                        ? Icons.visibility_rounded
                        : Icons.visibility_off_rounded,
                    size: 18,
                  ),
                  onPressed: () => setD(() => obscure = !obscure),
                ),
              ),
            ),
            const SizedBox(height: 8),
            Text(
              'Bitrate: ${bitrate.round()} kbps',
              style: TextStyle(fontSize: 12, color: palette.text),
            ),
            Slider(
              value: bitrate,
              min: 1000,
              max: 12000,
              divisions: 22,
              onChanged: (v) => setD(() => bitrate = v),
            ),
            SwitchListTile(
              dense: true,
              contentPadding: EdgeInsets.zero,
              title: const Text(
                'Formato Vertical 9:16',
                style: TextStyle(fontSize: 12.5),
              ),
              value: vertical,
              onChanged: (v) => setD(() => vertical = v),
            ),
          ],
        ),
        actions: [
          if (existing != null)
            TextButton(
              onPressed: () async {
                await bridge.multistreamAction({
                  'action': 'delete_target',
                  'id': existing.id,
                });
                if (ctx.mounted) Navigator.pop(ctx);
              },
              child: Text('Eliminar', style: TextStyle(color: palette.liveRed)),
            ),
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            onPressed: () async {
              await bridge.multistreamAction({
                'action': 'save_target',
                if (existing != null) 'id': existing.id,
                'name': nameCtrl.text.trim().isEmpty
                    ? 'Destino'
                    : nameCtrl.text.trim(),
                'server': srvCtrl.text.trim(),
                'key': keyCtrl.text.trim(),
                'bitrate': bitrate.round(),
                'vertical': vertical,
              });
              if (ctx.mounted) Navigator.pop(ctx);
            },
            child: const Text('Guardar'),
          ),
        ],
      ),
    ),
  );
  _disposeAfterRoute([nameCtrl, srvCtrl, keyCtrl]);
}

Future<void> _showEditVerticalDialog({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsVerticalStreamState vert,
}) async {
  final srvCtrl = TextEditingController(text: vert.server);
  final keyCtrl = TextEditingController(text: vert.key);
  double bitrate = vert.bitrate.toDouble().clamp(1000, 10000);
  int res = vert.res;
  bool obscure = true;
  String scene = vert.scene;
  final sceneChoices = <String>{'', ...vert.sceneChoices, vert.scene};
  String? error;

  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setD) => AlertDialog(
        scrollable: true,
        insetPadding: const EdgeInsets.symmetric(horizontal: 20, vertical: 12),
        title: const Text(
          'Salida Vertical 9:16',
          style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
        ),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextField(
              controller: srvCtrl,
              decoration: const InputDecoration(
                labelText: 'Servidor RTMP / RTMPS',
              ),
            ),
            const SizedBox(height: 8),
            TextField(
              controller: keyCtrl,
              obscureText: obscure,
              decoration: InputDecoration(
                labelText: 'Clave de emisión',
                suffixIcon: IconButton(
                  icon: Icon(
                    obscure
                        ? Icons.visibility_rounded
                        : Icons.visibility_off_rounded,
                    size: 18,
                  ),
                  onPressed: () => setD(() => obscure = !obscure),
                ),
              ),
            ),
            const SizedBox(height: 10),
            DropdownButtonFormField<String>(
              initialValue: scene,
              isExpanded: true,
              decoration: const InputDecoration(
                labelText: 'Escena de la salida vertical',
              ),
              items: [
                for (final name in sceneChoices)
                  DropdownMenuItem(
                    value: name,
                    child: Text(
                      name.isEmpty ? 'Seguir Programa' : name,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
              ],
              onChanged: (name) => setD(() => scene = name ?? ''),
            ),
            if (error != null)
              Text(error!, style: TextStyle(color: palette.liveRed)),
            const SizedBox(height: 10),
            SegmentedButton<int>(
              segments: const [
                ButtonSegment(value: 0, label: Text('720x1280')),
                ButtonSegment(value: 1, label: Text('1080x1920')),
              ],
              selected: {res == 1 ? 1 : 0},
              onSelectionChanged: (s) => setD(() => res = s.first),
            ),
            const SizedBox(height: 8),
            Text(
              'Bitrate: ${bitrate.round()} kbps',
              style: TextStyle(fontSize: 12, color: palette.text),
            ),
            Slider(
              value: bitrate,
              min: 1000,
              max: 10000,
              divisions: 18,
              onChanged: (v) => setD(() => bitrate = v),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            onPressed: () async {
              final result = await bridge.multistreamAction({
                'action': 'save_vertical',
                'server': srvCtrl.text.trim(),
                'key': keyCtrl.text.trim(),
                'bitrate': bitrate.round(),
                'res': res,
                if (scene != vert.scene) 'scene': scene,
              });
              if (!ctx.mounted) return;
              if (result.ok) {
                Navigator.pop(ctx);
              } else {
                setD(
                  () => error = result.error.isEmpty
                      ? 'No se pudo guardar la salida vertical.'
                      : result.error,
                );
              }
            },
            child: const Text('Guardar'),
          ),
        ],
      ),
    ),
  );
  _disposeAfterRoute([srvCtrl, keyCtrl]);
}

// ============================================================================
// 2. ADD SOURCE CATALOG SHEET
// ============================================================================
Future<String?> showAddSourceSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
}) async {
  final catalog = await bridge.getCatalog();
  if (!context.mounted) return null;

  String filterText = '';
  String? createdName;

  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) {
      return StatefulBuilder(
        builder: (ctx, setSheet) {
          final filtered = catalog.sources.where((s) {
            if (filterText.isEmpty) return true;
            final q = filterText.toLowerCase();
            return s.name.toLowerCase().contains(q) ||
                s.id.toLowerCase().contains(q);
          }).toList();

          Widget buildSourceTile(ObsTypeEntry item) {
            return InkWell(
              borderRadius: BorderRadius.circular(4),
              onTap: () async {
                final res = await bridge.sceneSourceAction({
                  'action': 'add_source',
                  'typeId': item.id,
                  'name': item.name,
                });
                if (res['ok'] == true && res['name'] is String) {
                  createdName = res['name'] as String;
                  if (ctx.mounted) Navigator.pop(ctx);
                }
              },
              child: Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 10,
                  vertical: 10,
                ),
                decoration: BoxDecoration(
                  color: palette.bgButton,
                  borderRadius: BorderRadius.circular(4),
                  border: Border.all(color: palette.borderStrong),
                ),
                child: Row(
                  children: [
                    Icon(
                      item.video
                          ? (item.audio
                                ? Icons.videocam_rounded
                                : Icons.image_rounded)
                          : Icons.mic_rounded,
                      size: 18,
                      color: palette.primaryLight,
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Text(
                        item.name,
                        style: TextStyle(
                          fontSize: 13,
                          fontWeight: FontWeight.w600,
                          color: palette.text,
                        ),
                      ),
                    ),
                    Icon(Icons.add_rounded, size: 18, color: palette.textMuted),
                  ],
                ),
              ),
            );
          }

          final header = Row(
            children: [
              Icon(
                Icons.add_box_rounded,
                color: palette.primaryLight,
                size: 20,
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  'Agregar fuente a la escena',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.w800,
                    color: palette.text,
                  ),
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                onPressed: () => Navigator.pop(ctx),
                icon: Icon(Icons.close_rounded, color: palette.textMuted),
              ),
            ],
          );

          final searchField = TextField(
            decoration: const InputDecoration(
              hintText: 'Buscar fuente (Cámara, Imagen, Video, Navegador...)',
              prefixIcon: Icon(Icons.search_rounded, size: 18),
            ),
            onChanged: (v) => setSheet(() => filterText = v),
          );

          return keyboardSafeSheetFrame(
            ctx,
            maxFraction: 0.78,
            child: Padding(
              padding: const EdgeInsets.fromLTRB(14, 10, 14, 10),
              child: LayoutBuilder(
                builder: (_, box) {
                  if (box.maxHeight < 210) {
                    return CustomScrollView(
                      slivers: [
                        SliverToBoxAdapter(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              header,
                              const SizedBox(height: 6),
                              searchField,
                              const SizedBox(height: 8),
                            ],
                          ),
                        ),
                        SliverList.separated(
                          itemCount: filtered.length,
                          separatorBuilder: (_, _) => const SizedBox(height: 4),
                          itemBuilder: (_, i) => buildSourceTile(filtered[i]),
                        ),
                      ],
                    );
                  }
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      header,
                      const SizedBox(height: 8),
                      searchField,
                      const SizedBox(height: 8),
                      Expanded(
                        child: ListView.separated(
                          itemCount: filtered.length,
                          separatorBuilder: (_, _) => const SizedBox(height: 4),
                          itemBuilder: (_, i) => buildSourceTile(filtered[i]),
                        ),
                      ),
                    ],
                  );
                },
              ),
            ),
          );
        },
      );
    },
  );
  return createdName;
}

// ============================================================================
// 3. DYNAMIC obs_properties_t EDITOR (WORKS FOR ANY SOURCE OR FILTER!)
// ============================================================================
Future<void> showDynamicPropertiesSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required String sourceName,
  String filterName = '',
}) async {
  var props = await bridge.getProperties(sourceName, filterName: filterName);
  if (!context.mounted) return;

  final Map<String, TextEditingController> textCtrls = {};
  final Map<String, dynamic> localVals = {};

  void syncControllers(List<Map<String, dynamic>> list) {
    for (final p in list) {
      final name = p['name'] as String? ?? '';
      final type = p['type'] as String? ?? '';
      localVals[name] = p['value'];
      if (type == 'text' || type == 'path') {
        final s = '${p['value'] ?? ''}';
        if (textCtrls.containsKey(name)) {
          if (textCtrls[name]!.text != s) textCtrls[name]!.text = s;
        } else {
          textCtrls[name] = TextEditingController(text: s);
        }
      }
    }
  }

  syncControllers(props);

  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) {
      return StatefulBuilder(
        builder: (ctx, setSheet) {
          Future<void> pushPatch(Map<String, dynamic> patch) async {
            final updated = await bridge.updateProperties(
              sourceName,
              patch,
              filterName: filterName,
            );
            if (updated != null && ctx.mounted) {
              props = updated;
              syncControllers(props);
              setSheet(() {});
            }
          }

          Widget buildPropRow(int i) {
            final p = props[i];
            final name = p['name'] as String? ?? '';
            final label = p['label'] as String? ?? name;
            final type = p['type'] as String? ?? '';
            final enabled = (p['enabled'] as bool?) ?? true;

            if (type == 'info') {
              final message = '${p['value'] ?? label}';
              final isError =
                  message.toLowerCase().contains('no se pudo') ||
                  message.toLowerCase().contains('no exporta') ||
                  message.toLowerCase().contains('no se reconoce');
              return Container(
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: palette.bgButton,
                  borderRadius: BorderRadius.circular(6),
                  border: Border.all(color: palette.borderStrong),
                ),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Icon(
                      isError
                          ? Icons.error_outline_rounded
                          : Icons.info_outline_rounded,
                      size: 17,
                      color: isError ? palette.liveRed : palette.primaryLight,
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        message,
                        style: TextStyle(
                          fontSize: 11.5,
                          color: isError ? palette.liveRed : palette.textMuted,
                        ),
                      ),
                    ),
                  ],
                ),
              );
            }

            if (type == 'bool') {
              final v = (localVals[name] as bool?) ?? false;
              return SwitchListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                title: Text(
                  label,
                  style: TextStyle(fontSize: 13, color: palette.text),
                ),
                value: v,
                onChanged: enabled
                    ? (nv) {
                        setSheet(() => localVals[name] = nv);
                        pushPatch({name: nv});
                      }
                    : null,
              );
            }

            if (type == 'int' || type == 'float') {
              final isInt = type == 'int';
              final min = (p['min'] as num?)?.toDouble() ?? 0.0;
              final max = (p['max'] as num?)?.toDouble() ?? 100.0;
              final suffix = (p['suffix'] as String?) ?? '';
              final cur = ((localVals[name] as num?)?.toDouble() ?? min).clamp(
                min,
                max,
              );
              final displayVal = isInt
                  ? '${cur.round()}$suffix'
                  : '${cur.toStringAsFixed(2)}$suffix';
              return Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Expanded(
                        child: Text(
                          label,
                          style: TextStyle(fontSize: 12.5, color: palette.text),
                        ),
                      ),
                      Text(
                        displayVal,
                        style: TextStyle(
                          fontSize: 12,
                          fontWeight: FontWeight.w700,
                          color: palette.primaryLight,
                        ),
                      ),
                    ],
                  ),
                  if (max > min)
                    Slider(
                      value: cur,
                      min: min,
                      max: max,
                      onChanged: enabled
                          ? (nv) => setSheet(
                              () => localVals[name] = isInt ? nv.round() : nv,
                            )
                          : null,
                      onChangeEnd: enabled
                          ? (nv) => pushPatch({name: isInt ? nv.round() : nv})
                          : null,
                    ),
                ],
              );
            }

            if (type == 'text') {
              final ctrl = textCtrls[name] ?? TextEditingController();
              final isPass = (p['password'] as bool?) ?? false;
              final isMulti = (p['multiline'] as bool?) ?? false;
              return TextField(
                controller: ctrl,
                enabled: enabled,
                obscureText: isPass,
                maxLines: isMulti ? 3 : 1,
                decoration: InputDecoration(labelText: label),
                onSubmitted: (v) => pushPatch({name: v}),
                onTapOutside: (_) => pushPatch({name: ctrl.text}),
              );
            }

            if (type == 'path') {
              final ctrl = textCtrls[name] ?? TextEditingController();
              const vtuberExtensions = <String, List<String>>{
                'plugin_path': ['so'],
                'live2d_file': ['zip'],
                'vrm_file': ['vrm', 'glb'],
                'vrma_file': ['vrma', 'glb'],
                'inochi_file': ['inp', 'inx'],
                'veadomini_file': ['veadomini', 'zip'],
                'png_idle': ['png', 'webp', 'gif'],
                'png_talk': ['png', 'webp', 'gif'],
                'png_blink': ['png', 'webp', 'gif'],
                'png_blink_talk': ['png', 'webp', 'gif'],
              };
              final extensions = vtuberExtensions[name] ?? const <String>[];
              return Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    label,
                    style: TextStyle(fontSize: 12, color: palette.textMuted),
                  ),
                  if (name == 'plugin_path')
                    const Padding(
                      padding: EdgeInsets.only(top: 3),
                      child: Text(
                        'Usa un VST2 compilado para Android ARM64 (.so). Los plugins VST3 y DLL de escritorio no se pueden cargar en Android.',
                        style: TextStyle(
                          fontSize: 10.5,
                          color: Color(0xFF94A3B8),
                        ),
                      ),
                    ),
                  if (name == 'live2d_file')
                    const Padding(
                      padding: EdgeInsets.only(top: 3),
                      child: Text(
                        'Elige el ZIP completo del modelo para conservar texturas y archivos relacionados.',
                        style: TextStyle(
                          fontSize: 10.5,
                          color: Color(0xFF94A3B8),
                        ),
                      ),
                    ),
                  const SizedBox(height: 4),
                  Row(
                    children: [
                      Expanded(
                        child: TextField(
                          controller: ctrl,
                          enabled: enabled,
                          style: const TextStyle(fontSize: 12),
                          onSubmitted: (v) => pushPatch({name: v}),
                        ),
                      ),
                      const SizedBox(width: 6),
                      OutlinedButton.icon(
                        onPressed: enabled
                            ? () async {
                                final picked = await bridge.pickFile(
                                  extensions: extensions,
                                );
                                if (picked != null) {
                                  ctrl.text = picked.path;
                                  await pushPatch({name: picked.path});
                                }
                              }
                            : null,
                        icon: const Icon(Icons.folder_open_rounded, size: 16),
                        label: const Text(
                          'Elegir',
                          style: TextStyle(fontSize: 11.5),
                        ),
                      ),
                    ],
                  ),
                ],
              );
            }

            if (type == 'list') {
              final opts = ((p['options'] as List?) ?? const [])
                  .whereType<Map<String, dynamic>>()
                  .toList();
              final curVal = localVals[name];
              final hasMatch = opts.any((o) => o['value'] == curVal);
              return DropdownButtonFormField<dynamic>(
                initialValue: hasMatch
                    ? curVal
                    : (opts.isNotEmpty ? opts.first['value'] : null),
                isExpanded: true,
                decoration: InputDecoration(labelText: label),
                dropdownColor: palette.bgBase,
                items: opts
                    .map(
                      (o) => DropdownMenuItem<dynamic>(
                        value: o['value'],
                        child: Text(
                          '${o['label'] ?? o['value']}',
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 12.5, color: palette.text),
                        ),
                      ),
                    )
                    .toList(),
                onChanged: enabled
                    ? (nv) {
                        if (nv == null) return;
                        setSheet(() => localVals[name] = nv);
                        pushPatch({name: nv});
                      }
                    : null,
              );
            }

            if (type == 'color') {
              final int curAbgr =
                  (localVals[name] as num?)?.toInt() ?? 0xFFFFFFFF;
              const swatches = <int>[
                0xFFFFFFFF,
                0xFF000000,
                0xFF00FF00,
                0xFFFF0000,
                0xFF0000FF,
                0xFF00FFFF,
                0xFFFF00FF,
                0xFFFFFF00,
              ];
              return Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    label,
                    style: TextStyle(fontSize: 12.5, color: palette.text),
                  ),
                  const SizedBox(height: 6),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: swatches.map((abgr) {
                      final r = abgr & 0xFF;
                      final g = (abgr >> 8) & 0xFF;
                      final b = (abgr >> 16) & 0xFF;
                      final selected =
                          (curAbgr & 0x00FFFFFF) == (abgr & 0x00FFFFFF);
                      return InkWell(
                        onTap: enabled
                            ? () {
                                setSheet(() => localVals[name] = abgr);
                                pushPatch({name: abgr});
                              }
                            : null,
                        child: Container(
                          width: 28,
                          height: 28,
                          decoration: BoxDecoration(
                            color: Color.fromARGB(255, r, g, b),
                            borderRadius: BorderRadius.circular(4),
                            border: Border.all(
                              color: selected
                                  ? palette.primaryLight
                                  : palette.borderStrong,
                              width: selected ? 2.5 : 1,
                            ),
                          ),
                        ),
                      );
                    }).toList(),
                  ),
                ],
              );
            }

            if (type == 'button') {
              return SizedBox(
                width: double.infinity,
                child: OutlinedButton(
                  onPressed: enabled
                      ? () async {
                          final refreshed = await bridge.clickPropertyButton(
                            sourceName,
                            name,
                            filterName: filterName,
                          );
                          if (refreshed != null && ctx.mounted) {
                            props = refreshed;
                            syncControllers(props);
                            setSheet(() {});
                          }
                        }
                      : null,
                  child: Text(label, style: const TextStyle(fontSize: 12.5)),
                ),
              );
            }

            return Text(
              label,
              style: TextStyle(fontSize: 11.5, color: palette.textMuted),
            );
          }

          final header = Row(
            children: [
              Icon(Icons.tune_rounded, color: palette.primaryLight, size: 19),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  filterName.isEmpty
                      ? 'Propiedades · $sourceName'
                      : 'Filtro · $filterName',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 14.5,
                    fontWeight: FontWeight.w800,
                    color: palette.text,
                  ),
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                onPressed: () => Navigator.pop(ctx),
                icon: Icon(Icons.close_rounded, color: palette.textMuted),
              ),
            ],
          );

          final doneBtn = SizedBox(
            width: double.infinity,
            child: FilledButton(
              onPressed: () async {
                final patch = <String, dynamic>{};
                for (final e in textCtrls.entries) {
                  patch[e.key] = e.value.text;
                }
                if (patch.isNotEmpty) {
                  await bridge.updateProperties(
                    sourceName,
                    patch,
                    filterName: filterName,
                  );
                }
                if (ctx.mounted) Navigator.pop(ctx);
              },
              child: const Text('Listo'),
            ),
          );

          return keyboardSafeSheetFrame(
            ctx,
            maxFraction: 0.82,
            child: Padding(
              padding: const EdgeInsets.fromLTRB(14, 10, 14, 10),
              child: LayoutBuilder(
                builder: (_, box) {
                  if (box.maxHeight < 220) {
                    return CustomScrollView(
                      slivers: [
                        SliverToBoxAdapter(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [header, const Divider(height: 12)],
                          ),
                        ),
                        if (props.isEmpty)
                          SliverToBoxAdapter(
                            child: Padding(
                              padding: const EdgeInsets.symmetric(vertical: 16),
                              child: Center(
                                child: Text(
                                  'Esta fuente/filtro no tiene propiedades editables.',
                                  style: TextStyle(
                                    color: palette.textMuted,
                                    fontSize: 12.5,
                                  ),
                                ),
                              ),
                            ),
                          )
                        else
                          SliverList.separated(
                            itemCount: props.length,
                            separatorBuilder: (_, _) =>
                                const SizedBox(height: 10),
                            itemBuilder: (_, i) => buildPropRow(i),
                          ),
                        SliverToBoxAdapter(
                          child: Padding(
                            padding: const EdgeInsets.only(top: 10),
                            child: doneBtn,
                          ),
                        ),
                      ],
                    );
                  }
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      header,
                      const Divider(height: 14),
                      Expanded(
                        child: props.isEmpty
                            ? Center(
                                child: Text(
                                  'Esta fuente/filtro no tiene propiedades editables.',
                                  style: TextStyle(
                                    color: palette.textMuted,
                                    fontSize: 12.5,
                                  ),
                                ),
                              )
                            : ListView.separated(
                                itemCount: props.length,
                                separatorBuilder: (_, _) =>
                                    const SizedBox(height: 10),
                                itemBuilder: (_, i) => buildPropRow(i),
                              ),
                      ),
                      const SizedBox(height: 8),
                      doneBtn,
                    ],
                  );
                },
              ),
            ),
          );
        },
      );
    },
  );

  _disposeAfterRoute(textCtrls.values);
}

// ============================================================================
// 4. PER-SOURCE FILTERS SHEET
// ============================================================================
Future<void> showSourceFiltersSheet({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required String sourceName,
  bool audioOnly = false,
}) async {
  bool matchesMedia(ObsFilterItem filter) =>
      audioOnly ? filter.audio : filter.video && !filter.audio;

  var filters = (await bridge.getFilters(
    sourceName,
  )).where(matchesMedia).toList();
  final catalog = await bridge.getCatalog();
  final availableFilters = catalog.filters
      .where(
        (filter) => audioOnly ? filter.audio : filter.video && !filter.audio,
      )
      .toList();
  var canPaste = (await bridge.filterAction({
    'action': 'filter_clipboard_status',
  }))['ok'] == true;
  String? feedback;
  if (!context.mounted) return;

  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: palette.bgBase,
    shape: RoundedRectangleBorder(
      borderRadius: const BorderRadius.vertical(top: Radius.circular(8)),
      side: BorderSide(color: palette.borderStrong),
    ),
    builder: (ctx) {
      return StatefulBuilder(
        builder: (ctx, setSheet) {
          Future<void> reload() async {
            filters = (await bridge.getFilters(
              sourceName,
            )).where(matchesMedia).toList();
            if (ctx.mounted) setSheet(() {});
          }

          Future<void> filterCommand(String action, [String? filter]) async {
            final result = await bridge.filterAction({
              'action': action,
              'source': sourceName,
              'filter': ?filter,
            });
            if (!ctx.mounted) return;
            final ok = result['ok'] == true;
            setSheet(() {
              if (ok && action == 'copy_filter') canPaste = true;
              feedback = !ok
                  ? (result['error'] as String? ?? 'No se pudo aplicar el cambio')
                  : action == 'copy_filter'
                  ? 'Filtro copiado'
                  : null;
            });
            if (ok && action != 'copy_filter') await reload();
          }

          return keyboardSafeSheetFrame(
            ctx,
            maxFraction: 0.72,
            child: Padding(
              padding: const EdgeInsets.fromLTRB(14, 12, 14, 12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Icon(
                        Icons.auto_fix_high_rounded,
                        color: palette.primaryLight,
                        size: 19,
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          'Filtros · $sourceName',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.w800,
                            color: palette.text,
                          ),
                        ),
                      ),
                      IconButton(
                        tooltip: 'Pegar filtro',
                        onPressed: canPaste ? () => filterCommand('paste_filter') : null,
                        icon: const Icon(Icons.content_paste_rounded, size: 18),
                      ),
                      OutlinedButton.icon(
                        style: OutlinedButton.styleFrom(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 8,
                            vertical: 4,
                          ),
                          minimumSize: const Size(0, 30),
                        ),
                        onPressed: () async {
                          final picked = await showDialog<ObsTypeEntry>(
                            context: ctx,
                            builder: (dCtx) {
                              final dH = (MediaQuery.sizeOf(dCtx).height * 0.52)
                                  .clamp(140.0, 320.0);
                              return AlertDialog(
                                insetPadding: const EdgeInsets.symmetric(
                                  horizontal: 20,
                                  vertical: 12,
                                ),
                                title: const Text(
                                  'Agregar filtro',
                                  style: TextStyle(fontSize: 15),
                                ),
                                content: SizedBox(
                                  width: 340,
                                  height: dH,
                                  child: ListView.separated(
                                    itemCount: availableFilters.length,
                                    separatorBuilder: (_, _) =>
                                        const SizedBox(height: 4),
                                    itemBuilder: (_, idx) {
                                      final f = availableFilters[idx];
                                      return ListTile(
                                        dense: true,
                                        title: Text(
                                          f.name,
                                          style: TextStyle(
                                            fontSize: 13,
                                            color: palette.text,
                                          ),
                                        ),
                                        onTap: () => Navigator.pop(dCtx, f),
                                      );
                                    },
                                  ),
                                ),
                              );
                            },
                          );
                          if (picked != null) {
                            await bridge.filterAction({
                              'action': 'add_filter',
                              'source': sourceName,
                              'typeId': picked.id,
                              'name': picked.name,
                            });
                            await reload();
                          }
                        },
                        icon: const Icon(Icons.add_rounded, size: 15),
                        label: const Text(
                          'Filtro',
                          style: TextStyle(fontSize: 11.5),
                        ),
                      ),
                      IconButton(
                        visualDensity: VisualDensity.compact,
                        onPressed: () => Navigator.pop(ctx),
                        icon: Icon(
                          Icons.close_rounded,
                          color: palette.textMuted,
                        ),
                      ),
                    ],
                  ),
                  const Divider(height: 14),
                  if (feedback != null)
                    Text(feedback!, style: TextStyle(color: palette.textMuted)),
                  Expanded(
                    child: filters.isEmpty
                        ? Center(
                            child: Text(
                              'Esta fuente aún no tiene filtros.',
                              style: TextStyle(
                                color: palette.textMuted,
                                fontSize: 12.5,
                              ),
                            ),
                          )
                        : ListView.separated(
                            itemCount: filters.length,
                            separatorBuilder: (_, _) =>
                                const SizedBox(height: 6),
                            itemBuilder: (_, i) {
                              final flt = filters[i];
                              return Container(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 10,
                                  vertical: 6,
                                ),
                                decoration: BoxDecoration(
                                  color: palette.bgButton,
                                  borderRadius: BorderRadius.circular(4),
                                  border: Border.all(
                                    color: palette.borderStrong,
                                  ),
                                ),
                                child: Row(
                                  children: [
                                    Switch(
                                      value: flt.enabled,
                                      onChanged: (v) async {
                                        await bridge.filterAction({
                                          'action': 'toggle_filter',
                                          'source': sourceName,
                                          'filter': flt.name,
                                          'enabled': v,
                                        });
                                        await reload();
                                      },
                                    ),
                                    Expanded(
                                      child: Text(
                                        flt.name,
                                        overflow: TextOverflow.ellipsis,
                                        style: TextStyle(
                                          fontSize: 13,
                                          fontWeight: FontWeight.w600,
                                          color: flt.enabled
                                              ? palette.text
                                              : palette.textMuted,
                                        ),
                                      ),
                                    ),
                                    IconButton(
                                      visualDensity: VisualDensity.compact,
                                      tooltip: 'Ajustar filtro',
                                      onPressed: () async {
                                        await showDynamicPropertiesSheet(
                                          context: ctx,
                                          bridge: bridge,
                                          palette: palette,
                                          sourceName: sourceName,
                                          filterName: flt.name,
                                        );
                                      },
                                      icon: Icon(
                                        Icons.tune_rounded,
                                        size: 18,
                                        color: palette.primaryLight,
                                      ),
                                    ),
                                    PopupMenuButton<String>(
                                      tooltip: 'Acciones del filtro',
                                      onSelected: (action) =>
                                          filterCommand(action, flt.name),
                                      itemBuilder: (_) => const [
                                        PopupMenuItem(value: 'move_filter_up', child: Text('Subir')),
                                        PopupMenuItem(value: 'move_filter_down', child: Text('Bajar')),
                                        PopupMenuItem(value: 'copy_filter', child: Text('Copiar')),
                                        PopupMenuItem(value: 'duplicate_filter', child: Text('Duplicar')),
                                        PopupMenuItem(value: 'reset_filter', child: Text('Restablecer valores')),
                                        PopupMenuItem(value: 'remove_filter', child: Text('Eliminar')),
                                      ],
                                    ),
                                  ],
                                ),
                              );
                            },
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
