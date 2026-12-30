// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../services/stream_platforms.dart';
import '../theme/obs_theme.dart';
import 'text_prompt_dialog.dart';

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

  var liveState = studioState;
  bool checkMain =
      liveState.streaming || (cfg.server.isNotEmpty && cfg.key.isNotEmpty);
  final Map<String, bool> checkTargets = {
    for (final t in ms.targets)
      t.id: t.active || (t.server.isNotEmpty && t.key.isNotEmpty),
  };
  bool checkVertical = ms.vertical.active;
  bool busy = false;
  String? sheetError = liveState.streamError.trim().isNotEmpty
      ? liveState.streamError.trim()
      : null;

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
            liveState = await bridge.getState(
              includeSceneDetails: false,
              previous: liveState,
            );
            for (final t in ms.targets) {
              checkTargets.putIfAbsent(
                t.id,
                () => t.active || (t.server.isNotEmpty && t.key.isNotEmpty),
              );
            }
            if (liveState.streamError.trim().isNotEmpty) {
              sheetError = liveState.streamError.trim();
            }
            if (ctx.mounted) setSheet(() {});
          }

          final bool anyLive =
              liveState.streaming ||
              ms.targets.any((t) => t.active) ||
              ms.vertical.active;
          final String? mainValidation = validateStreamEndpoint(
            server: cfg.server,
            key: cfg.key,
            platformId: cfg.platform,
          );
          final String mainSubtitle = cfg.server.isEmpty
              ? tr('Sin servidor configurado (toca editar para cargar)')
              : (mainValidation != null
                    ? tr('Falta completar configuración (toca editar)')
                    : '${cfg.server} · ${cfg.vBitrate} kbps');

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
                      Expanded(
                        child: Text(
                          tr('Transmitir / Multistreaming'),
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 15.5,
                            fontWeight: FontWeight.w800,
                            color: palette.text,
                          ),
                        ),
                      ),
                      const SizedBox(width: 6),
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
                                  cfg: cfg,
                                  existing: null,
                                );
                                await reload();
                              },
                        icon: const Icon(Icons.add_rounded, size: 15),
                        label: Text(
                          tr('Destino'),
                          style: const TextStyle(fontSize: 11.5),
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
                    tr(
                      'Seleccioná una o varias plataformas para transmitir en simultáneo (sincronizado con Escritorio):',
                    ),
                    style: TextStyle(fontSize: 11.5, color: palette.textMuted),
                  ),
                  if (sheetError != null && sheetError!.isNotEmpty) ...[
                    const SizedBox(height: 8),
                    Container(
                      key: const ValueKey('multistream-error-banner'),
                      width: double.infinity,
                      padding: const EdgeInsets.fromLTRB(10, 8, 6, 8),
                      decoration: BoxDecoration(
                        color: palette.liveRed.withValues(alpha: 0.16),
                        borderRadius: BorderRadius.circular(6),
                        border: Border.all(
                          color: palette.liveRed.withValues(alpha: 0.75),
                        ),
                      ),
                      child: Row(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Icon(
                            Icons.error_outline_rounded,
                            color: palette.liveRed,
                            size: 18,
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  trDynamic(formatStreamError(sheetError!).title),
                                  style: TextStyle(
                                    fontSize: 12,
                                    fontWeight: FontWeight.w800,
                                    color: palette.text,
                                  ),
                                ),
                                const SizedBox(height: 2),
                                Text(
                                  trDynamic(
                                    formatStreamError(sheetError!).message,
                                  ),
                                  style: TextStyle(
                                    fontSize: 11.5,
                                    color: palette.text,
                                  ),
                                ),
                                const SizedBox(height: 2),
                                Text(
                                  trDynamic(formatStreamError(sheetError!).hint),
                                  style: TextStyle(
                                    fontSize: 10.5,
                                    color: palette.textMuted,
                                  ),
                                ),
                              ],
                            ),
                          ),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            padding: EdgeInsets.zero,
                            constraints: const BoxConstraints(
                              minWidth: 26,
                              minHeight: 26,
                            ),
                            onPressed: () {
                              setSheet(() => sheetError = null);
                              bridge.executeAction({
                                'action': 'clear_stream_error',
                              });
                            },
                            icon: Icon(
                              Icons.close_rounded,
                              size: 16,
                              color: palette.textMuted,
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                  const SizedBox(height: 10),

                  // --- PRINCIPAL (service.json) ---
                  _destinationCard(
                    palette: palette,
                    checked: checkMain,
                    active: liveState.streaming,
                    reconnecting: liveState.reconnecting,
                    title: tr('Principal · {platform}', {
                      'platform': _friendlyPlatform(cfg.platform),
                    }),
                    subtitle: mainSubtitle,
                    errorText: liveState.streamError.trim().isNotEmpty
                        ? liveState.streamError.trim()
                        : null,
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
                      if (cfg.server.isNotEmpty && cfg.key.isNotEmpty) {
                        setSheet(() {
                          checkMain = true;
                          sheetError = null;
                        });
                      }
                    },
                    onToggleSingle: busy
                        ? null
                        : () async {
                            if (!liveState.streaming && mainValidation != null) {
                              setSheet(
                                () => sheetError = tr('Principal: {error}', {
                                  'error': trDynamic(mainValidation),
                                }),
                              );
                              onSnack(trDynamic(mainValidation), isError: true);
                              return;
                            }
                            setSheet(() {
                              busy = true;
                              sheetError = null;
                            });
                            final starting = !liveState.streaming;
                            final res = await bridge.executeAction(
                              starting
                                  ? {
                                      'action': 'start_stream',
                                      'platform': cfg.platform,
                                      'server': normalizeStreamServer(
                                        cfg.server,
                                        platformId: cfg.platform,
                                      ),
                                      'key': cfg.key,
                                    }
                                  : {'action': 'stop_stream'},
                            );
                            if (starting && res.ok) {
                              await Future<void>.delayed(
                                const Duration(milliseconds: 650),
                              );
                            }
                            await onStateChanged();
                            await reload();
                            if (ctx.mounted) setSheet(() => busy = false);
                            if (!res.ok) {
                              final msg = res.error.isNotEmpty
                                  ? trDynamic(res.error)
                                  : tr(
                                      'No se pudo iniciar la transmisión principal.',
                                    );
                              if (ctx.mounted) setSheet(() => sheetError = msg);
                              onSnack(msg, isError: true);
                            } else if (starting &&
                                liveState.streamError.trim().isNotEmpty) {
                              if (ctx.mounted) {
                                setSheet(
                                  () => sheetError = liveState.streamError.trim(),
                                );
                              }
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
                      subtitle: target.server.isNotEmpty
                          ? '${target.server} · ${target.bitrate} kbps'
                          : tr('Sin servidor configurado (toca editar)'),
                      errorText: target.lastError.trim().isNotEmpty
                          ? target.lastError.trim()
                          : null,
                      badge: target.vertical ? '9:16' : '16:9',
                      onCheck: (v) =>
                          setSheet(() => checkTargets[target.id] = v),
                      onEdit: () async {
                        await _showEditTargetDialog(
                          context: ctx,
                          bridge: bridge,
                          palette: palette,
                          cfg: cfg,
                          existing: target,
                        );
                        await reload();
                      },
                      onToggleSingle: busy
                          ? null
                          : () async {
                              if (!target.active) {
                                final vErr = validateStreamEndpoint(
                                  server: target.server,
                                  key: target.key,
                                  allowSrtAndWhip: false,
                                );
                                if (vErr != null) {
                                  final errText =
                                      '${target.name}: ${trDynamic(vErr)}';
                                  setSheet(() => sheetError = errText);
                                  onSnack(errText, isError: true);
                                  return;
                                }
                              }
                              setSheet(() {
                                busy = true;
                                sheetError = null;
                              });
                              final starting = !target.active;
                              final res = await bridge.multistreamAction({
                                'action': starting
                                    ? 'start_target'
                                    : 'stop_target',
                                'id': target.id,
                              });
                              if (starting && res.ok) {
                                await Future<void>.delayed(
                                  const Duration(milliseconds: 650),
                                );
                              }
                              await onStateChanged();
                              await reload();
                              if (ctx.mounted) setSheet(() => busy = false);
                              if (!res.ok) {
                                final msg = res.error.isNotEmpty
                                    ? trDynamic(res.error)
                                    : tr('No se pudo iniciar {name}.', {
                                        'name': target.name,
                                      });
                                if (ctx.mounted) setSheet(() => sheetError = msg);
                                onSnack(msg, isError: true);
                              }
                            },
                    ),

                  // --- VERTICAL 9:16 ---
                  _destinationCard(
                    palette: palette,
                    checked: checkVertical,
                    active: ms.vertical.active,
                    reconnecting: ms.vertical.reconnecting,
                    title: tr('Salida Vertical (Reels / TikTok / Shorts)'),
                    subtitle: ms.vertical.configured
                        ? '${ms.vertical.server} · ${ms.vertical.bitrate} kbps'
                        : tr('No configurada (toca editar para configurar)'),
                    errorText: ms.vertical.lastError.trim().isNotEmpty
                        ? ms.vertical.lastError.trim()
                        : null,
                    badge: '9:16',
                    onCheck: (v) => setSheet(() => checkVertical = v),
                    onEdit: () async {
                      await showEditVerticalDialog(
                        context: ctx,
                        bridge: bridge,
                        palette: palette,
                        vert: ms.vertical,
                        cfg: cfg,
                      );
                      await reload();
                    },
                    onToggleSingle: busy
                        ? null
                        : () async {
                            if (!ms.vertical.active) {
                              final vErr = validateStreamEndpoint(
                                server: ms.vertical.server,
                                key: ms.vertical.key,
                                allowSrtAndWhip: false,
                              );
                              if (vErr != null) {
                                final errText = tr('Vertical 9:16: {error}', {
                                  'error': trDynamic(vErr),
                                });
                                setSheet(() => sheetError = errText);
                                onSnack(errText, isError: true);
                                return;
                              }
                            }
                            setSheet(() {
                              busy = true;
                              sheetError = null;
                            });
                            final starting = !ms.vertical.active;
                            final res = await bridge.multistreamAction({
                              'action': starting
                                  ? 'start_vertical'
                                  : 'stop_vertical',
                            });
                            if (starting && res.ok) {
                              await Future<void>.delayed(
                                const Duration(milliseconds: 650),
                              );
                            }
                            await onStateChanged();
                            await reload();
                            if (ctx.mounted) setSheet(() => busy = false);
                            if (!res.ok) {
                              final msg = res.error.isNotEmpty
                                  ? trDynamic(res.error)
                                  : tr('No se pudo iniciar la salida Vertical.');
                              if (ctx.mounted) setSheet(() => sheetError = msg);
                              onSnack(msg, isError: true);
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
                                      tr('Todas las transmisiones detenidas'),
                                    );
                                  },
                            icon: const Icon(
                              Icons.stop_circle_rounded,
                              size: 17,
                            ),
                            label: Text(
                              tr('Detener todo'),
                              style: const TextStyle(fontSize: 12),
                            ),
                          ),
                        ),
                        const SizedBox(width: 8),
                      ],
                      Expanded(
                        flex: 2,
                        child: FilledButton.icon(
                          key: const ValueKey('multistream-start-selected'),
                          style: FilledButton.styleFrom(
                            backgroundColor: palette.liveRed,
                            foregroundColor: Colors.white,
                          ),
                          onPressed: busy
                              ? null
                              : () async {
                                  final bool wantMain =
                                      checkMain && !liveState.streaming;
                                  final selectedTargets = ms.targets
                                      .where(
                                        (t) =>
                                            (checkTargets[t.id] ?? false) &&
                                            !t.active,
                                      )
                                      .toList();
                                  final bool wantVert =
                                      checkVertical && !ms.vertical.active;

                                  if (!wantMain &&
                                      selectedTargets.isEmpty &&
                                      !wantVert) {
                                    final msg = mainValidation != null
                                        ? tr('Principal: {error}', {
                                            'error': trDynamic(mainValidation),
                                          })
                                        : tr(
                                            'Marca al menos un destino inactivo (o configura Principal con el botón editar).',
                                          );
                                    setSheet(() => sheetError = msg);
                                    onSnack(msg, isError: true);
                                    return;
                                  }

                                  setSheet(() {
                                    busy = true;
                                    sheetError = null;
                                  });
                                  final List<String> errors = [];
                                  int started = 0;

                                  if (wantMain) {
                                    if (mainValidation != null) {
                                      errors.add(
                                        tr('Principal: {error}', {
                                          'error': trDynamic(mainValidation),
                                        }),
                                      );
                                    } else {
                                      final r = await bridge.executeAction({
                                        'action': 'start_stream',
                                        'platform': cfg.platform,
                                        'server': normalizeStreamServer(
                                          cfg.server,
                                          platformId: cfg.platform,
                                        ),
                                        'key': cfg.key,
                                      });
                                      if (r.ok) {
                                        started++;
                                      } else {
                                        errors.add(
                                          tr('Principal: {error}', {
                                            'error': r.error.isNotEmpty
                                                ? trDynamic(r.error)
                                                : tr(
                                                    'No se pudo iniciar la transmisión.',
                                                  ),
                                          }),
                                        );
                                      }
                                    }
                                  }
                                  for (final t in selectedTargets) {
                                    final vErr = validateStreamEndpoint(
                                      server: t.server,
                                      key: t.key,
                                      allowSrtAndWhip: false,
                                    );
                                    if (vErr != null) {
                                      errors.add(
                                        '${t.name}: ${trDynamic(vErr)}',
                                      );
                                      continue;
                                    }
                                    final r = await bridge.multistreamAction({
                                      'action': 'start_target',
                                      'id': t.id,
                                    });
                                    if (r.ok) {
                                      started++;
                                    } else {
                                      final errMsg = r.error.isNotEmpty
                                          ? trDynamic(r.error)
                                          : tr('No se pudo iniciar.');
                                      errors.add('${t.name}: $errMsg');
                                    }
                                  }
                                  if (wantVert) {
                                    final vErr = validateStreamEndpoint(
                                      server: ms.vertical.server,
                                      key: ms.vertical.key,
                                      allowSrtAndWhip: false,
                                    );
                                    if (vErr != null) {
                                      errors.add(
                                        tr('Vertical: {error}', {
                                          'error': trDynamic(vErr),
                                        }),
                                      );
                                    } else {
                                      final r = await bridge.multistreamAction({
                                        'action': 'start_vertical',
                                      });
                                      if (r.ok) {
                                        started++;
                                      } else {
                                        errors.add(
                                          tr('Vertical: {error}', {
                                            'error': r.error.isNotEmpty
                                                ? trDynamic(r.error)
                                                : tr('No se pudo iniciar.'),
                                          }),
                                        );
                                      }
                                    }
                                  }

                                  if (started > 0) {
                                    await Future<void>.delayed(
                                      const Duration(milliseconds: 650),
                                    );
                                  }
                                  await onStateChanged();
                                  await reload();
                                  if (liveState.streamError.trim().isNotEmpty &&
                                      !errors.any(
                                        (e) => e.contains(
                                          liveState.streamError.trim(),
                                        ),
                                      )) {
                                    errors.add(liveState.streamError.trim());
                                  }
                                  if (ctx.mounted) setSheet(() => busy = false);
                                  if (errors.isNotEmpty) {
                                    final combined = errors.join('\n');
                                    if (ctx.mounted) {
                                      setSheet(() => sheetError = combined);
                                    }
                                    onSnack(errors.first, isError: true);
                                  } else if (started > 0) {
                                    if (ctx.mounted) Navigator.pop(ctx);
                                    onSnack(
                                      tr(
                                        'Conectando transmisión en {count} destino(s)...',
                                        {'count': started},
                                      ),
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
                            busy
                                ? tr('Conectando...')
                                : tr('INICIAR SELECCIONADOS'),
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
    if (p.id == id) return trDynamic(p.label);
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
  String? errorText,
  required String badge,
  required ValueChanged<bool> onCheck,
  required VoidCallback onEdit,
  required VoidCallback? onToggleSingle,
}) {
  final hasError = errorText != null && errorText.isNotEmpty;
  return Container(
    margin: const EdgeInsets.only(bottom: 7),
    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 7),
    decoration: BoxDecoration(
      color: palette.bgButton,
      borderRadius: BorderRadius.circular(5),
      border: Border.all(
        color: active
            ? palette.liveRed
            : (hasError
                  ? palette.liveRed.withValues(alpha: 0.7)
                  : palette.borderStrong),
        width: active || hasError ? 1.5 : 1,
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
                        reconnecting ? tr('RECON...') : tr('EN VIVO'),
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
              if (hasError) ...[
                const SizedBox(height: 3),
                Text(
                  trDynamic(errorText),
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 10.5,
                    fontWeight: FontWeight.w600,
                    color: palette.liveRed,
                  ),
                ),
              ],
            ],
          ),
        ),
        IconButton(
          visualDensity: VisualDensity.compact,
          tooltip: tr('Editar'),
          onPressed: onEdit,
          icon: Icon(Icons.edit_rounded, size: 17, color: palette.textMuted),
        ),
        IconButton(
          visualDensity: VisualDensity.compact,
          tooltip: active ? tr('Detener') : tr('Iniciar solo este'),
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
  final profiles = Map<String, ObsSavedStreamProfile>.from(cfg.streamProfiles);
  final initialSrv = normalizeStreamServer(cfg.server, platformId: plat);
  final initialKey = cfg.key.trim();
  if (initialSrv.isNotEmpty || initialKey.isNotEmpty) {
    profiles[plat] = ObsSavedStreamProfile(server: initialSrv, key: initialKey);
  }
  final activeInitial = profiles[plat] ?? const ObsSavedStreamProfile();
  final srvCtrl = TextEditingController(text: activeInitial.server);
  final keyCtrl = TextEditingController(text: activeInitial.key);
  bool obscure = true;
  String? dialogError;

  void stashCurrent() {
    final s = normalizeStreamServer(srvCtrl.text, platformId: plat);
    final k = keyCtrl.text.trim();
    if (s.isEmpty && k.isEmpty) {
      profiles.remove(plat);
    } else {
      profiles[plat] = ObsSavedStreamProfile(server: s, key: k);
    }
  }

  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setD) {
        final preset = presetForId(plat);
        return AlertDialog(
          scrollable: true,
          insetPadding: const EdgeInsets.symmetric(
            horizontal: 20,
            vertical: 12,
          ),
          title: Text(
            tr('Emisión principal'),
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
                  for (final p in kStreamPlatforms)
                    Builder(
                      builder: (_) {
                        final selected = plat == p.id;
                        final hasSaved = selected
                            ? (srvCtrl.text.trim().isNotEmpty ||
                                  keyCtrl.text.trim().isNotEmpty)
                            : (profiles[p.id]?.hasData ?? false);
                        return ChoiceChip(
                          key: ValueKey('main-stream-platform-${p.id}'),
                          visualDensity: VisualDensity.compact,
                          avatar: hasSaved
                              ? const Icon(
                                  Icons.check_circle_rounded,
                                  size: 14,
                                  color: Color(0xFF37D247),
                                )
                              : null,
                          label: Text(
                            trDynamic(p.label),
                            style: const TextStyle(fontSize: 11),
                          ),
                          selected: selected,
                          onSelected: (_) => setD(() {
                            stashCurrent();
                            plat = p.id;
                            final next =
                                profiles[p.id] ??
                                const ObsSavedStreamProfile();
                            final nextSrv = normalizeStreamServer(
                              next.server,
                              platformId: p.id,
                            );
                            srvCtrl.value = TextEditingValue(
                              text: nextSrv,
                              selection: TextSelection.collapsed(
                                offset: nextSrv.length,
                              ),
                            );
                            keyCtrl.value = TextEditingValue(
                              text: next.key,
                              selection: TextSelection.collapsed(
                                offset: next.key.length,
                              ),
                            );
                            dialogError = null;
                          }),
                        );
                      },
                    ),
                ],
              ),
              const SizedBox(height: 6),
              Text(
                tr(
                  'Cada plataforma aparece vacía la primera vez y se guarda automáticamente al cargar sus datos.',
                ),
                style: TextStyle(fontSize: 10.5, color: palette.textMuted),
              ),
              const SizedBox(height: 10),
              TextField(
                key: const ValueKey('main-stream-server-field'),
                controller: srvCtrl,
                autocorrect: false,
                enableSuggestions: false,
                onChanged: (_) => setD(() => dialogError = null),
                decoration: InputDecoration(
                  labelText: tr('Servidor RTMP / RTMPS / SRT'),
                  hintText: trDynamic(preset.serverHint),
                ),
              ),
              if (srvCtrl.text.trim().isEmpty && preset.hasOfficialServer)
                Align(
                  alignment: Alignment.centerLeft,
                  child: TextButton.icon(
                    key: const ValueKey('main-stream-fill-official'),
                    style: TextButton.styleFrom(
                      visualDensity: VisualDensity.compact,
                      padding: const EdgeInsets.symmetric(
                        horizontal: 6,
                        vertical: 2,
                      ),
                    ),
                    onPressed: () => setD(() {
                      srvCtrl.value = TextEditingValue(
                        text: preset.defaultServer,
                        selection: TextSelection.collapsed(
                          offset: preset.defaultServer.length,
                        ),
                      );
                    }),
                    icon: const Icon(Icons.bolt_rounded, size: 14),
                    label: Text(
                      tr('Usar servidor oficial de {platform}', {
                        'platform': trDynamic(preset.label),
                      }),
                      style: const TextStyle(fontSize: 11),
                    ),
                  ),
                ),
              const SizedBox(height: 8),
              TextField(
                key: const ValueKey('main-stream-key-field'),
                controller: keyCtrl,
                obscureText: obscure,
                autocorrect: false,
                enableSuggestions: false,
                onChanged: (_) => setD(() => dialogError = null),
                decoration: InputDecoration(
                  labelText: tr('Clave de emisión'),
                  hintText: tr('Pega tu clave de stream aquí'),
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
              if (dialogError != null) ...[
                const SizedBox(height: 8),
                Text(
                  trDynamic(dialogError!),
                  style: TextStyle(fontSize: 11.5, color: palette.liveRed),
                ),
              ],
            ],
          ),
          actions: [
            if (srvCtrl.text.trim().isNotEmpty ||
                keyCtrl.text.trim().isNotEmpty)
              TextButton(
                onPressed: () => setD(() {
                  srvCtrl.clear();
                  keyCtrl.clear();
                  profiles.remove(plat);
                  dialogError = null;
                }),
                child: Text(tr('Limpiar')),
              ),
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: Text(tr('Cancelar')),
            ),
            FilledButton(
              key: const ValueKey('main-stream-save-btn'),
              onPressed: () async {
                stashCurrent();
                cfg.platform = plat;
                cfg.server = normalizeStreamServer(
                  srvCtrl.text,
                  platformId: plat,
                );
                cfg.key = keyCtrl.text.trim();
                cfg.streamProfiles = profiles;
                final ok = await bridge.saveSettings(cfg);
                if (!ctx.mounted) return;
                if (!ok) {
                  setD(
                    () => dialogError = tr(
                      'No se pudo guardar la configuración en el perfil OBS.',
                    ),
                  );
                  return;
                }
                Navigator.pop(ctx);
              },
              child: Text(tr('Guardar')),
            ),
          ],
        );
      },
    ),
  );
  _disposeAfterRoute([srvCtrl, keyCtrl]);
}

