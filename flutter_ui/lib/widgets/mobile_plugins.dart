// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../l10n/app_l10n.dart';

const _channel = MethodChannel('org.obsandroid.port/studio');

Future<void> showMobilePlugins(
  BuildContext context,
  List<String> scenes,
  List<String> audio,
) async {
  final state =
      await _channel.invokeMapMethod<String, dynamic>('mobilePluginState') ??
      {};
  if (!context.mounted) return;
  await showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    backgroundColor: const Color(0xff101825),
    builder: (context) => FractionallySizedBox(
      heightFactor: .91,
      child: Theme(
        data: ThemeData.dark(useMaterial3: true),
        child: _Controls(state: state, scenes: scenes, audio: audio),
      ),
    ),
  );
}

/// Embeddable mobile plugins & automation panel for the Producción drawer.
class MobilePluginsPanel extends StatefulWidget {
  const MobilePluginsPanel({
    super.key,
    required this.scenes,
    required this.audio,
  });

  final List<String> scenes;
  final List<String> audio;

  @override
  State<MobilePluginsPanel> createState() => _MobilePluginsPanelState();
}

class _MobilePluginsPanelState extends State<MobilePluginsPanel> {
  Map<String, dynamic>? _state;
  String? _loadError;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final state =
          await _channel.invokeMapMethod<String, dynamic>(
            'mobilePluginState',
          ) ??
          const <String, dynamic>{};
      if (mounted) {
        setState(() {
          _state = state;
          _loadError = null;
        });
      }
    } catch (_) {
      if (mounted) {
        setState(() {
          _state = const {'devices': <dynamic>[]};
          _loadError = tr('No se pudo cargar el estado de plugins locales.');
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = _state;
    if (state == null) {
      return const Center(child: CircularProgressIndicator(strokeWidth: 2));
    }
    return Column(
      children: [
        if (_loadError != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(12, 6, 12, 0),
            child: Text(
              _loadError!,
              style: const TextStyle(color: Colors.orangeAccent, fontSize: 12),
            ),
          ),
        Expanded(
          child: _Controls(
            state: state,
            scenes: widget.scenes,
            audio: widget.audio,
            embedded: true,
          ),
        ),
      ],
    );
  }
}

class _Controls extends StatefulWidget {
  const _Controls({
    required this.state,
    required this.scenes,
    required this.audio,
    this.embedded = false,
  });
  final Map<String, dynamic> state;
  final List<String> scenes, audio;
  final bool embedded;
  @override
  State<_Controls> createState() => _ControlsState();
}

class _ControlsState extends State<_Controls> {
  late final values = Map<String, dynamic>.from(widget.state)
    ..remove('devices')
    ..remove('connected');
  late final devices = {
    for (final d in (widget.state['devices'] as List? ?? const []))
      if (d is Map && d['key'] is String && d['label'] is String)
        d['key'] as String: d['label'] as String,
  };
  String get mode => values['mode'] ?? 'off';
  bool busy = false;
  String error = '';
  String notice = '';
  Widget choice(
    String key,
    String label,
    List<String> items, {
    Map<String, String>? names,
  }) {
    final options = items.toSet();
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: DropdownButtonFormField<String>(
        key: ValueKey(key),
        isExpanded: true,
        initialValue: options.contains(values[key]) ? values[key] : null,
        decoration: InputDecoration(
          labelText: label,
          border: const OutlineInputBorder(),
        ),
        items: [
          for (final item in options)
            DropdownMenuItem(
              value: item,
              child: Text(
                names?[item] ?? item,
                overflow: TextOverflow.ellipsis,
              ),
            ),
        ],
        onChanged: (s) => setState(() => values[key] = s),
      ),
    );
  }

  Widget toggle(String key, String title, String detail) => SwitchListTile(
    contentPadding: EdgeInsets.zero,
    title: Text(title),
    subtitle: Text(detail),
    value: values[key] == true,
    onChanged: (v) => setState(() => values[key] = v),
  );
  Widget number(String key, String label, int initial, int min, int max) =>
      TextFormField(
        key: ValueKey(key),
        decoration: InputDecoration(labelText: label),
        initialValue: '${values[key] ?? initial}',
        keyboardType: TextInputType.number,
        inputFormatters: [FilteringTextInputFormatter.digitsOnly],
        onChanged: (s) => values[key] = int.tryParse(s) ?? -1,
      );
  Future<void> apply() async {
    if (busy) return;
    setState(() {
      busy = true;
      error = '';
    });
    try {
      if (mode != 'off' &&
          (!widget.scenes.contains(values['sceneA']) ||
              !widget.scenes.contains(values['sceneB']) ||
              values['sceneA'] == values['sceneB'])) {
        throw tr('Elige dos escenas diferentes.');
      }
      if (mode == 'voice' &&
          (!widget.audio.contains(values['inputA']) ||
              !widget.audio.contains(values['inputB']) ||
              values['inputA'] == values['inputB'])) {
        throw tr('Elige dos canales de audio diferentes.');
      }
      if (mode == 'midi') {
        int a = values['keyA'] ?? 60, b = values['keyB'] ?? 62;
        if (!devices.containsKey(values['device'])) {
          throw tr('Conecta un dispositivo MIDI y selecciona el puerto.');
        }
        if (a == b || a < 0 || b < 0 || a > 127 || b > 127) {
          throw tr('Usa dos números distintos entre 0 y 127.');
        }
      }
      if (mode == 'timer' &&
          ((values['seconds'] ?? 15) < 3 || (values['seconds'] ?? 15) > 3600)) {
        throw tr('Usa entre 3 y 3600 segundos.');
      }
      await _channel.invokeMethod('mobilePluginApply', {'config': values});
      if (!mounted) return;
      if (widget.embedded) {
        setState(() {
          busy = false;
          notice = tr('Configuración aplicada a esta sesión.');
        });
      } else {
        Navigator.pop(context);
      }
    } catch (e) {
      if (mounted) {
        setState(() {
          busy = false;
          error = e is PlatformException
              ? trDynamic(e.message ?? e.code)
              : '$e';
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final modes = {
      'off': tr('Desactivado'),
      'timer': tr('Temporizador'),
      'voice': tr('Por nivel de voz'),
      'midi': tr('MIDI'),
    };
    return Padding(
      padding: EdgeInsets.fromLTRB(
        widget.embedded ? 12 : 18,
        widget.embedded ? 8 : 12,
        widget.embedded ? 12 : 18,
        MediaQuery.viewInsetsOf(context).bottom + 12,
      ),
      child: Column(
        children: [
          if (!widget.embedded)
            Row(
              children: [
                Expanded(
                  child: Text(
                    tr('Plugins y automatización'),
                    style: const TextStyle(
                      fontSize: 19,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ),
                IconButton(
                  onPressed: () => Navigator.pop(context),
                  icon: const Icon(Icons.close),
                ),
              ],
            ),
          Expanded(
            child: ListView(
              children: [
                Text(
                  tr(
                    'El director cambia la escena al aire. Se apaga al cerrar el estudio.',
                  ),
                ),
                choice(
                  'mode',
                  tr('Director móvil'),
                  modes.keys.toList(),
                  names: modes,
                ),
                if (mode != 'off') ...[
                  choice('sceneA', tr('Escena A'), widget.scenes),
                  choice('sceneB', tr('Escena B'), widget.scenes),
                ],
                if (mode == 'timer')
                  number(
                    'seconds',
                    tr('Alternar cada 3–3600 segundos'),
                    15,
                    3,
                    3600,
                  ),
                if (mode == 'voice') ...[
                  Text(
                    tr(
                      'Usa dos micrófonos activos. El cambio requiere voz sostenida y una diferencia de 5 dB.',
                    ),
                  ),
                  choice('inputA', tr('Micrófono A'), widget.audio),
                  choice('inputB', tr('Micrófono B'), widget.audio),
                ],
                if (mode == 'midi') ...[
                  if (devices.isEmpty)
                    Text(
                      tr(
                        'Conecta un controlador MIDI y vuelve a abrir el panel.',
                      ),
                    ),
                  choice(
                    'device',
                    tr('Puerto MIDI'),
                    devices.keys.toList(),
                    names: devices,
                  ),
                  Text(tr('Nota, programa o control MIDI (0–127).')),
                  Row(
                    children: [
                      Expanded(child: number('keyA', 'A', 60, 0, 127)),
                      const SizedBox(width: 12),
                      Expanded(child: number('keyB', 'B', 62, 0, 127)),
                    ],
                  ),
                ],
                toggle(
                  'alerts',
                  tr('Avisos térmicos'),
                  tr(
                    'Avisa al subir el riesgo térmico sin modificar el bitrate.',
                  ),
                ),
                toggle(
                  'reconnect',
                  tr('Reconexión rápida SRT y RIST'),
                  tr(
                    'Reintenta una salida interrumpida cuando Android recupera la red.',
                  ),
                ),
                const Divider(),
                ListTile(
                  contentPadding: EdgeInsets.zero,
                  leading: const Icon(Icons.closed_caption_outlined),
                  title: Text(tr('LocalVocal')),
                  subtitle: Text(
                    tr(
                      'Crea una fuente Texto. En Filtros del micrófono agrega LocalVocal y elige esa fuente como destino.',
                    ),
                  ),
                ),
                ListTile(
                  contentPadding: EdgeInsets.zero,
                  leading: const Icon(Icons.tune),
                  title: Text(tr('Shader y monitor de audio')),
                  subtitle: Text(
                    tr(
                      'Agrega Filtro Shader GPU a una fuente de video o Monitor de Audio a una fuente de sonido.',
                    ),
                  ),
                ),
                ListTile(
                  contentPadding: EdgeInsets.zero,
                  leading: const Icon(Icons.router_outlined),
                  title: Text(tr('Red y macros')),
                  subtitle: Text(
                    tr(
                      'SRTLA está en Herramientas de producción → Salidas. En Qt, abre Herramientas para las macros avanzadas y la salida OMT. Requiere módulos incluidos en la APK.',
                    ),
                  ),
                ),
              ],
            ),
          ),
          if (error.isNotEmpty)
            Text(error, style: const TextStyle(color: Colors.orangeAccent)),
          if (notice.isNotEmpty)
            Text(notice, style: const TextStyle(color: Color(0xFF66BB6A))),
          SizedBox(
            width: double.infinity,
            child: FilledButton(
              onPressed: busy ? null : apply,
              child: Text(tr('Aplicar a esta sesión')),
            ),
          ),
        ],
      ),
    );
  }
}
