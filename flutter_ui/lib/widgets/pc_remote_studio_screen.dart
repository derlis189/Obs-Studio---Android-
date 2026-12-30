// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';

/// Compact Connect / Disconnect dialog for OBS Studio PC (obs-websocket v5).
/// When connected, PC scenes, sources, audio mixer, Studio Mode, filters (common + PC plugins),
/// and settings appear directly inside Android OBS Studio's own native UI.
Future<bool?> showPcRemoteConnectDialog({
  required BuildContext context,
  required ObsBridge bridge,
  required ObsThemePalette palette,
  required ObsStudioState state,
}) {
  return showDialog<bool>(
    context: context,
    builder: (ctx) => _PcRemoteConnectDialog(
      bridge: bridge,
      palette: palette,
      initialConnected: state.pcRemoteMode,
      connectedHost: state.pcRemoteHost,
      connectedPort: state.pcRemotePort,
      connectedVersion: state.pcObsVersion,
    ),
  );
}

class _PcRemoteConnectDialog extends StatefulWidget {
  final ObsBridge bridge;
  final ObsThemePalette palette;
  final bool initialConnected;
  final String connectedHost;
  final int connectedPort;
  final String connectedVersion;

  const _PcRemoteConnectDialog({
    required this.bridge,
    required this.palette,
    required this.initialConnected,
    required this.connectedHost,
    required this.connectedPort,
    required this.connectedVersion,
  });

  @override
  State<_PcRemoteConnectDialog> createState() => _PcRemoteConnectDialogState();
}

class _PcRemoteConnectDialogState extends State<_PcRemoteConnectDialog> {
  final _hostCtrl = TextEditingController();
  final _portCtrl = TextEditingController(text: '4455');
  final _passCtrl = TextEditingController();
  bool _obscure = true;
  bool _busy = false;
  String _error = '';
  List<String> _recent = const [];

  ObsThemePalette get _p => widget.palette;

  @override
  void initState() {
    super.initState();
    _loadSaved();
  }

  Future<void> _loadSaved() async {
    final cfg = await widget.bridge.pcRemoteGetSavedConfig();
    if (!mounted) return;
    final h = (cfg['host'] as String?) ?? widget.connectedHost;
    final p = (cfg['port'] as num?)?.toInt() ?? widget.connectedPort;
    final pw = (cfg['password'] as String?) ?? '';
    final rec = ((cfg['recent'] as List?) ?? const [])
        .map((e) => e.toString())
        .where((e) => e.isNotEmpty)
        .toList();
    setState(() {
      if (h.isNotEmpty) _hostCtrl.text = h;
      _portCtrl.text = (p > 0 ? p : 4455).toString();
      _passCtrl.text = pw;
      _recent = rec;
    });
  }

  @override
  void dispose() {
    _hostCtrl.dispose();
    _portCtrl.dispose();
    _passCtrl.dispose();
    super.dispose();
  }

  Future<void> _connect() async {
    final host = _hostCtrl.text.trim();
    final port = int.tryParse(_portCtrl.text.trim()) ?? 4455;
    if (host.isEmpty) {
      setState(() => _error = tr('Ingresá la IP de tu PC (ej. 192.168.1.50).'));
      return;
    }
    setState(() {
      _busy = true;
      _error = '';
    });
    final res = await widget.bridge.pcRemoteConnect(
      host: host,
      port: port,
      password: _passCtrl.text,
    );
    if (!mounted) return;
    if (res['ok'] == true) {
      Navigator.of(context).pop(true);
    } else {
      final rawErr = res['error'] as String?;
      setState(() {
        _busy = false;
        _error = rawErr != null
            ? trDynamic(rawErr)
            : tr('No se pudo conectar al OBS Studio del PC.');
      });
    }
  }