Future<void> _showEditTargetDialog({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsDirectSettings cfg,
  required ObsMultistreamTarget? existing,
}) async {
  String? selectedPlatId;
  final nameCtrl = TextEditingController(text: existing?.name ?? '');
  final srvCtrl = TextEditingController(
    text: existing != null ? normalizeStreamServer(existing.server) : '',
  );
  final keyCtrl = TextEditingController(text: existing?.key ?? '');
  double bitrate = (existing?.bitrate ?? 4000).toDouble().clamp(1000, 12000);
  bool vertical = existing?.vertical ?? false;
  bool obscure = true;
  String? dialogError;

  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setD) {
        final selectedPreset = selectedPlatId != null
            ? presetForId(selectedPlatId!)
            : null;
        return AlertDialog(
          scrollable: true,
          insetPadding: const EdgeInsets.symmetric(
            horizontal: 20,
            vertical: 12,
          ),
          title: Text(
            existing == null
                ? tr('Agregar destino Multistream')
                : tr('Editar destino'),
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
                  for (final p in kStreamPlatforms.where(
                    (e) => e.id != 'srt' && e.id != 'whip',
                  ))
                    Builder(
                      builder: (_) {
                        final hasSaved = cfg.hasSavedProfile(p.id);
                        return ChoiceChip(
                          key: ValueKey('target-platform-${p.id}'),
                          visualDensity: VisualDensity.compact,
                          selected: selectedPlatId == p.id,
                          avatar: hasSaved
                              ? const Icon(
                                  Icons.check_circle_rounded,
                                  size: 14,
                                  color: Color(0xFF37D247),
                                )
                              : null,
                          label: Text(
                            trDynamic(p.label),
                            style: const TextStyle(fontSize: 11),
                          ),
                          onSelected: (_) => setD(() {
                            selectedPlatId = p.id;
                            nameCtrl.text = trDynamic(p.label);
                            final saved = cfg.profileFor(p.id);
                            final nextSrv = normalizeStreamServer(
                              saved.server,
                              platformId: p.id,
                            );
                            srvCtrl.value = TextEditingValue(
                              text: nextSrv,
                              selection: TextSelection.collapsed(
                                offset: nextSrv.length,
                              ),
                            );
                            keyCtrl.value = TextEditingValue(
                              text: saved.key,
                              selection: TextSelection.collapsed(
                                offset: saved.key.length,
                              ),
                            );
                            dialogError = null;
                          }),
                        );
                      },
                    ),
                ],
              ),
              const SizedBox(height: 10),
              TextField(
                controller: nameCtrl,
                decoration: InputDecoration(
                  labelText: tr('Nombre (ej. YouTube, Kick)'),
                ),
              ),
              const SizedBox(height: 8),
              TextField(
                key: const ValueKey('target-server-field'),
                controller: srvCtrl,
                autocorrect: false,
                enableSuggestions: false,
                onChanged: (_) => setD(() => dialogError = null),
                decoration: InputDecoration(
                  labelText: tr('Servidor RTMP / RTMPS'),
                  hintText: selectedPreset != null
                      ? trDynamic(selectedPreset.serverHint)
                      : 'rtmps://...',
                ),
              ),
              if (srvCtrl.text.trim().isEmpty &&
                  selectedPreset != null &&
                  selectedPreset.hasOfficialServer)
                Align(
                  alignment: Alignment.centerLeft,
                  child: TextButton.icon(
                    style: TextButton.styleFrom(
                      visualDensity: VisualDensity.compact,
                      padding: const EdgeInsets.symmetric(
                        horizontal: 6,
                        vertical: 2,
                      ),
                    ),
                    onPressed: () => setD(() {
                      srvCtrl.value = TextEditingValue(
                        text: selectedPreset.defaultServer,
                        selection: TextSelection.collapsed(
                          offset: selectedPreset.defaultServer.length,
                        ),
                      );
                    }),
                    icon: const Icon(Icons.bolt_rounded, size: 14),
                    label: Text(
                      tr('Usar servidor oficial de {platform}', {
                        'platform': trDynamic(selectedPreset.label),
                      }),
                      style: const TextStyle(fontSize: 11),
                    ),
                  ),
                ),
              const SizedBox(height: 8),
              TextField(
                key: const ValueKey('target-key-field'),
                controller: keyCtrl,
                obscureText: obscure,
                autocorrect: false,
                enableSuggestions: false,
                onChanged: (_) => setD(() => dialogError = null),
                decoration: InputDecoration(
                  labelText: tr('Clave de emisión'),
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
              if (dialogError != null) ...[
                const SizedBox(height: 8),
                Text(
                  trDynamic(dialogError!),
                  style: TextStyle(fontSize: 11.5, color: palette.liveRed),
                ),
              ],
              const SizedBox(height: 8),
              Text(
                tr('Bitrate: {kbps} kbps', {'kbps': bitrate.round()}),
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
                title: Text(
                  tr('Formato Vertical 9:16'),
                  style: const TextStyle(fontSize: 12.5),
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
                child: Text(
                  tr('Eliminar'),
                  style: TextStyle(color: palette.liveRed),
                ),
              ),
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: Text(tr('Cancelar')),
            ),
            FilledButton(
              onPressed: () async {
                final normalizedSrv = normalizeStreamServer(srvCtrl.text);
                final trimmedKey = keyCtrl.text.trim();
                final vErr = validateStreamEndpoint(
                  server: normalizedSrv,
                  key: trimmedKey,
                  platformId: selectedPlatId ?? 'custom_rtmp',
                  allowSrtAndWhip: false,
                );
                if (vErr != null) {
                  setD(() => dialogError = trDynamic(vErr));
                  return;
                }
                final res = await bridge.multistreamAction({
                  'action': 'save_target',
                  if (existing != null) 'id': existing.id,
                  'name': nameCtrl.text.trim().isEmpty
                      ? tr('Destino')
                      : nameCtrl.text.trim(),
                  'server': normalizedSrv,
                  'key': trimmedKey,
                  'bitrate': bitrate.round(),
                  'vertical': vertical,
                });
                if (!ctx.mounted) return;
                if (!res.ok) {
                  setD(
                    () => dialogError = res.error.isNotEmpty
                        ? trDynamic(res.error)
                        : tr('No se pudo guardar el destino.'),
                  );
                  return;
                }
                if (selectedPlatId != null &&
                    (normalizedSrv.isNotEmpty || trimmedKey.isNotEmpty)) {
                  cfg.setProfile(
                    selectedPlatId!,
                    server: normalizedSrv,
                    key: trimmedKey,
                  );
                  await bridge.saveSettings(cfg);
                }
                if (ctx.mounted) Navigator.pop(ctx);
              },
              child: Text(tr('Guardar')),
            ),
          ],
        );
      },
    ),
  );
  _disposeAfterRoute([nameCtrl, srvCtrl, keyCtrl]);
}

