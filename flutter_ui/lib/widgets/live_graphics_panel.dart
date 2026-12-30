// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'dart:io' show File;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../l10n/app_l10n.dart';
import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';

/// Flutter controls for the graphics rendered by LiveGraphicsManager.
class LiveGraphicsPanel extends StatefulWidget {
  final ObsThemePalette palette;
  final int? singleSectionIndex;

  const LiveGraphicsPanel({
    super.key,
    required this.palette,
    this.singleSectionIndex,
  });

  @override
  State<LiveGraphicsPanel> createState() => _LiveGraphicsPanelState();
}

class _LiveGraphicsPanelState extends State<LiveGraphicsPanel>
    with SingleTickerProviderStateMixin {
  final ObsBridge _bridge = ObsBridge();
  late final TabController _tabs;
  Timer? _refreshTimer;
  Map<String, dynamic> _graphics = const {};
  List<String> _books = const [];
  List<Map<String, dynamic>> _searchResults = const [];
  bool _loading = true;
  bool _busy = false;
  bool _importingBible = false;
  String _error = '';
  String _bibleNotice = '';
  int _selectedBook = 42;

  final _homeName = TextEditingController();
  final _awayName = TextEditingController();
  final _league = TextEditingController();
  final _period = TextEditingController();
  final _badge = TextEditingController();
  final _lowerTitle = TextEditingController();
  final _lowerSubtitle = TextEditingController();
  final _timerLabel = TextEditingController();
  final _timerMinutes = TextEditingController();
  final _bibleSearch = TextEditingController();
  final _bibleChapter = TextEditingController();
  final _bibleVerse = TextEditingController();
  final _bibleVerseEnd = TextEditingController();
  final _atBadge = TextEditingController();
  final _atTitle = TextEditingController();
  final _atSubtitle = TextEditingController();

  ObsThemePalette get _p => widget.palette;
  Map<String, dynamic> _group(String key) {
    final value = _graphics[key];
    return value is Map ? Map<String, dynamic>.from(value) : const {};
  }

  @override
  void initState() {
    super.initState();
    _tabs = TabController(length: 5, vsync: this);
    _loadBooks();
    _refresh(syncFields: true);
  }

  void _syncRefreshTimer() {
    final sb = _group('scoreboard');
    final tm = _group('timer');
    final activeClock =
        (sb['clockRunning'] == true) || (tm['running'] == true);
    if (activeClock && _refreshTimer == null) {
      _refreshTimer = Timer.periodic(
        const Duration(seconds: 1),
        (_) => _refresh(),
      );
    } else if (!activeClock && _refreshTimer != null) {
      _refreshTimer?.cancel();
      _refreshTimer = null;
    }
  }

  @override
  void dispose() {
    _refreshTimer?.cancel();
    _tabs.dispose();
    for (final controller in [
      _homeName,
      _awayName,
      _league,
      _period,
      _badge,
      _lowerTitle,
      _lowerSubtitle,
      _timerLabel,
      _timerMinutes,
      _bibleSearch,
      _bibleChapter,
      _bibleVerse,
      _bibleVerseEnd,
      _atBadge,
      _atTitle,
      _atSubtitle,
    ]) {
      controller.dispose();
    }
    super.dispose();
  }

  Future<void> _loadBooks() async {
    final books = await _bridge.getGraphicsBibleBooks();
    if (mounted && books.isNotEmpty) setState(() => _books = books);
  }

  void _syncFields() {
    final sb = _group('scoreboard');
    final lt = _group('lowerthird');
    final tm = _group('timer');
    final bb = _group('bible');
    _homeName.text = (sb['homeName'] as String?) ?? tr('LOCAL');
    _awayName.text = (sb['awayName'] as String?) ?? tr('VISITA');
    _league.text = (sb['league'] as String?) ?? '';
    _period.text = (sb['period'] as String?) ?? tr('1T');
    _badge.text = (lt['badge'] as String?) ?? '';
    _lowerTitle.text = (lt['title'] as String?) ?? '';
    _lowerSubtitle.text = (lt['subtitle'] as String?) ?? '';
    _timerLabel.text = (tm['label'] as String?) ?? '';
    _timerMinutes.text = (((tm['durationSec'] as num?)?.toInt() ?? 300) / 60)
        .ceil()
        .toString();
    _selectedBook = ((bb['book'] as num?)?.toInt() ?? 42).clamp(0, 72).toInt();
    _bibleChapter.text = ((bb['chapter'] as num?)?.toInt() ?? 1).toString();
    _bibleVerse.text = ((bb['verse'] as num?)?.toInt() ?? 1).toString();
    _bibleVerseEnd.text = ((bb['verseEnd'] as num?)?.toInt() ?? 1).toString();
    final at = _group('advancedTitle');
    _atBadge.text = (at['badge'] as String?) ?? tr('EN VIVO');
    _atTitle.text = (at['title'] as String?) ?? '';
    _atSubtitle.text = (at['subtitle'] as String?) ?? '';
  }

  Future<void> _refresh({bool syncFields = false}) async {
    if (_busy) return;
    _busy = true;
    final state = await _bridge.getGraphicsState();
    if (mounted && state.isNotEmpty) {
      setState(() {
        _graphics = state;
        _loading = false;
        _error = '';
      });
      if (syncFields) _syncFields();
      _syncRefreshTimer();
    } else if (mounted) {
      setState(() {
        _loading = false;
        _error = tr('No se pudo leer el estado de los gráficos.');
      });
    }
    _busy = false;
  }

  Future<void> _act(
    Map<String, dynamic> action, {
    bool syncFields = false,
  }) async {
    final result = await _bridge.executeGraphicsAction(action);
    if (!mounted) return;
    final state = result['graphics'];
    if (result['ok'] != true || state is! Map) {
      setState(() => _error = tr('No se pudo aplicar el control.'));
      return;
    }
    setState(() {
      _graphics = Map<String, dynamic>.from(state);
      _error = '';
    });
    if (syncFields) _syncFields();
  }

  Future<void> _searchBible() async {
    final query = _bibleSearch.text.trim();
    if (query.isEmpty) return;
    setState(() => _error = '');
    final results = await _bridge.searchGraphicsBible(query);
    if (mounted) setState(() => _searchResults = results);
  }

  Future<void> _pickTeamLogo(String side) async {
    final path = await _bridge.pickGraphicsLogo();
    if (!mounted || path == null || path.isEmpty) return;
    final logoKey = side == 'home' ? 'homeLogo' : 'awayLogo';
    await _act({'action': 'sb_update', logoKey: path});
  }

  int _number(TextEditingController controller, int fallback) =>
      int.tryParse(controller.text.trim()) ?? fallback;

  Widget _field(
    String label,
    TextEditingController controller, {
    double width = 160,
    TextInputType? keyboardType,
    List<TextInputFormatter>? inputFormatters,
  }) {
    return SizedBox(
      width: width,
      child: TextField(
        controller: controller,
        keyboardType: keyboardType,
        inputFormatters: inputFormatters,
        style: TextStyle(color: _p.text, fontSize: 13),
        decoration: InputDecoration(
          labelText: label,
          isDense: true,
          filled: true,
          fillColor: _p.bgWindow,
          contentPadding: const EdgeInsets.symmetric(
            horizontal: 10,
            vertical: 10,
          ),
          border: OutlineInputBorder(
            borderRadius: BorderRadius.circular(6),
            borderSide: BorderSide(color: _p.borderStrong),
          ),
          enabledBorder: OutlineInputBorder(
            borderRadius: BorderRadius.circular(6),
            borderSide: BorderSide(color: _p.borderStrong),
          ),
        ),
      ),
    );
  }

  Widget _actions(List<Widget> children) =>
      Wrap(spacing: 7, runSpacing: 7, children: children);

  Widget _button(
    String label,
    IconData icon,
    VoidCallback onPressed, {
    bool primary = false,
  }) {
    if (primary) {
      return FilledButton.icon(
        onPressed: onPressed,
        icon: Icon(icon, size: 16),
        label: Text(label),
      );
    }
    return OutlinedButton.icon(
      onPressed: onPressed,
      icon: Icon(icon, size: 16),
      label: Text(label),
    );
  }

  Widget _section(String title, {Widget? trailing, required Widget child}) {
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.fromLTRB(8, 8, 8, 0),
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: _p.bgBase,
        border: Border.all(color: _p.border),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  title,
                  style: TextStyle(color: _p.text, fontWeight: FontWeight.w700),
                ),
              ),
              trailing ?? const SizedBox.shrink(),
            ],
          ),
          const SizedBox(height: 9),
          child,
        ],
      ),
    );
  }

  Widget _scroll(Widget child) => SingleChildScrollView(
    padding: const EdgeInsets.only(bottom: 10),
    child: child,
  );

  Widget _scoreboardPanel() {
    final sb = _group('scoreboard');
    final home = (sb['homeScore'] as num?)?.toInt() ?? 0;
    final away = (sb['awayScore'] as num?)?.toInt() ?? 0;
    final running = sb['clockRunning'] == true;
    final visible = sb['visible'] != false;
    return _scroll(
      Column(
        children: [
          _section(
            tr('Marcador en vivo'),
            trailing: TextButton.icon(
              onPressed: () =>
                  _act({'action': 'sb_update', 'visible': !visible}),
              icon: Icon(
                visible ? Icons.visibility_off : Icons.visibility,
                size: 16,
              ),
              label: Text(visible ? tr('Ocultar') : tr('Mostrar')),
            ),
            child: Column(
              children: [
                Text(
                  '${sb['clockText'] ?? '00:00'}  ·  ${sb['period'] ?? tr('1T')}',
                  style: TextStyle(
                    color: _p.primaryLight,
                    fontSize: 17,
                    fontWeight: FontWeight.w700,
                  ),
                ),
                const SizedBox(height: 8),
                _actions([
                  _field(tr('Equipo local'), _homeName, width: 150),
                  _field(tr('Equipo visita'), _awayName, width: 150),
                  _field(tr('Torneo'), _league, width: 140),
                  _field(tr('Periodo'), _period, width: 92),
                ]),
                const SizedBox(height: 8),
                _actions([
                  _teamLogoControl(
                    tr('Local'),
                    'home',
                    sb['homeLogo'] as String?,
                  ),
                  _teamLogoControl(
                    tr('Visita'),
                    'away',
                    sb['awayLogo'] as String?,
                  ),
                ]),
                const SizedBox(height: 9),
                _actions([
                  _scoreControl(
                    tr('Local'),
                    home,
                    (delta) => _act({
                      'action': 'sb_score',
                      'side': 'home',
                      'delta': delta,
                    }),
                  ),
                  _scoreControl(
                    tr('Visita'),
                    away,
                    (delta) => _act({
                      'action': 'sb_score',
                      'side': 'away',
                      'delta': delta,
                    }),
                  ),
                ]),
                const SizedBox(height: 9),
                _actions([
                  _button(
                    tr('Aplicar nombres'),
                    Icons.save_rounded,
                    () => _act({
                      'action': 'sb_update',
                      'homeName': _homeName.text.trim(),
                      'awayName': _awayName.text.trim(),
                      'league': _league.text.trim(),
                      'period': _period.text.trim(),
                    }),
                    primary: true,
                  ),
                  _button(
                    running ? tr('Pausar reloj') : tr('Iniciar reloj'),
                    running ? Icons.pause_rounded : Icons.play_arrow_rounded,
                    () => _act({'action': 'sb_clock', 'op': 'toggle'}),
                  ),
                  _button(
                    tr('Reiniciar reloj'),
                    Icons.restart_alt_rounded,
                    () => _act({'action': 'sb_clock', 'op': 'reset'}),
                  ),
                  _button(
                    tr('Reset 0–0'),
                    Icons.refresh_rounded,
                    () => _act({'action': 'sb_reset'}),
                  ),
                ]),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _teamLogoControl(String team, String side, String? rawPath) {
    final path = rawPath?.trim() ?? '';
    final logoKey = side == 'home' ? 'homeLogo' : 'awayLogo';
    return Container(
      width: 218,
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 5),
      decoration: BoxDecoration(
        color: _p.bgWindow,
        border: Border.all(color: _p.border),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Row(
        children: [
          ClipRRect(
            borderRadius: BorderRadius.circular(5),
            child: Container(
              width: 48,
              height: 48,
              color: _p.bgBase,
              alignment: Alignment.center,
              child: path.isEmpty
                  ? Icon(Icons.shield_outlined, color: _p.textMuted, size: 27)
                  : Image.file(
                      File(path),
                      fit: BoxFit.contain,
                      cacheWidth: 144,
                      cacheHeight: 144,
                      errorBuilder: (_, _, _) => Icon(
                        Icons.broken_image_outlined,
                        color: _p.textMuted,
                        size: 25,
                      ),
                    ),
            ),
          ),
          const SizedBox(width: 7),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Text(
                  team,
                  style: TextStyle(color: _p.text, fontWeight: FontWeight.w700),
                ),
                Text(
                  path.isEmpty ? tr('Sin logo') : tr('Logo cargado'),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(color: _p.textMuted, fontSize: 10),
                ),
              ],
            ),
          ),
          IconButton(
            tooltip: tr('Elegir logo {team}', {'team': team}),
            visualDensity: VisualDensity.compact,
            onPressed: () => _pickTeamLogo(side),
            icon: Icon(
              Icons.add_photo_alternate_outlined,
              color: _p.primaryLight,
              size: 19,
            ),
          ),
          IconButton(
            tooltip: tr('Quitar logo {team}', {'team': team}),
            visualDensity: VisualDensity.compact,
            onPressed: path.isEmpty
                ? null
                : () => _act({'action': 'sb_update', logoKey: ''}),
            icon: const Icon(Icons.delete_outline_rounded, size: 18),
          ),
        ],
      ),
    );
  }

  Widget _scoreControl(String name, int score, ValueChanged<int> change) =>
      Container(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
        decoration: BoxDecoration(
          color: _p.bgWindow,
          border: Border.all(color: _p.border),
          borderRadius: BorderRadius.circular(6),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              '$name  ',
              style: TextStyle(color: _p.textMuted, fontSize: 12),
            ),
            IconButton(
              tooltip: tr('Restar punto'),
              visualDensity: VisualDensity.compact,
              onPressed: () => change(-1),
              icon: const Icon(Icons.remove_circle_outline_rounded, size: 19),
            ),
            Text(
              '$score',
              style: TextStyle(
                color: _p.text,
                fontWeight: FontWeight.w800,
                fontSize: 18,
              ),
            ),
            IconButton(
              tooltip: tr('Sumar punto'),
              visualDensity: VisualDensity.compact,
              onPressed: () => change(1),
              icon: const Icon(Icons.add_circle_outline_rounded, size: 19),
            ),
          ],
        ),
      );

  Widget _lowerThirdPanel() {
    final lt = _group('lowerthird');
    final visible = lt['visible'] == true;
    final presets = (lt['presets'] as List?) ?? const [];
    return _scroll(
      Column(
        children: [
          _section(
            tr('Lower Third'),
            trailing: TextButton.icon(
              onPressed: () =>
                  _act({'action': 'lt_update', 'visible': !visible}),
              icon: Icon(
                visible ? Icons.visibility_off : Icons.visibility,
                size: 16,
              ),
              label: Text(visible ? tr('Ocultar') : tr('Mostrar')),
            ),
            child: Column(
              children: [
                _actions([
                  _field(tr('Etiqueta'), _badge, width: 125),
                  _field(tr('Título / nombre'), _lowerTitle, width: 190),
                ]),
                const SizedBox(height: 8),
                SizedBox(
                  width: double.infinity,
                  child: _field(
                    tr('Subtítulo'),
                    _lowerSubtitle,
                    width: double.infinity,
                  ),
                ),
                const SizedBox(height: 9),
                _actions([
                  _button(
                    tr('Aplicar y mostrar'),
                    Icons.campaign_rounded,
                    () => _act({
                      'action': 'lt_update',
                      'badge': _badge.text.trim(),
                      'title': _lowerTitle.text.trim(),
                      'subtitle': _lowerSubtitle.text.trim(),
                      'visible': true,
                    }),
                    primary: true,
                  ),
                  _button(
                    tr('Guardar preset'),
                    Icons.bookmark_add_outlined,
                    () => _act({'action': 'lt_save_preset'}),
                  ),
                ]),
                if (presets.isNotEmpty) ...[
                  const SizedBox(height: 8),
                  Align(
                    alignment: Alignment.centerLeft,
                    child: Wrap(
                      spacing: 6,
                      runSpacing: 5,
                      children: [
                        for (var i = 0; i < presets.length; i++)
                          ActionChip(
                            label: Text(
                              (presets[i] is Map
                                      ? (presets[i]['title'] as String?)
                                      : null) ??
                                  tr('Preset {n}', {'n': i + 1}),
                            ),
                            onPressed: () => _act({
                              'action': 'lt_apply_preset',
                              'index': i,
                            }, syncFields: true),
                          ),
                      ],
                    ),
                  ),
                ],
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _timerPanel() {
    final tm = _group('timer');
    final mode = (tm['mode'] as String?) ?? 'countdown';
    final running = tm['running'] == true;
    final visible = tm['visible'] == true;
    return _scroll(
      Column(
        children: [
          _section(
            tr('Contador / cronómetro'),
            trailing: TextButton.icon(
              onPressed: () =>
                  _act({'action': 'tm_update', 'visible': !visible}),
              icon: Icon(
                visible ? Icons.visibility_off : Icons.visibility,
                size: 16,
              ),
              label: Text(visible ? tr('Ocultar') : tr('Mostrar')),
            ),
            child: Column(
              children: [
                Text(
                  (tm['currentText'] as String?) ?? '00:00',
                  style: TextStyle(
                    color: _p.text,
                    fontSize: 30,
                    fontWeight: FontWeight.w800,
                    fontFeatures: const [FontFeature.tabularFigures()],
                  ),
                ),
                Text(
                  mode == 'stopwatch'
                      ? tr('Cronómetro')
                      : tr('Cuenta regresiva'),
                  style: TextStyle(color: _p.textMuted, fontSize: 12),
                ),
                const SizedBox(height: 10),
                _actions([
                  SizedBox(
                    width: 170,
                    child: DropdownButtonFormField<String>(
                      key: ValueKey(mode),
                      initialValue: mode,
                      isDense: true,
                      decoration: InputDecoration(labelText: tr('Modo')),
                      items: [
                        DropdownMenuItem(
                          value: 'countdown',
                          child: Text(tr('Cuenta regresiva')),
                        ),
                        DropdownMenuItem(
                          value: 'stopwatch',
                          child: Text(tr('Cronómetro')),
                        ),
                      ],
                      onChanged: (value) {
                        if (value != null) {
                          _act({'action': 'tm_update', 'mode': value});
                        }
                      },
                    ),
                  ),
                  if (mode == 'countdown')
                    _field(
                      tr('Duración (min)'),
                      _timerMinutes,
                      width: 108,
                      keyboardType: TextInputType.number,
                      inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                    ),
                  _field(tr('Texto / etiqueta'), _timerLabel, width: 180),
                ]),
                const SizedBox(height: 9),
                _actions([
                  _button(
                    tr('Aplicar ajustes'),
                    Icons.save_rounded,
                    () => _act({
                      'action': 'tm_update',
                      'label': _timerLabel.text.trim(),
                      if (mode == 'countdown')
                        'durationSec': (_number(_timerMinutes, 5) * 60).clamp(
                          5,
                          599940,
                        ),
                    }),
                    primary: true,
                  ),
                  _button(
                    running ? tr('Pausar') : tr('Iniciar'),
                    running ? Icons.pause_rounded : Icons.play_arrow_rounded,
                    () => _act({'action': 'tm_control', 'op': 'toggle'}),
                  ),
                  _button(
                    tr('Reiniciar'),
                    Icons.restart_alt_rounded,
                    () => _act({'action': 'tm_control', 'op': 'reset'}),
                  ),
                  if (mode == 'countdown')
                    _button(
                      tr('+1 min'),
                      Icons.add_rounded,
                      () => _act({
                        'action': 'tm_control',
                        'op': 'add_sec',
                        'seconds': 60,
                      }),
                    ),
                ]),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Future<void> _importBibleVersion() async {
    if (_importingBible) return;
    final picked = await _bridge.pickFile();
    if (!mounted || picked == null || picked.path.isEmpty) return;

    final nameCtrl = TextEditingController();
    final abbrCtrl = TextEditingController();
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: _p.bgBase,
        title: Text(
          tr('Importar versión de Biblia'),
          style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
        ),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              tr('Archivo: {name}', {'name': picked.name}),
              style: TextStyle(color: _p.textMuted, fontSize: 11.5),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
            const SizedBox(height: 10),
            TextField(
              controller: nameCtrl,
              decoration: InputDecoration(
                labelText: tr('Nombre de la versión (opcional)'),
                hintText: tr('Ej. Reina-Valera 1960'),
                isDense: true,
              ),
            ),
            const SizedBox(height: 8),
            TextField(
              controller: abbrCtrl,
              decoration: InputDecoration(
                labelText: tr('Sigla en pantalla (opcional)'),
                hintText: tr('Ej. RVR60, NVI, NTV, KJV'),
                isDense: true,
              ),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: Text(tr('Cancelar')),
          ),
          FilledButton.icon(
            onPressed: () => Navigator.pop(ctx, true),
            icon: const Icon(Icons.file_upload_rounded, size: 16),
            label: Text(tr('Importar')),
          ),
        ],
      ),
    );
    final customName = nameCtrl.text.trim();
    final customAbbr = abbrCtrl.text.trim();
    nameCtrl.dispose();
    abbrCtrl.dispose();
    if (!mounted || confirmed != true) return;

    setState(() {
      _importingBible = true;
      _bibleNotice = tr('Importando archivo de Biblia...');
      _error = '';
    });
    final res = await _bridge.executeGraphicsAction({
      'action': 'bb_import',
      'path': picked.path,
      'name': customName,
      'abbr': customAbbr,
    });
    if (!mounted) return;
    final ok = res['ok'] == true;
    final state = res['graphics'];
    final rawMsg = res['message'] as String?;
    final msg = rawMsg != null
        ? trDynamic(rawMsg)
        : (ok
              ? tr('Versión de Biblia importada.')
              : tr('No se pudo importar la Biblia.'));
    setState(() {
      _importingBible = false;
      if (state is Map) _graphics = Map<String, dynamic>.from(state);
      if (ok) {
        _bibleNotice = msg;
        _error = '';
      } else {
        _bibleNotice = '';
        _error = msg;
      }
    });
    if (ok) _loadBooks();
  }

  Future<void> _deleteBibleVersion(String versionId, String label) async {
    final go = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: _p.bgBase,
        title: Text(tr('Eliminar versión importada')),
        content: Text(
          tr('¿Deseás eliminar "{label}" del dispositivo?', {'label': label}),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: Text(tr('Cancelar')),
          ),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: _p.liveRed),
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(tr('Eliminar')),
          ),
        ],
      ),
    );
    if (!mounted || go != true) return;
    await _act({'action': 'bb_delete_version', 'version': versionId});
    if (mounted) {
      setState(() => _bibleNotice = tr('Versión eliminada.'));
    }
  }

  Widget _biblePanel() {
    final bb = _group('bible');
    final visible = bb['visible'] == true;
    final showVersion = bb['showVersion'] != false;
    final activeVersion = (bb['version'] as String?) ?? 'rv1909';
    final versionAbbr = (bb['versionAbbr'] as String?) ?? 'RV1909';
    final rawVersions = bb['versions'];
    final versions = rawVersions is List
        ? rawVersions
            .whereType<Map>()
            .map((e) => Map<String, dynamic>.from(e))
            .toList()
        : <Map<String, dynamic>>[
            {
              'id': 'rv1909',
              'name': 'Reina-Valera 1909',
              'abbr': 'RV1909',
              'builtin': true,
            },
          ];
    final selectedVersion = versions.any((v) => v['id'] == activeVersion)
        ? activeVersion
        : (versions.first['id'] as String? ?? 'rv1909');
    final selectedMeta = versions.firstWhere(
      (v) => v['id'] == selectedVersion,
      orElse: () => versions.first,
    );
    final isBuiltin = selectedMeta['builtin'] == true;
    final book = _selectedBook
        .clamp(0, (_books.length - 1).clamp(0, 72))
        .toInt();
    return _scroll(
      Column(
        children: [
          _section(
            tr('Biblia'),
            trailing: TextButton.icon(
              onPressed: () => _act({'action': 'bb_toggle'}),
              icon: Icon(
                visible ? Icons.visibility_off : Icons.visibility,
                size: 16,
              ),
              label: Text(visible ? tr('Ocultar') : tr('Mostrar')),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: DropdownButtonFormField<String>(
                        key: ValueKey('ver_${selectedVersion}_${versions.length}'),
                        initialValue: selectedVersion,
                        isExpanded: true,
                        isDense: true,
                        decoration: InputDecoration(
                          labelText: tr('Versión de Biblia'),
                        ),
                        items: [
                          for (final v in versions)
                            DropdownMenuItem<String>(
                              value: (v['id'] as String?) ?? 'rv1909',
                              child: Text(
                                '${v['abbr'] ?? ''} — ${v['name'] ?? ''}',
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                        ],
                        onChanged: (value) {
                          if (value != null && value != selectedVersion) {
                            _act({
                              'action': 'bb_set_version',
                              'version': value,
                            }).then((_) => _loadBooks());
                          }
                        },
                      ),
                    ),
                    const SizedBox(width: 6),
                    FilledButton.tonalIcon(
                      onPressed: _importingBible ? null : _importBibleVersion,
                      icon: _importingBible
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Icon(Icons.file_upload_rounded, size: 16),
                      label: Text(tr('Importar')),
                    ),
                    if (!isBuiltin) ...[
                      const SizedBox(width: 4),
                      IconButton(
                        tooltip: tr('Eliminar versión importada'),
                        onPressed: () => _deleteBibleVersion(
                          selectedVersion,
                          '${selectedMeta['abbr'] ?? ''} — ${selectedMeta['name'] ?? ''}',
                        ),
                        icon: Icon(
                          Icons.delete_outline_rounded,
                          size: 18,
                          color: _p.liveRed,
                        ),
                      ),
                    ],
                  ],
                ),
                const SizedBox(height: 6),
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        tr(
                          'Sin cifrar: OpenSong (.xmm), Zefania/OSIS/USFX XML, FreeShow (.fsb), VideoPsalm (.vpc), TheWord (.ont/.nt), USFM, MyBible/e-Sword/OpenLP SQLite, JSON, TSV/CSV/TXT o ZIP',
                        ),
                        style: TextStyle(color: _p.textMuted, fontSize: 10.5),
                      ),
                    ),
                    FilterChip(
                      label: Text(
                        tr('Sigla'),
                        style: const TextStyle(fontSize: 11),
                      ),
                      selected: showVersion,
                      visualDensity: VisualDensity.compact,
                      onSelected: (v) => _act({
                        'action': 'bb_set_version',
                        'showVersion': v,
                      }),
                    ),
                  ],
                ),
                if (_bibleNotice.isNotEmpty) ...[
                  const SizedBox(height: 6),
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 5,
                    ),
                    decoration: BoxDecoration(
                      color: _p.primaryLight.withValues(alpha: .14),
                      borderRadius: BorderRadius.circular(6),
                    ),
                    child: Text(
                      _bibleNotice,
                      style: TextStyle(color: _p.primaryLight, fontSize: 11.5),
                    ),
                  ),
                ],
                const SizedBox(height: 8),
                if (_books.isNotEmpty)
                  DropdownButtonFormField<int>(
                    key: ValueKey(book),
                    initialValue: book,
                    isExpanded: true,
                    decoration: InputDecoration(labelText: tr('Libro')),
                    items: [
                      for (var i = 0; i < _books.length; i++)
                        DropdownMenuItem(value: i, child: Text(_books[i])),
                    ],
                    onChanged: (value) {
                      if (value != null) {
                        setState(() => _selectedBook = value);
                      }
                    },
                  ),
                const SizedBox(height: 8),
                _actions([
                  _field(
                    tr('Capítulo'),
                    _bibleChapter,
                    width: 105,
                    keyboardType: TextInputType.number,
                    inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                  ),
                  _field(
                    tr('Versículo'),
                    _bibleVerse,
                    width: 105,
                    keyboardType: TextInputType.number,
                    inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                  ),
                  _field(
                    tr('Hasta'),
                    _bibleVerseEnd,
                    width: 105,
                    keyboardType: TextInputType.number,
                    inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                  ),
                ]),
                const SizedBox(height: 8),
                _actions([
                  _button(
                    tr('Anterior'),
                    Icons.chevron_left_rounded,
                    () => _act({'action': 'bb_step', 'delta': -1}),
                  ),
                  _button(
                    tr('Siguiente'),
                    Icons.chevron_right_rounded,
                    () => _act({'action': 'bb_step', 'delta': 1}),
                  ),
                  _button(
                    tr('Mostrar pasaje'),
                    Icons.menu_book_rounded,
                    () => _act({
                      'action': 'bb_set',
                      'book': _selectedBook,
                      'chapter': _number(_bibleChapter, 1).clamp(1, 999),
                      'verse': _number(_bibleVerse, 1).clamp(1, 999),
                      'verseEnd': _number(
                        _bibleVerseEnd,
                        _number(_bibleVerse, 1),
                      ).clamp(1, 999),
                      'visible': true,
                    }),
                    primary: true,
                  ),
                ]),
                const SizedBox(height: 10),
                Row(
                  children: [
                    Expanded(
                      child: _field(
                        tr('Buscar texto o referencia'),
                        _bibleSearch,
                        width: double.infinity,
                      ),
                    ),
                    const SizedBox(width: 6),
                    IconButton.filledTonal(
                      tooltip: tr('Buscar en la Biblia'),
                      onPressed: _searchBible,
                      icon: const Icon(Icons.search_rounded),
                    ),
                  ],
                ),
                if (_searchResults.isNotEmpty) ...[
                  const SizedBox(height: 6),
                  for (final result in _searchResults.take(8))
                    ListTile(
                      dense: true,
                      contentPadding: EdgeInsets.zero,
                      title: Text(
                        (result['ref'] as String?) ?? '',
                        style: TextStyle(
                          color: _p.primaryLight,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                      subtitle: Text(
                        (result['text'] as String?) ?? '',
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                      onTap: () {
                        final bookIndex = (result['book'] as num?)?.toInt();
                        final chapter = (result['chapter'] as num?)?.toInt();
                        final verse = (result['verse'] as num?)?.toInt();
                        if (bookIndex == null ||
                            chapter == null ||
                            verse == null) {
                          return;
                        }
                        setState(() {
                          _selectedBook = bookIndex.clamp(0, 65).toInt();
                          _bibleChapter.text = chapter.toString();
                          _bibleVerse.text = verse.toString();
                          _bibleVerseEnd.text = verse.toString();
                        });
                        _act({
                          'action': 'bb_set',
                          'book': bookIndex,
                          'chapter': chapter,
                          'verse': verse,
                          'verseEnd': verse,
                          'visible': true,
                        });
                      },
                    ),
                ],
                if ((bb['text'] as String?)?.isNotEmpty == true) ...[
                  const SizedBox(height: 8),
                  Text(
                    '${bb['ref'] ?? ''}${showVersion && versionAbbr.isNotEmpty ? ' · $versionAbbr' : ''}: ${bb['text']}',
                    style: TextStyle(color: _p.textMuted, fontSize: 12),
                    maxLines: 3,
                    overflow: TextOverflow.ellipsis,
                  ),
                ],
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _advancedTitlePanel() {
    final at = _group('advancedTitle');
    final onAir = at['onAir'] == true;
    final tpl = ((at['template'] as num?)?.toInt() ?? 0).clamp(0, 7);
    final tplNames = [
      tr('Noticiero Cristal'),
      tr('Deportes Neon'),
      tr('Iglesia Dorado'),
      tr('Minimalista Limpio'),
      tr('Marquesina Ticker'),
      tr('Cine Elegante'),
      tr('Podcast Moderno'),
      tr('Tarjeta Flotante'),
    ];
    return _scroll(
      Column(
        children: [
          _section(
            tr('Títulos Animados (GPU 30 FPS)'),
            trailing: TextButton.icon(
              onPressed: () => _act({'action': 'at_trigger', 'onAir': !onAir}),
              icon: Icon(
                onAir ? Icons.visibility_off : Icons.play_arrow_rounded,
                size: 16,
              ),
              label: Text(onAir ? tr('Sacar del aire') : tr('Al aire')),
            ),
            child: Column(
              children: [
                DropdownButtonFormField<int>(
                  key: ValueKey('at_tpl_$tpl'),
                  initialValue: tpl,
                  isExpanded: true,
                  isDense: true,
                  decoration: InputDecoration(labelText: tr('Plantilla')),
                  items: [
                    for (var i = 0; i < tplNames.length; i++)
                      DropdownMenuItem<int>(
                        value: i,
                        child: Text(tplNames[i]),
                      ),
                  ],
                  onChanged: (v) {
                    if (v != null) _act({'action': 'at_update', 'template': v});
                  },
                ),
                const SizedBox(height: 8),
                _actions([
                  _field(tr('Etiqueta'), _atBadge, width: 120),
                  _field(tr('Título principal'), _atTitle, width: 200),
                ]),
                const SizedBox(height: 8),
                SizedBox(
                  width: double.infinity,
                  child: _field(
                    tr('Subtítulo'),
                    _atSubtitle,
                    width: double.infinity,
                  ),
                ),
                const SizedBox(height: 9),
                _actions([
                  _button(
                    tr('Aplicar y lanzar al aire'),
                    Icons.auto_awesome_rounded,
                    () => _act({
                      'action': 'at_update',
                      'badge': _atBadge.text.trim(),
                      'title': _atTitle.text.trim(),
                      'subtitle': _atSubtitle.text.trim(),
                      'onAir': true,
                    }),
                    primary: true,
                  ),
                  _button(
                    onAir ? tr('Ocultar') : tr('Mostrar'),
                    onAir ? Icons.stop_rounded : Icons.play_arrow_rounded,
                    () => _act({'action': 'at_trigger', 'onAir': !onAir}),
                  ),
                ]),
              ],
            ),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    if (_loading) {
      return Center(child: CircularProgressIndicator(color: _p.primaryLight));
    }
    final single = widget.singleSectionIndex;
    if (single != null) {
      final child = switch (single.clamp(0, 4)) {
        0 => _scoreboardPanel(),
        1 => _lowerThirdPanel(),
        2 => _timerPanel(),
        3 => _biblePanel(),
        _ => _advancedTitlePanel(),
      };
      return Column(
        children: [
          if (_error.isNotEmpty)
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
              color: _p.liveRed.withValues(alpha: .12),
              child: Text(
                _error,
                style: TextStyle(color: _p.liveRed, fontSize: 11),
              ),
            ),
          Expanded(child: child),
        ],
      );
    }
    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(9, 7, 9, 3),
          child: Row(
            children: [
              Icon(
                Icons.auto_awesome_motion_rounded,
                size: 17,
                color: _p.primaryLight,
              ),
              const SizedBox(width: 7),
              Expanded(
                child: Text(
                  tr('GRÁFICOS EN VIVO'),
                  style: TextStyle(
                    color: _p.text,
                    fontSize: 11,
                    fontWeight: FontWeight.w800,
                    letterSpacing: .5,
                  ),
                ),
              ),
              IconButton(
                tooltip: tr('Actualizar estado'),
                visualDensity: VisualDensity.compact,
                onPressed: () => _refresh(syncFields: true),
                icon: Icon(Icons.sync_rounded, size: 18, color: _p.textMuted),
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
          labelStyle: const TextStyle(
            fontSize: 11,
            fontWeight: FontWeight.w700,
          ),
          tabs: [
            Tab(
              height: 39,
              icon: const Icon(Icons.scoreboard_rounded, size: 15),
              text: tr('Marcador'),
            ),
            Tab(
              height: 39,
              icon: const Icon(Icons.subtitles_rounded, size: 15),
              text: tr('Lower Third'),
            ),
            Tab(
              height: 39,
              icon: const Icon(Icons.timer_rounded, size: 15),
              text: tr('Cronómetro'),
            ),
            Tab(
              height: 39,
              icon: const Icon(Icons.menu_book_rounded, size: 15),
              text: tr('Biblia'),
            ),
            Tab(
              height: 39,
              icon: const Icon(Icons.auto_awesome_rounded, size: 15),
              text: tr('Títulos'),
            ),
          ],
        ),
        if (_error.isNotEmpty)
          Container(
            width: double.infinity,
            padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
            color: _p.liveRed.withValues(alpha: .12),
            child: Text(
              _error,
              style: TextStyle(color: _p.liveRed, fontSize: 11),
            ),
          ),
        Expanded(
          child: TabBarView(
            controller: _tabs,
            physics: const NeverScrollableScrollPhysics(),
            children: [
              _scoreboardPanel(),
              _lowerThirdPanel(),
              _timerPanel(),
              _biblePanel(),
              _advancedTitlePanel(),
            ],
          ),
        ),
      ],
    );
  }
}
