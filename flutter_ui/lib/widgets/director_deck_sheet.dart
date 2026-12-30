// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';

class DirectorDeckSheet extends StatelessWidget {
  final ObsThemePalette palette;
  final ObsStudioState state;
  final ValueChanged<String> onSelectScene;
  final VoidCallback onTransition;
  final VoidCallback onToggleStudioMode;
  final VoidCallback onToggleStream;
  final VoidCallback onToggleRecord;
  final void Function(String name, bool muted) onToggleMute;
  final VoidCallback onOpenWebRemoteQr;

  const DirectorDeckSheet({
    super.key,
    required this.palette,
    required this.state,
    required this.onSelectScene,
    required this.onTransition,
    required this.onToggleStudioMode,
    required this.onToggleStream,
    required this.onToggleRecord,
    required this.onToggleMute,
    required this.onOpenWebRemoteQr,
  });

  @override
  Widget build(BuildContext context) {
    final p = palette;
    final maxH = MediaQuery.of(context).size.height * 0.88;
    final isWide = MediaQuery.of(context).size.width >= 600;

    return Container(
      constraints: BoxConstraints(maxHeight: maxH),
      decoration: BoxDecoration(
        color: p.bgWindow,
        borderRadius: const BorderRadius.vertical(top: Radius.circular(14)),
        border: Border(top: BorderSide(color: p.border)),
      ),
      child: SafeArea(
        top: false,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(14, 10, 8, 8),
              child: Row(
                children: [
                  Icon(Icons.grid_view_rounded, size: 18, color: p.primaryLight),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          tr('Director Deck en Vivo'),
                          style: TextStyle(
                            color: p.text,
                            fontSize: 15,
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                        Text(
                          '${state.fps.toStringAsFixed(0)} FPS'
                          '${state.tempC > 0 ? ' · ${state.tempC.toStringAsFixed(1)} °C' : ''}'
                          '${state.battery >= 0 ? ' · ${state.battery}%' : ''}'
                          '${state.ramMb > 0 ? ' · ${state.ramMb} MB' : ''}',
                          style: TextStyle(color: p.textMuted, fontSize: 11),
                        ),
                      ],
                    ),
                  ),
                  TextButton.icon(
                    onPressed: onOpenWebRemoteQr,
                    icon: Icon(Icons.qr_code_2_rounded, size: 16, color: p.primaryLight),
                    label: Text(
                      'WS v5 :4455',
                      style: TextStyle(
                        color: p.primaryLight,
                        fontSize: 11,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                  IconButton(
                    tooltip: tr('Cerrar'),
                    onPressed: () => Navigator.of(context).pop(),
                    icon: Icon(Icons.close_rounded, color: p.textMuted),
                  ),
                ],
              ),
            ),
            Divider(height: 1, color: p.border),
            Flexible(
              child: SingleChildScrollView(
                padding: const EdgeInsets.all(12),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    // Primary live action row
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      children: [
                        _actionTile(
                          label: state.streaming
                              ? tr('DETENER EN VIVO')
                              : tr('TRANSMITIR'),
                          icon: Icons.sensors_rounded,
                          bg: state.streaming ? const Color(0xFFDC2626) : p.bgButton,
                          fg: state.streaming ? Colors.white : p.text,
                          borderColor: state.streaming ? const Color(0xFFEF4444) : p.border,
                          onTap: onToggleStream,
                        ),
                        _actionTile(
                          label: state.recording
                              ? tr('DETENER GRAB.')
                              : tr('GRABAR'),
                          icon: Icons.fiber_manual_record_rounded,
                          bg: state.recording ? const Color(0xFFD97706) : p.bgButton,
                          fg: state.recording ? Colors.white : p.text,
                          borderColor: state.recording ? const Color(0xFFF59E0B) : p.border,
                          onTap: onToggleRecord,
                        ),
                        _actionTile(
                          label: state.studioMode
                              ? tr('ESTUDIO: ON')
                              : tr('ESTUDIO: OFF'),
                          icon: Icons.view_column_rounded,
                          bg: state.studioMode ? p.primary : p.bgButton,
                          fg: state.studioMode ? Colors.white : p.text,
                          borderColor: state.studioMode ? p.primaryLight : p.border,
                          onTap: onToggleStudioMode,
                        ),
                        if (state.studioMode)
                          _actionTile(
                            label: tr('TRANSICIÓN'),
                            icon: Icons.swap_horiz_rounded,
                            bg: const Color(0xFF16A34A),
                            fg: Colors.white,
                            borderColor: const Color(0xFF22C55E),
                            onTap: onTransition,
                          ),
                      ],
                    ),
                    const SizedBox(height: 14),
                    Text(
                      tr('ESCENAS ({count})', {'count': state.scenes.length}),
                      style: TextStyle(
                        color: p.textMuted,
                        fontSize: 11,
                        fontWeight: FontWeight.w700,
                        letterSpacing: 0.6,
                      ),
                    ),
                    const SizedBox(height: 8),
                    if (state.scenes.isEmpty)
                      Padding(
                        padding: const EdgeInsets.symmetric(vertical: 16),
                        child: Text(
                          tr('No hay escenas disponibles.'),
                          textAlign: TextAlign.center,
                          style: TextStyle(color: p.textMuted, fontSize: 12),
                        ),
                      )
                    else
                      GridView.builder(
                        shrinkWrap: true,
                        physics: const NeverScrollableScrollPhysics(),
                        itemCount: state.scenes.length,
                        gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                          crossAxisCount: isWide ? 4 : 2,
                          mainAxisSpacing: 8,
                          crossAxisSpacing: 8,
                          childAspectRatio: 2.35,
                        ),
                        itemBuilder: (context, idx) {
                          final scene = state.scenes[idx];
                          final isProgram = scene == state.activeScene;
                          final isPreview = state.studioMode && scene == state.previewScene;
                          final Color bg = isProgram
                              ? const Color(0xFF14532D)
                              : isPreview
                                  ? const Color(0xFF78350F)
                                  : p.bgButton;
                          final Color border = isProgram
                              ? const Color(0xFF22C55E)
                              : isPreview
                                  ? const Color(0xFFF59E0B)
                                  : p.border;
                          return Material(
                            color: bg,
                            borderRadius: BorderRadius.circular(8),
                            child: InkWell(
                              borderRadius: BorderRadius.circular(8),
                              onTap: () => onSelectScene(scene),
                              child: Container(
                                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
                                decoration: BoxDecoration(
                                  borderRadius: BorderRadius.circular(8),
                                  border: Border.all(color: border, width: isProgram || isPreview ? 1.6 : 1),
                                ),
                                child: Column(
                                  mainAxisAlignment: MainAxisAlignment.center,
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Text(
                                      scene,
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: TextStyle(
                                        color: isProgram || isPreview ? Colors.white : p.text,
                                        fontSize: 13,
                                        fontWeight: FontWeight.w700,
                                      ),
                                    ),
                                    if (isProgram || isPreview)
                                      Text(
                                        isProgram
                                            ? tr('PROGRAMA')
                                            : tr('VISTA PREVIA'),
                                        style: TextStyle(
                                          color: isProgram
                                              ? const Color(0xFF86EFAC)
                                              : const Color(0xFFFDE68A),
                                          fontSize: 9.5,
                                          fontWeight: FontWeight.w800,
                                        ),
                                      ),
                                  ],
                                ),
                              ),
                            ),
                          );
                        },
                      ),
                    if (state.audio.isNotEmpty) ...[
                      const SizedBox(height: 14),
                      Text(
                        tr('AUDIO RÁPIDO'),
                        style: TextStyle(
                          color: p.textMuted,
                          fontSize: 11,
                          fontWeight: FontWeight.w700,
                          letterSpacing: 0.6,
                        ),
                      ),
                      const SizedBox(height: 8),
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: [
                          for (final ch in state.audio)
                            ActionChip(
                              avatar: Icon(
                                ch.muted ? Icons.volume_off_rounded : Icons.volume_up_rounded,
                                size: 16,
                                color: ch.muted ? const Color(0xFFEF4444) : const Color(0xFF22C55E),
                              ),
                              backgroundColor: p.bgButton,
                              side: BorderSide(
                                color: ch.muted ? const Color(0xFFEF4444) : p.border,
                              ),
                              label: Text(
                                ch.muted
                                    ? tr('{name} (MUTE)', {'name': ch.name})
                                    : ch.name,
                                style: TextStyle(color: p.text, fontSize: 12),
                              ),
                              onPressed: () => onToggleMute(ch.name, !ch.muted),
                            ),
                        ],
                      ),
                    ],
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _actionTile({
    required String label,
    required IconData icon,
    required Color bg,
    required Color fg,
    required Color borderColor,
    required VoidCallback onTap,
  }) {
    return Material(
      color: bg,
      borderRadius: BorderRadius.circular(8),
      child: InkWell(
        borderRadius: BorderRadius.circular(8),
        onTap: onTap,
        child: Container(
          constraints: const BoxConstraints(minHeight: 48, minWidth: 118),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(8),
            border: Border.all(color: borderColor),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(icon, size: 17, color: fg),
              const SizedBox(width: 6),
              Text(
                label,
                style: TextStyle(color: fg, fontSize: 11.5, fontWeight: FontWeight.w800),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