Future<void> showEditVerticalDialog({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsVerticalStreamState vert,
  ObsDirectSettings? cfg,
}) async {
  final settings = cfg ?? await bridge.getSettings();
  if (!context.mounted) return;
  String? selectedPlatId;
  final srvCtrl = TextEditingController(
    text: normalizeStreamServer(vert.server),
  );
  final keyCtrl = TextEditingController(text: vert.key);
  double bitrate = vert.bitrate.toDouble().clamp(500, 15000);
  int res = vert.res;
  bool obscure = true;
  String scene = vert.scene;
  final sceneChoices = <String>{'', ...vert.sceneChoices, vert.scene};
  String? error;

  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setD) {
        final selectedPreset = selectedPlatId != null
            ? presetForId(selectedPlatId!)
            : null;
        return AlertDialog(
          scrollable: true,
          insetPadding: const EdgeInsets.symmetric(
            horizontal: 20,
            vertical: 12,
          ),
          title: Text(
            tr('Salida Vertical 9:16'),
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
                  for (final p in kStreamPlatforms.where(
                    (e) => e.id != 'srt' && e.id != 'whip',
                  ))
                    Builder(
                      builder: (_) {
                        final hasSaved = settings.hasSavedProfile(p.id);
                        return ChoiceChip(
                          visualDensity: VisualDensity.compact,
                          selected: selectedPlatId == p.id,
                          avatar: hasSaved
                              ? const Icon(
                                  Icons.check_circle_rounded,
                                  size: 14,
                                  color: Color(0xFF37D247),
                                )
                              : null,
                          label: Text(
                            trDynamic(p.label),
                            style: const TextStyle(fontSize: 11),
                          ),
                          onSelected: (_) => setD(() {
                            selectedPlatId = p.id;
                            final saved = settings.profileFor(p.id);
                            final nextSrv = normalizeStreamServer(
                              saved.server,
                              platformId: p.id,
                            );
                            srvCtrl.value = TextEditingValue(
                              text: nextSrv,
                              selection: TextSelection.collapsed(
                                offset: nextSrv.length,
                              ),
                            );
                            keyCtrl.value = TextEditingValue(
                              text: saved.key,
                              selection: TextSelection.collapsed(
                                offset: saved.key.length,
                              ),
                            );
                            error = null;
                          }),
                        );
                      },
                    ),
                ],
              ),
              const SizedBox(height: 10),
              TextField(
                controller: srvCtrl,
                autocorrect: false,
                enableSuggestions: false,
                onChanged: (_) => setD(() => error = null),
                decoration: InputDecoration(
                  labelText: tr('Servidor RTMP / RTMPS'),
                  hintText: selectedPreset != null
                      ? trDynamic(selectedPreset.serverHint)
                      : 'rtmps://...',
                ),
              ),
              if (srvCtrl.text.trim().isEmpty &&
                  selectedPreset != null &&
                  selectedPreset.hasOfficialServer)
                Align(
                  alignment: Alignment.centerLeft,
                  child: TextButton.icon(
                    style: TextButton.styleFrom(
                      visualDensity: VisualDensity.compact,
                      padding: const EdgeInsets.symmetric(
                        horizontal: 6,
                        vertical: 2,
                      ),
                    ),
                    onPressed: () => setD(() {
                      srvCtrl.value = TextEditingValue(
                        text: selectedPreset.defaultServer,
                        selection: TextSelection.collapsed(
                          offset: selectedPreset.defaultServer.length,
                        ),
                      );
                    }),
                    icon: const Icon(Icons.bolt_rounded, size: 14),
                    label: Text(
                      tr('Usar servidor oficial de {platform}', {
                        'platform': trDynamic(selectedPreset.label),
                      }),
                      style: const TextStyle(fontSize: 11),
                    ),
                  ),
                ),
              const SizedBox(height: 8),
              TextField(
                controller: keyCtrl,
                obscureText: obscure,
                autocorrect: false,
                enableSuggestions: false,
                onChanged: (_) => setD(() => error = null),
                decoration: InputDecoration(
                  labelText: tr('Clave de emisión'),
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
                decoration: InputDecoration(
                  labelText: tr('Escena de la salida vertical'),
                ),
                items: [
                  for (final name in sceneChoices)
                    DropdownMenuItem(
                      value: name,
                      child: Text(
                        name.isEmpty
                            ? (vert.linked
                                  ? tr('Escenas vinculadas')
                                  : tr('Seguir Programa'))
                            : name,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                ],
                onChanged: (name) => setD(() => scene = name ?? ''),
              ),
              if (error != null) ...[
                const SizedBox(height: 6),
                Text(
                  trDynamic(error!),
                  style: TextStyle(color: palette.liveRed),
                ),
              ],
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
                tr('Bitrate: {kbps} kbps', {'kbps': bitrate.round()}),
                style: TextStyle(fontSize: 12, color: palette.text),
              ),
              Slider(
                value: bitrate,
                min: 500,
                max: 15000,
                divisions: 29,
                onChanged: (v) => setD(() => bitrate = v),
              ),
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: Text(tr('Cancelar')),
            ),
            FilledButton(
              onPressed: () async {
                final normalizedSrv = normalizeStreamServer(srvCtrl.text);
                final trimmedKey = keyCtrl.text.trim();
                final result = await bridge.multistreamAction({
                  'action': 'save_vertical',
                  'server': normalizedSrv,
                  'key': trimmedKey,
                  'bitrate': bitrate.round(),
                  'res': res,
                  if (scene != vert.scene) 'scene': scene,
                });
                if (!ctx.mounted) return;
                if (result.ok) {
                  if (selectedPlatId != null &&
                      (normalizedSrv.isNotEmpty || trimmedKey.isNotEmpty)) {
                    settings.setProfile(
                      selectedPlatId!,
                      server: normalizedSrv,
                      key: trimmedKey,
                    );
                    await bridge.saveSettings(settings);
                  }
                  if (ctx.mounted) Navigator.pop(ctx);
                } else {
                  setD(
                    () => error = result.error.isEmpty
                        ? tr('No se pudo guardar la salida vertical.')
                        : trDynamic(result.error),
                  );
                }
              },
              child: Text(tr('Guardar')),
            ),
          ],
        );
      },
    ),
  );
  _disposeAfterRoute([srvCtrl, keyCtrl]);
}