  Future<void> _disconnect() async {
    setState(() {
      _busy = true;
      _error = '';
    });
    await widget.bridge.pcRemoteDisconnect();
    if (!mounted) return;
    Navigator.of(context).pop(false);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      scrollable: true,
      backgroundColor: _p.bgBase,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(10),
        side: BorderSide(color: _p.borderStrong),
      ),
      title: Row(
        children: [
          Icon(
            Icons.desktop_windows_rounded,
            size: 20,
            color: widget.initialConnected ? _p.activeGreen : _p.primaryLight,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              widget.initialConnected
                  ? tr('Conectado a OBS de PC')
                  : tr('Conectar a OBS Studio de PC'),
              style: TextStyle(
                fontSize: 15,
                fontWeight: FontWeight.w800,
                color: _p.text,
              ),
            ),
          ),
        ],
      ),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            widget.initialConnected
                ? tr(
                    'Las escenas, fuentes, mezclador de audio, modo estudio, filtros y ajustes de tu OBS de PC ({endpoint}) están integrados directamente en esta pantalla.',
                    {
                      'endpoint':
                          '${widget.connectedHost}:${widget.connectedPort}${widget.connectedVersion.isNotEmpty ? " · OBS ${widget.connectedVersion}" : ""}',
                    },
                  )
                : tr(
                    'Al conectarte, las escenas, fuentes, mezclador de audio, modo estudio, filtros (comunes y de PC) y ajustes de tu OBS de PC aparecerán directamente dentro de OBS Studio en tu celular.',
                  ),
            style: TextStyle(fontSize: 12, color: _p.textMuted, height: 1.35),
          ),
          const SizedBox(height: 12),
          if (!widget.initialConnected) ...[
            Container(
              padding: const EdgeInsets.all(9),
              decoration: BoxDecoration(
                color: _p.bgWindow,
                borderRadius: BorderRadius.circular(6),
                border: Border.all(color: _p.border),
              ),
              child: Text(
                tr(
                  'En el PC: OBS Studio → Herramientas → Ajustes del servidor WebSocket → Habilitar servidor WebSocket (puerto 4455).',
                ),
                style: TextStyle(fontSize: 11.5, color: _p.textMuted),
              ),
            ),
            const SizedBox(height: 10),
          ],
          if (_recent.isNotEmpty) ...[
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                for (final entry in _recent)
                  ActionChip(
                    visualDensity: VisualDensity.compact,
                    label: Text(entry, style: const TextStyle(fontSize: 11.5)),
                    onPressed: _busy
                        ? null
                        : () {
                            final idx = entry.lastIndexOf(':');
                            if (idx > 0) {
                              _hostCtrl.text = entry.substring(0, idx);
                              _portCtrl.text = entry.substring(idx + 1);
                            } else {
                              _hostCtrl.text = entry;
                            }
                          },
                  ),
              ],
            ),
            const SizedBox(height: 10),
          ],
          Row(
            children: [
              Expanded(
                flex: 3,
                child: TextField(
                  controller: _hostCtrl,
                  enabled: !_busy,
                  keyboardType: TextInputType.url,
                  decoration: InputDecoration(
                    labelText: tr('IP o host del PC'),
                    hintText: '192.168.1.50',
                    isDense: true,
                    border: const OutlineInputBorder(),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                flex: 1,
                child: TextField(
                  controller: _portCtrl,
                  enabled: !_busy,
                  keyboardType: TextInputType.number,
                  decoration: InputDecoration(
                    labelText: tr('Puerto'),
                    isDense: true,
                    border: const OutlineInputBorder(),
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          TextField(
            controller: _passCtrl,
            enabled: !_busy,
            obscureText: _obscure,
            decoration: InputDecoration(
              labelText: tr('Contraseña WebSocket (opcional)'),
              isDense: true,
              border: const OutlineInputBorder(),
              suffixIcon: IconButton(
                icon: Icon(
                  _obscure
                      ? Icons.visibility_rounded
                      : Icons.visibility_off_rounded,
                  size: 18,
                ),
                onPressed: () => setState(() => _obscure = !_obscure),
              ),
            ),
            onSubmitted: (_) => _connect(),
          ),
          if (_error.isNotEmpty) ...[
            const SizedBox(height: 10),
            Container(
              padding: const EdgeInsets.all(8),
              decoration: BoxDecoration(
                color: _p.liveRed.withValues(alpha: 0.16),
                borderRadius: BorderRadius.circular(6),
                border: Border.all(color: _p.liveRed),
              ),
              child: Text(
                _error,
                style: TextStyle(fontSize: 11.5, color: _p.text),
              ),
            ),
          ],
        ],
      ),
      actions: [
        if (widget.initialConnected)
          OutlinedButton.icon(
            style: OutlinedButton.styleFrom(
              foregroundColor: _p.liveRed,
              side: BorderSide(color: _p.liveRed),
            ),
            onPressed: _busy ? null : _disconnect,
            icon: const Icon(Icons.link_off_rounded, size: 16),
            label: Text(tr('Desconectar y volver al celular')),
          ),
        TextButton(
          onPressed: _busy ? null : () => Navigator.of(context).pop(),
          child: Text(tr('Cerrar')),
        ),
        FilledButton.icon(
          onPressed: _busy ? null : _connect,
          icon: _busy
              ? const SizedBox(
                  width: 14,
                  height: 14,
                  child: CircularProgressIndicator(
                    strokeWidth: 2,
                    color: Colors.white,
                  ),
                )
              : const Icon(Icons.link_rounded, size: 16),
          label: Text(
            widget.initialConnected ? tr('Reconectar') : tr('Conectar'),
          ),
        ),
      ],
    );
  }
}