// ============================================================================
// 2. ADD SOURCE CATALOG SHEET
// ============================================================================
Future<String?> showAddSourceSheet({
  String? verticalScene,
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
            if (verticalScene != null && !s.video) return false;
            if (filterText.isEmpty) return true;
            final q = filterText.toLowerCase();
            final displayName = trDynamic(s.name);
            return displayName.toLowerCase().contains(q) ||
                s.name.toLowerCase().contains(q) ||
                s.id.toLowerCase().contains(q);
          }).toList();

          Widget buildSourceTile(ObsTypeEntry item) {
            final displayName = trDynamic(item.name);
            return InkWell(
              borderRadius: BorderRadius.circular(4),
              onTap: () async {
                final res = await bridge.sceneSourceAction({
                  'action': 'add_source',
                  'verticalScene': ?verticalScene,
                  'typeId': item.id,
                  'name': displayName,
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
                        displayName,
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
                  tr('Agregar fuente a la escena'),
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
            decoration: InputDecoration(
              hintText: tr(
                'Buscar fuente (Cámara, Imagen, Video, Navegador...)',
              ),
              prefixIcon: const Icon(Icons.search_rounded, size: 18),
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
            final displayLabel = trDynamic(label);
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
                        trDynamic(message),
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
                  displayLabel,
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
                          displayLabel,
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
              final ctrl = textCtrls.putIfAbsent(
                name,
                () => TextEditingController(),
              );
              final isPass = (p['password'] as bool?) ?? false;
              final isMulti = (p['multiline'] as bool?) ?? false;
              return TextField(
                controller: ctrl,
                enabled: enabled,
                obscureText: isPass,
                maxLines: isMulti ? 3 : 1,
                decoration: InputDecoration(labelText: displayLabel),
                onSubmitted: (v) => pushPatch({name: v}),
                onTapOutside: (_) {
                  if (ctrl.text != '${localVals[name] ?? ''}') {
                    pushPatch({name: ctrl.text});
                  }
                },
              );
            }

            if (type == 'path') {
              final ctrl = textCtrls.putIfAbsent(
                name,
                () => TextEditingController(),
              );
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
                    displayLabel,
                    style: TextStyle(fontSize: 12, color: palette.textMuted),
                  ),
                  if (name == 'plugin_path')
                    Padding(
                      padding: const EdgeInsets.only(top: 3),
                      child: Text(
                        tr(
                          'Usa un VST2 compilado para Android ARM64 (.so). Los plugins VST3 y DLL de escritorio no se pueden cargar en Android.',
                        ),
                        style: const TextStyle(
                          fontSize: 10.5,
                          color: Color(0xFF94A3B8),
                        ),
                      ),
                    ),
                  if (name == 'live2d_file')
                    Padding(
                      padding: const EdgeInsets.only(top: 3),
                      child: Text(
                        tr(
                          'Elige el ZIP completo del modelo para conservar texturas y archivos relacionados.',
                        ),
                        style: const TextStyle(
                          fontSize: 10.5,
                          color: Color(0xFF94A3B8),
                        ),
                      ),
                    ),
                  if (name == 'import_bible_file')
                    Padding(
                      padding: const EdgeInsets.only(top: 3),
                      child: Text(
                        tr(
                          'Luego tocá "Importar versión de Biblia" para agregarla a la lista de versiones.',
                        ),
                        style: const TextStyle(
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
                        label: Text(
                          tr('Elegir'),
                          style: const TextStyle(fontSize: 11.5),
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
                key: ValueKey('${name}_${curVal}_${opts.length}'),
                initialValue: hasMatch
                    ? curVal
                    : (opts.isNotEmpty ? opts.first['value'] : null),
                isExpanded: true,
                decoration: InputDecoration(labelText: displayLabel),
                dropdownColor: palette.bgBase,
                items: opts
                    .map(
                      (o) => DropdownMenuItem<dynamic>(
                        value: o['value'],
                        child: Text(
                          trDynamic('${o['label'] ?? o['value']}'),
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
                    displayLabel,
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

            if (type == 'media_controls') {
              final hasPlaylist = p['hasPlaylist'] == true;
              Future<void> sendMedia(String cmd) async {
                await bridge.executeAction({
                  'action': 'media_control',
                  'source': sourceName,
                  'cmd': cmd,
                });
              }

              return Container(
                key: const ValueKey('media-controls-bar'),
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
                decoration: BoxDecoration(
                  color: palette.bgButton,
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: palette.borderStrong),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      displayLabel,
                      style: TextStyle(
                        fontSize: 11.5,
                        fontWeight: FontWeight.w700,
                        color: palette.primaryLight,
                      ),
                    ),
                    const SizedBox(height: 6),
                    Wrap(
                      spacing: 6,
                      runSpacing: 6,
                      children: [
                        if (hasPlaylist)
                          OutlinedButton.icon(
                            onPressed: () => sendMedia('previous'),
                            icon: const Icon(Icons.skip_previous_rounded, size: 17),
                            label: Text(
                              tr('Ant.'),
                              style: const TextStyle(fontSize: 11.5),
                            ),
                          ),
                        FilledButton.icon(
                          onPressed: () => sendMedia('play'),
                          icon: const Icon(Icons.play_arrow_rounded, size: 17),
                          label: Text(
                            tr('Play'),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                        ),
                        OutlinedButton.icon(
                          onPressed: () => sendMedia('pause'),
                          icon: const Icon(Icons.pause_rounded, size: 17),
                          label: Text(
                            tr('Pausa'),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                        ),
                        OutlinedButton.icon(
                          onPressed: () => sendMedia('stop'),
                          icon: const Icon(Icons.stop_rounded, size: 17),
                          label: Text(
                            tr('Stop'),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                        ),
                        OutlinedButton.icon(
                          onPressed: () => sendMedia('restart'),
                          icon: const Icon(Icons.replay_rounded, size: 17),
                          label: Text(
                            tr('Reiniciar'),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                        ),
                        if (hasPlaylist)
                          OutlinedButton.icon(
                            onPressed: () => sendMedia('next'),
                            icon: const Icon(Icons.skip_next_rounded, size: 17),
                            label: Text(
                              tr('Sig.'),
                              style: const TextStyle(fontSize: 11.5),
                            ),
                          ),
                      ],
                    ),
                  ],
                ),
              );
            }

            if (type == 'editable_list') {
              final listType = p['listType'] as String? ?? 'files_and_urls';
              final allowFiles = listType != 'strings';
              final allowUrls = listType != 'files';
              final rawList = (localVals[name] is List)
                  ? (localVals[name] as List)
                  : const [];
              final items = rawList
                  .map<Map<String, dynamic>>((e) {
                    if (e is Map) {
                      return {
                        'value': '${e['value'] ?? ''}',
                        'selected': e['selected'] == true,
                        'hidden': e['hidden'] == true,
                      };
                    }
                    return {
                      'value': '$e',
                      'selected': false,
                      'hidden': false,
                    };
                  })
                  .where((e) => (e['value'] as String).isNotEmpty)
                  .toList();

              final pickExts = name == 'playlist'
                  ? const [
                      'mp4',
                      'mkv',
                      'mov',
                      'webm',
                      'avi',
                      'ts',
                      'm2ts',
                      'flv',
                      'm4v',
                      '3gp',
                      'mp3',
                      'wav',
                      'aac',
                      'm4a',
                      'ogg',
                      'flac',
                      'm3u',
                      'm3u8',
                    ]
                  : const ['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp'];

              Future<void> saveItems(List<Map<String, dynamic>> next) async {
                setSheet(() => localVals[name] = next);
                await pushPatch({name: next});
              }

              return Container(
                key: ValueKey('editable-list-$name'),
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: palette.bgButton,
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: palette.borderStrong),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Icon(
                          Icons.playlist_play_rounded,
                          size: 18,
                          color: palette.primaryLight,
                        ),
                        const SizedBox(width: 6),
                        Expanded(
                          child: Text(
                            '$displayLabel (${items.length})',
                            style: TextStyle(
                              fontSize: 12.5,
                              fontWeight: FontWeight.w800,
                              color: palette.text,
                            ),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    Wrap(
                      spacing: 6,
                      runSpacing: 6,
                      children: [
                        if (allowFiles)
                          FilledButton.tonalIcon(
                            key: ValueKey('editable-list-add-file-$name'),
                            onPressed: enabled
                                ? () async {
                                    final picked = await bridge.pickFile(
                                      extensions: pickExts,
                                    );
                                    if (picked != null &&
                                        picked.path.isNotEmpty) {
                                      await saveItems([
                                        ...items,
                                        {
                                          'value': picked.path,
                                          'selected': false,
                                          'hidden': false,
                                        },
                                      ]);
                                    }
                                  }
                                : null,
                            icon: const Icon(Icons.video_file_rounded, size: 16),
                            label: Text(
                              tr('Agregar archivo'),
                              style: const TextStyle(fontSize: 11.5),
                            ),
                          ),
                        if (allowUrls)
                          OutlinedButton.icon(
                            key: ValueKey('editable-list-add-url-$name'),
                            onPressed: enabled
                                ? () async {
                                    final entered = await showDialog<String>(
                                      context: ctx,
                                      builder: (_) => ObsTextPromptDialog(
                                        title: listType == 'strings'
                                            ? tr('Agregar elemento')
                                            : tr('Agregar URL / Stream'),
                                        labelText: listType == 'strings'
                                            ? tr('Valor')
                                            : tr(
                                                'URL (rtsp://, https://...m3u8, rtmp://, srt://)',
                                              ),
                                        initialValue: '',
                                        confirmLabel: tr('Agregar'),
                                      ),
                                    );
                                    if (entered != null &&
                                        entered.trim().isNotEmpty) {
                                      await saveItems([
                                        ...items,
                                        {
                                          'value': entered.trim(),
                                          'selected': false,
                                          'hidden': false,
                                        },
                                      ]);
                                    }
                                  }
                                : null,
                            icon: const Icon(Icons.link_rounded, size: 16),
                            label: Text(
                              listType == 'strings'
                                  ? tr('Agregar')
                                  : tr('Agregar URL'),
                              style: const TextStyle(fontSize: 11.5),
                            ),
                          ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    if (items.isEmpty)
                      Text(
                        tr(
                          'Lista vacía. Agregá uno o más videos, audios o URLs (RTSP/HLS/RTMP/SRT).',
                        ),
                        style: TextStyle(
                          fontSize: 11.5,
                          color: palette.textMuted,
                        ),
                      )
                    else
                      for (int idx = 0; idx < items.length; idx++)
                        Builder(
                          builder: (_) {
                            final val = items[idx]['value'] as String;
                            final isUrl = val.contains('://');
                            final shortName = isUrl
                                ? val
                                : val.split('/').last;
                            return Container(
                              margin: const EdgeInsets.only(bottom: 5),
                              padding: const EdgeInsets.fromLTRB(8, 4, 2, 4),
                              decoration: BoxDecoration(
                                color: palette.bgBase,
                                borderRadius: BorderRadius.circular(6),
                                border: Border.all(color: palette.border),
                              ),
                              child: Row(
                                children: [
                                  Icon(
                                    isUrl
                                        ? Icons.public_rounded
                                        : Icons.movie_rounded,
                                    size: 15,
                                    color: palette.primaryLight,
                                  ),
                                  const SizedBox(width: 6),
                                  Expanded(
                                    child: Text(
                                      shortName,
                                      maxLines: 2,
                                      overflow: TextOverflow.ellipsis,
                                      style: TextStyle(
                                        fontSize: 11.5,
                                        color: palette.text,
                                      ),
                                    ),
                                  ),
                                  if (idx > 0)
                                    IconButton(
                                      visualDensity: VisualDensity.compact,
                                      tooltip: tr('Subir'),
                                      onPressed: enabled
                                          ? () {
                                              final next = [...items];
                                              final tmp = next[idx - 1];
                                              next[idx - 1] = next[idx];
                                              next[idx] = tmp;
                                              saveItems(next);
                                            }
                                          : null,
                                      icon: const Icon(
                                        Icons.arrow_upward_rounded,
                                        size: 15,
                                      ),
                                    ),
                                  if (idx + 1 < items.length)
                                    IconButton(
                                      visualDensity: VisualDensity.compact,
                                      tooltip: tr('Bajar'),
                                      onPressed: enabled
                                          ? () {
                                              final next = [...items];
                                              final tmp = next[idx + 1];
                                              next[idx + 1] = next[idx];
                                              next[idx] = tmp;
                                              saveItems(next);
                                            }
                                          : null,
                                      icon: const Icon(
                                        Icons.arrow_downward_rounded,
                                        size: 15,
                                      ),
                                    ),
                                  IconButton(
                                    visualDensity: VisualDensity.compact,
                                    tooltip: tr('Quitar'),
                                    onPressed: enabled
                                        ? () {
                                            final next = [...items]
                                              ..removeAt(idx);
                                            saveItems(next);
                                          }
                                        : null,
                                    icon: Icon(
                                      Icons.delete_outline_rounded,
                                      size: 16,
                                      color: palette.liveRed,
                                    ),
                                  ),
                                ],
                              ),
                            );
                          },
                        ),
                  ],
                ),
              );
            }

            if (type == 'button') {
              return SizedBox(
                width: double.infinity,
                child: OutlinedButton(
                  onPressed: enabled
                      ? () async {
                          final pendingPatch = <String, dynamic>{};
                          for (final e in textCtrls.entries) {
                            if ('${localVals[e.key] ?? ''}' != e.value.text) {
                              pendingPatch[e.key] = e.value.text;
                            }
                          }
                          if (pendingPatch.isNotEmpty) {
                            await bridge.updateProperties(
                              sourceName,
                              pendingPatch,
                              filterName: filterName,
                            );
                          }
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
                  child: Text(
                    displayLabel,
                    style: const TextStyle(fontSize: 12.5),
                  ),
                ),
              );
            }

            return Text(
              displayLabel,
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
                      ? tr('Propiedades · {name}', {'name': sourceName})
                      : tr('Filtro · {name}', {'name': filterName}),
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
              child: Text(tr('Listo')),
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
                                  tr(
                                    'Esta fuente/filtro no tiene propiedades editables.',
                                  ),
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
                                  tr(
                                    'Esta fuente/filtro no tiene propiedades editables.',
                                  ),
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
  var canPaste =
      (await bridge.filterAction({
        'action': 'filter_clipboard_status',
      }))['ok'] ==
      true;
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
              final err = result['error'] as String?;
              feedback = !ok
                  ? (err != null
                        ? trDynamic(err)
                        : tr('No se pudo aplicar el cambio'))
                  : action == 'copy_filter'
                  ? tr('Filtro copiado')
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
                          tr('Filtros · {name}', {'name': sourceName}),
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
                        tooltip: tr('Pegar filtro'),
                        onPressed: canPaste
                            ? () => filterCommand('paste_filter')
                            : null,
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
                                title: Text(
                                  tr('Agregar filtro'),
                                  style: const TextStyle(fontSize: 15),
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
                                          trDynamic(f.name),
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
                              'name': trDynamic(picked.name),
                            });
                            await reload();
                          }
                        },
                        icon: const Icon(Icons.add_rounded, size: 15),
                        label: Text(
                          tr('Filtro'),
                          style: const TextStyle(fontSize: 11.5),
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
                              tr('Esta fuente aún no tiene filtros.'),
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
                                      tooltip: tr('Ajustar filtro'),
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
                                      tooltip: tr('Acciones del filtro'),
                                      onSelected: (action) =>
                                          filterCommand(action, flt.name),
                                      itemBuilder: (_) => [
                                        PopupMenuItem(
                                          value: 'move_filter_up',
                                          child: Text(tr('Subir')),
                                        ),
                                        PopupMenuItem(
                                          value: 'move_filter_down',
                                          child: Text(tr('Bajar')),
                                        ),
                                        PopupMenuItem(
                                          value: 'copy_filter',
                                          child: Text(tr('Copiar')),
                                        ),
                                        PopupMenuItem(
                                          value: 'duplicate_filter',
                                          child: Text(tr('Duplicar')),
                                        ),
                                        PopupMenuItem(
                                          value: 'reset_filter',
                                          child: Text(
                                            tr('Restablecer valores'),
                                          ),
                                        ),
                                        PopupMenuItem(
                                          value: 'remove_filter',
                                          child: Text(tr('Eliminar')),
                                        ),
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
