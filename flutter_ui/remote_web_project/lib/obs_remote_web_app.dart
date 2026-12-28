// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:flutter/material.dart';

import 'remote_transport.dart';

const _bg = Color(0xFF080B10);
const _panel = Color(0xFF10151D);
const _raised = Color(0xFF171F2A);
const _border = Color(0xFF273342);
const _text = Color(0xFFF2F5F8);
const _muted = Color(0xFF9BA8B7);
const _blue = Color(0xFF4C91FF);
const _green = Color(0xFF45D483);
const _red = Color(0xFFFF5265);
const _amber = Color(0xFFFFC15A);
const _purple = Color(0xFFA87CFF);

const _obsTransitions = <(String id, String label)>[
  ('fade_transition', 'Fundido'),
  ('cut_transition', 'Corte'),
  ('android_move_transition', 'Move Transition'),
  ('swipe_transition', 'Deslizamiento'),
  ('slide_transition', 'Diapositiva'),
  ('fade_to_color_transition', 'Desvanecer a color'),
  ('wipe_transition', 'Luma Wipe'),
];

const _vtuberGestures = <(String id, String label, IconData icon)>[
  ('wave', 'Saludo', Icons.waving_hand_rounded),
  ('nod', 'Sí / Asentir', Icons.check_circle_outline_rounded),
  ('shake', 'No / Negar', Icons.cancel_outlined),
  ('cheer', 'Celebrar', Icons.celebration_rounded),
  ('laugh', 'Risa', Icons.sentiment_very_satisfied_rounded),
  ('bow', 'Reverencia', Icons.volunteer_activism_rounded),
  ('surprised', 'Sorpresa', Icons.bolt_rounded),
  ('reset', 'Normal', Icons.restart_alt_rounded),
];

const _vtuberExpressions = <(String key, String label)>[
  ('happy', 'Feliz'),
  ('star', 'Estrellas'),
  ('gloom', 'Triste'),
  ('cry', 'Llorar'),
  ('coat', 'Abrigo / Extra'),
];

const _vtuberFramings = <(String id, String label)>[
  ('closeup', 'Primer plano'),
  ('portrait', 'Retrato'),
  ('bust', 'Busto'),
  ('full', 'Cuerpo completo'),
];

class ObsRemoteWebApp extends StatelessWidget {
  final ObsRemoteTransport transport;
  final bool enableLiveProgramLoop;

  const ObsRemoteWebApp({
    super.key,
    required this.transport,
    this.enableLiveProgramLoop = true,
  });

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'OBS Studio · Remote',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        brightness: Brightness.dark,
        scaffoldBackgroundColor: _bg,
        colorScheme: const ColorScheme.dark(
          primary: _blue,
          surface: _panel,
          error: _red,
        ),
        useMaterial3: true,
        fontFamily: 'Roboto',
        fontFamilyFallback: const ['sans-serif', 'Arial'],
        snackBarTheme: const SnackBarThemeData(
          backgroundColor: _raised,
          behavior: SnackBarBehavior.floating,
        ),
      ),
      home: ObsRemoteControlHome(
        transport: transport,
        enableLiveProgramLoop: enableLiveProgramLoop,
      ),
    );
  }
}

class _ProgramStreamPlayer extends StatefulWidget {
  final ObsRemoteTransport transport;
  final String token;
  final String quality;
  final int epoch;
  final bool enabled;

  const _ProgramStreamPlayer({
    required this.transport,
    required this.token,
    required this.quality,
    required this.epoch,
    required this.enabled,
  });

  @override
  State<_ProgramStreamPlayer> createState() => _ProgramStreamPlayerState();
}

class _ProgramStreamPlayerState extends State<_ProgramStreamPlayer> {
  Uint8List? _frameBytes;
  bool _disposed = false;
  int _activeLoopEpoch = 0;
  bool _connecting = true;

  @override
  void initState() {
    super.initState();
    if (widget.enabled) _startLoop();
  }

  @override
  void didUpdateWidget(covariant _ProgramStreamPlayer oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.epoch != widget.epoch ||
        oldWidget.quality != widget.quality ||
        oldWidget.token != widget.token ||
        oldWidget.enabled != widget.enabled) {
      if (widget.enabled) {
        _startLoop();
      } else {
        _activeLoopEpoch++;
      }
    }
  }

  @override
  void dispose() {
    _disposed = true;
    _activeLoopEpoch++;
    super.dispose();
  }

  void _startLoop() {
    _activeLoopEpoch++;
    final currentEpoch = _activeLoopEpoch;
    unawaited(_runLoop(currentEpoch));
  }

  Future<void> _runLoop(int loopEpoch) async {
    while (!_disposed && loopEpoch == _activeLoopEpoch && widget.enabled) {
      final delayMs = switch (widget.quality) {
        'low' => 230,
        'high' => 95,
        _ => 145,
      };
      if (widget.token.isEmpty) {
        await Future<void>.delayed(const Duration(milliseconds: 500));
        continue;
      }
      try {
        final bytes = await widget.transport.fetchProgramFrame(
          token: widget.token,
          quality: widget.quality,
        );
        if (_disposed || loopEpoch != _activeLoopEpoch) return;
        if (bytes != null && bytes.isNotEmpty && mounted) {
          setState(() {
            _frameBytes = bytes;
            _connecting = false;
          });
        }
      } catch (_) {
        if (!_disposed && loopEpoch == _activeLoopEpoch) {
          await Future<void>.delayed(const Duration(milliseconds: 350));
        }
      }
      if (_disposed || loopEpoch != _activeLoopEpoch) return;
      await Future<void>.delayed(Duration(milliseconds: delayMs));
    }
  }

  @override
  Widget build(BuildContext context) {
    if (_frameBytes != null && _frameBytes!.isNotEmpty) {
      return Image.memory(
        _frameBytes!,
        gaplessPlayback: true,
        fit: BoxFit.contain,
        width: double.infinity,
        height: double.infinity,
      );
    }
    return Container(
      color: const Color(0xFF070B11),
      child: Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.tv_rounded, size: 38, color: Color(0xFF263345)),
            const SizedBox(height: 8),
            Text(
              _connecting
                  ? 'Cargando señal de Program OBS...'
                  : 'Sin señal de video',
              style: const TextStyle(
                color: Color(0xFF5B6F88),
                fontSize: 12,
                fontWeight: FontWeight.w600,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class ObsRemoteControlHome extends StatefulWidget {
  final ObsRemoteTransport transport;
  final bool enableLiveProgramLoop;

  const ObsRemoteControlHome({
    super.key,
    required this.transport,
    this.enableLiveProgramLoop = true,
  });

  @override
  State<ObsRemoteControlHome> createState() => _ObsRemoteControlHomeState();
}

class _ObsRemoteControlHomeState extends State<ObsRemoteControlHome> {
  String _token = '';
  Timer? _poller;
  Timer? _vuPoller;

  Map<String, dynamic> _state = {};
  Map<String, dynamic> _graphics = {};
  Map<String, dynamic> _multistream = {};
  Map<String, dynamic> _audioLevels = {};
  final Map<String, double> _draggingVolumes = {};

  List<String> _bibleBooks = [];
  List<Map<String, dynamic>> _bibleVerses = [];
  List<Map<String, dynamic>> _bibleSearchResults = [];
  int _selectedBibleBook = 42; // Juan
  int _selectedBibleChapter = 3;
  int _selectedBibleChapterCount = 21;
  bool _bibleLoadingVerses = false;

  int _page = 0;
  String _streamQuality = 'medium';
  bool _largeProgram = true;
  bool _programCollapsed = false;
  int _streamEpoch = 0;
  bool _refreshing = false;
  bool _vuBusy = false;
  bool _loading = true;
  String? _error;

  String _activeVtuberGesture = '';
  final Map<String, bool> _vtuberExpr = {
    'happy': false,
    'star': false,
    'gloom': false,
    'cry': false,
    'coat': false,
  };

  final _bibleSearchCtrl = TextEditingController();
  final _sbHomeCtrl = TextEditingController();
  final _sbAwayCtrl = TextEditingController();
  final _sbLeagueCtrl = TextEditingController();
  final _sbPeriodCtrl = TextEditingController();
  final _tmLabelCtrl = TextEditingController();
  final _tmDoneCtrl = TextEditingController();
  final _ltBadgeCtrl = TextEditingController();
  final _ltTitleCtrl = TextEditingController();
  final _ltSubtitleCtrl = TextEditingController();
  final _atBadgeCtrl = TextEditingController();
  final _atTitleCtrl = TextEditingController();
  final _atSubtitleCtrl = TextEditingController();
  final _atTickerCtrl = TextEditingController();
  bool _graphicsHydrated = false;

  bool get _connected => _error == null && _state.isNotEmpty;
  bool get _streaming => _state['streaming'] == true;
  bool get _recording => _state['recording'] == true;
  bool get _replayActive => _state['replayActive'] == true;
  bool get _studioMode => _state['studioMode'] == true;
  String get _programScene =>
      '${_state['programScene'] ?? _state['activeScene'] ?? '—'}';
  String get _previewScene =>
      '${_state['previewScene'] ?? _state['activeScene'] ?? '—'}';

  List<String> get _sceneNames {
    final objs = _maps(_state['sceneObjs']);
    if (objs.isNotEmpty) {
      return objs
          .map((e) => '${e['name'] ?? ''}')
          .where((e) => e.isNotEmpty)
          .toList();
    }
    final raw = _state['scenes'];
    if (raw is List) {
      return raw.map((e) => '$e').where((e) => e.isNotEmpty).toList();
    }
    return const [];
  }

  List<Map<String, dynamic>> get _sources => _maps(_state['sources']);
  List<Map<String, dynamic>> get _audioChannels => _maps(_state['audio']);
  List<Map<String, dynamic>> get _bugs => _maps(_state['bugs']);
  Map<String, dynamic> get _health => _map(_state['health']);
  Map<String, dynamic> get _scoreboard => _map(_graphics['scoreboard']);
  Map<String, dynamic> get _lowerThird => _map(_graphics['lowerthird']);
  Map<String, dynamic> get _timer => _map(_graphics['timer']);
  Map<String, dynamic> get _bible => _map(_graphics['bible']);
  Map<String, dynamic> get _advTitle => _map(_graphics['advancedTitle']);
  Map<String, dynamic> get _vertical => _map(_multistream['vertical']);
  List<Map<String, dynamic>> get _extraTargets =>
      _maps(_multistream['targets']);

  static Map<String, dynamic> _map(Object? value) => value is Map
      ? value.map((key, value) => MapEntry('$key', value))
      : <String, dynamic>{};

  static List<Map<String, dynamic>> _maps(Object? value) => value is List
      ? value.whereType<Map>().map(_map).toList()
      : <Map<String, dynamic>>[];

  @override
  void initState() {
    super.initState();
    _streamQuality = widget.transport.loadSavedQuality();
    _token = widget.transport.resolveInitialToken();
    unawaited(_initialLoad());
    _poller = Timer.periodic(const Duration(milliseconds: 1200), (_) {
      unawaited(_refresh());
    });
    _vuPoller = Timer.periodic(const Duration(milliseconds: 180), (_) {
      if (_page == 5 && _connected) {
        unawaited(_refreshAudioLevels());
      }
    });
  }

  Future<void> _initialLoad() async {
    await _refresh();
    await _loadBibleBooks();
  }

  @override
  void dispose() {
    _poller?.cancel();
    _vuPoller?.cancel();
    _bibleSearchCtrl.dispose();
    _sbHomeCtrl.dispose();
    _sbAwayCtrl.dispose();
    _sbLeagueCtrl.dispose();
    _sbPeriodCtrl.dispose();
    _tmLabelCtrl.dispose();
    _tmDoneCtrl.dispose();
    _ltBadgeCtrl.dispose();
    _ltTitleCtrl.dispose();
    _ltSubtitleCtrl.dispose();
    _atBadgeCtrl.dispose();
    _atTitleCtrl.dispose();
    _atSubtitleCtrl.dispose();
    _atTickerCtrl.dispose();
    super.dispose();
  }

  Future<dynamic> _request(
    String path, {
    String method = 'GET',
    Map<String, Object?>? body,
    Map<String, String>? query,
  }) {
    if (_token.isEmpty) {
      _token = widget.transport.resolveInitialToken();
    }
    return widget.transport.requestJson(
      path,
      token: _token,
      method: method,
      body: body,
      query: query,
    );
  }

  Future<void> _refresh() async {
    if (_refreshing) return;
    _refreshing = true;
    try {
      final results = await Future.wait<dynamic>([
        _request('/api/state'),
        _request('/api/graphics').catchError((_) => null),
        _request('/api/multistream').catchError((_) => null),
      ]);
      if (!mounted) return;
      final nextState = _map(results[0]);
      final nextGfx = results[1] != null ? _map(results[1]) : _graphics;
      final nextMs = results[2] != null ? _map(results[2]) : _multistream;

      setState(() {
        _state = nextState;
        _graphics = nextGfx;
        _multistream = nextMs;
        _loading = false;
        _error = null;
        if (!_graphicsHydrated && nextGfx.isNotEmpty) {
          _hydrateGraphicsFields(nextGfx);
          _graphicsHydrated = true;
        }
      });
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _error = '$error';
      });
    } finally {
      _refreshing = false;
    }
  }

  void _hydrateGraphicsFields(Map<String, dynamic> gfx) {
    final sb = _map(gfx['scoreboard']);
    final tm = _map(gfx['timer']);
    final lt = _map(gfx['lowerthird']);
    final at = _map(gfx['advancedTitle']);
    final bb = _map(gfx['bible']);
    _sbHomeCtrl.text = '${sb['homeName'] ?? 'LOCAL'}';
    _sbAwayCtrl.text = '${sb['awayName'] ?? 'VISITA'}';
    _sbLeagueCtrl.text = '${sb['league'] ?? 'EN VIVO'}';
    _sbPeriodCtrl.text = '${sb['period'] ?? '1T'}';
    _tmLabelCtrl.text = '${tm['label'] ?? 'COMENZAMOS EN'}';
    _tmDoneCtrl.text = '${tm['doneText'] ?? 'EN VIVO'}';
    _ltBadgeCtrl.text = '${lt['badge'] ?? 'EN VIVO'}';
    _ltTitleCtrl.text = '${lt['title'] ?? ''}';
    _ltSubtitleCtrl.text = '${lt['subtitle'] ?? ''}';
    _atBadgeCtrl.text = '${at['badge'] ?? 'EN VIVO'}';
    _atTitleCtrl.text = '${at['title'] ?? ''}';
    _atSubtitleCtrl.text = '${at['subtitle'] ?? ''}';
    _atTickerCtrl.text = '${at['ticker'] ?? ''}';
    final book = (bb['book'] as num?)?.toInt();
    final chapter = (bb['chapter'] as num?)?.toInt();
    final chapters = (bb['chapters'] as num?)?.toInt();
    if (book != null && book >= 0) _selectedBibleBook = book;
    if (chapter != null && chapter >= 1) _selectedBibleChapter = chapter;
    if (chapters != null && chapters >= 1) _selectedBibleChapterCount = chapters;
  }

  Future<void> _refreshAudioLevels() async {
    if (_vuBusy || _token.isEmpty) return;
    _vuBusy = true;
    try {
      final res = _map(await _request('/api/audio-levels'));
      if (mounted) setState(() => _audioLevels = res);
    } catch (_) {
    } finally {
      _vuBusy = false;
    }
  }

  Future<void> _loadBibleBooks() async {
    if (_token.isEmpty) return;
    try {
      final raw = await _request('/api/bible/books');
      final books = raw is List ? raw.map((e) => '$e').toList() : <String>[];
      if (!mounted || books.isEmpty) return;
      setState(() {
        _bibleBooks = books;
        if (_selectedBibleBook < 0 || _selectedBibleBook >= books.length) {
          _selectedBibleBook = 0;
        }
      });
      await _loadBibleChapter(_selectedBibleBook, _selectedBibleChapter);
    } catch (_) {}
  }

  Future<void> _loadBibleChapter(int book, int chapter) async {
    if (_token.isEmpty) return;
    setState(() => _bibleLoadingVerses = true);
    try {
      final chapInfo = _map(
        await _request('/api/bible/chapters', query: {'book': '$book'}),
      );
      final count = ((chapInfo['chapters'] as num?)?.toInt() ?? 1).clamp(
        1,
        150,
      );
      final safeChapter = chapter.clamp(1, count);
      final verses = _maps(
        await _request(
          '/api/bible/verses',
          query: {'book': '$book', 'chapter': '$safeChapter'},
        ),
      );
      if (!mounted) return;
      setState(() {
        _selectedBibleBook = book;
        _selectedBibleChapterCount = count;
        _selectedBibleChapter = safeChapter;
        _bibleVerses = verses;
        _bibleLoadingVerses = false;
      });
    } catch (_) {
      if (mounted) setState(() => _bibleLoadingVerses = false);
    }
  }

  Future<void> _searchBible(String q) async {
    final trimmed = q.trim();
    if (trimmed.length < 2) {
      setState(() => _bibleSearchResults = []);
      return;
    }
    try {
      final res = _maps(
        await _request('/api/bible/search', query: {'q': trimmed}),
      );
      if (mounted) setState(() => _bibleSearchResults = res);
    } catch (e) {
      if (mounted) _toast('Error al buscar: $e', isError: true);
    }
  }

  Future<void> _execObsAction(
    Map<String, Object?> payload, {
    String? successToast,
  }) async {
    try {
      final res = _map(
        await _request('/api/action', method: 'POST', body: payload),
      );
      if (!mounted) return;
      if (res['ok'] == false) {
        final msg = '${res['error'] ?? 'No se pudo completar la acción'}';
        _toast(msg, isError: true);
      } else if (successToast != null) {
        _toast(successToast);
      }
      await _refresh();
    } catch (e) {
      if (mounted) _toast('$e', isError: true);
    }
  }

  Future<void> _execSceneSourceAction(
    Map<String, Object?> payload, {
    String? successToast,
  }) async {
    try {
      final res = _map(
        await _request('/api/scene-source', method: 'POST', body: payload),
      );
      if (!mounted) return;
      if (res['ok'] == false) {
        _toast('${res['error'] ?? 'Error al editar fuente'}', isError: true);
      } else if (successToast != null) {
        _toast(successToast);
      }
      await _refresh();
    } catch (e) {
      if (mounted) _toast('$e', isError: true);
    }
  }

  Future<void> _execMultistreamAction(
    Map<String, Object?> payload, {
    String? successToast,
  }) async {
    try {
      final res = _map(
        await _request('/api/multistream', method: 'POST', body: payload),
      );
      if (!mounted) return;
      if (res['ok'] == false) {
        _toast('${res['error'] ?? 'Error en Multistream'}', isError: true);
      } else if (successToast != null) {
        _toast(successToast);
      }
      await _refresh();
    } catch (e) {
      if (mounted) _toast('$e', isError: true);
    }
  }

  Future<void> _execGraphicsAction(
    Map<String, Object?> payload, {
    String? successToast,
  }) async {
    try {
      final res = _map(
        await _request('/api/graphics', method: 'POST', body: payload),
      );
      if (!mounted) return;
      if (res['graphics'] is Map) {
        setState(() => _graphics = _map(res['graphics']));
      }
      if (res['ok'] == false) {
        _toast('${res['message'] ?? 'Error en gráfico'}', isError: true);
      } else if (successToast != null) {
        _toast(successToast);
      }
    } catch (e) {
      if (mounted) _toast('$e', isError: true);
    }
  }

  Future<void> _execVtuberAction(
    Map<String, Object?> payload, {
    String? successToast,
  }) async {
    try {
      final res = _map(
        await _request('/api/vtuber', method: 'POST', body: payload),
      );
      if (!mounted) return;
      if (res['ok'] == false) {
        _toast('${res['error'] ?? 'Error en VTuber'}', isError: true);
      } else if (successToast != null) {
        _toast(successToast);
      }
    } catch (e) {
      if (mounted) _toast('$e', isError: true);
    }
  }

  Future<void> _performCut() async {
    final prevId = '${_state['transitionId'] ?? 'fade_transition'}';
    final prevDuration = (_state['transitionDuration'] as num?)?.toInt() ?? 300;
    if (prevId == 'cut_transition') {
      await _execObsAction({'action': 'transition'});
      return;
    }
    await _execObsAction({
      'action': 'set_transition',
      'id': 'cut_transition',
      'duration': 50,
    });
    await _execObsAction({'action': 'transition'});
    await _execObsAction({
      'action': 'set_transition',
      'id': prevId,
      'duration': prevDuration,
    });
  }

  Future<void> _confirmStreamToggle() async {
    final starting = !_streaming;
    final accepted = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: _panel,
        title: Text(starting ? 'Iniciar transmisión' : 'Detener transmisión'),
        content: Text(
          starting
              ? '¿Confirmas iniciar la emisión configurada en OBS Studio?'
              : '¿Confirmas detener la transmisión en vivo actual?',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: starting ? _green : _red,
              foregroundColor: starting ? Colors.black : Colors.white,
            ),
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(starting ? 'INICIAR' : 'DETENER'),
          ),
        ],
      ),
    );
    if (accepted == true) {
      await _execObsAction(
        {'action': starting ? 'start_stream' : 'stop_stream'},
        successToast: starting
            ? 'Transmisión iniciada'
            : 'Transmisión detenida',
      );
    }
  }

  Future<void> _promptTokenEntry() async {
    final ctrl = TextEditingController(text: _token);
    final next = await showDialog<String>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: _panel,
        title: const Text('Ingresar token de acceso'),
        content: TextField(
          controller: ctrl,
          autofocus: true,
          decoration: _inputDecoration('Token hexadecimal del QR'),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('Cancelar'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, ctrl.text.trim()),
            child: const Text('Conectar'),
          ),
        ],
      ),
    );
    ctrl.dispose();
    if (next != null && next.isNotEmpty) {
      widget.transport.persistToken(next);
      setState(() {
        _token = next;
        _streamEpoch++;
      });
      await _initialLoad();
    }
  }

  void _setQuality(String q) {
    if (_streamQuality == q) return;
    widget.transport.saveQuality(q);
    setState(() {
      _streamQuality = q;
      _streamEpoch++;
    });
    _toast(switch (q) {
      'low' => 'Calidad Baja (ahorro de red)',
      'high' => 'Calidad Alta (máxima nitidez)',
      _ => 'Calidad Media (equilibrada)',
    });
  }

  void _toast(String message, {bool isError = false}) {
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(
        SnackBar(
          content: Text(message),
          backgroundColor: isError ? const Color(0xFF57212A) : _raised,
          duration: const Duration(seconds: 2),
        ),
      );
  }

  static String _formatHms(int sec) {
    final s = math.max(0, sec);
    final h = s ~/ 3600;
    final m = (s % 3600) ~/ 60;
    final r = s % 60;
    String p2(int v) => v < 10 ? '0$v' : '$v';
    return h > 0 ? '${p2(h)}:${p2(m)}:${p2(r)}' : '${p2(m)}:${p2(r)}';
  }

  static double _dbToLinear(double db) {
    if (!db.isFinite || db <= -60.0) return 0.0;
    if (db >= 0.0) return 1.0;
    return ((db + 60.0) / 60.0).clamp(0.0, 1.0);
  }

  static const _navDestinations = [
    (
      index: 0,
      sideLabel: 'Producción',
      bottomLabel: 'Directo',
      icon: Icons.dashboard_outlined,
      selectedIcon: Icons.dashboard_rounded,
    ),
    (
      index: 1,
      sideLabel: 'Escenas',
      bottomLabel: 'Escenas',
      icon: Icons.layers_outlined,
      selectedIcon: Icons.layers_rounded,
    ),
    (
      index: 2,
      sideLabel: 'Gráficos',
      bottomLabel: 'Gráficos',
      icon: Icons.auto_awesome_outlined,
      selectedIcon: Icons.auto_awesome_rounded,
    ),
    (
      index: 3,
      sideLabel: 'Biblia',
      bottomLabel: 'Biblia',
      icon: Icons.menu_book_outlined,
      selectedIcon: Icons.menu_book_rounded,
    ),
    (
      index: 4,
      sideLabel: 'Moscas / 9:16',
      bottomLabel: 'Moscas',
      icon: Icons.branding_watermark_outlined,
      selectedIcon: Icons.branding_watermark_rounded,
    ),
    (
      index: 5,
      sideLabel: 'Audio',
      bottomLabel: 'Audio',
      icon: Icons.graphic_eq_outlined,
      selectedIcon: Icons.graphic_eq_rounded,
    ),
    (
      index: 6,
      sideLabel: 'VTuber',
      bottomLabel: 'VTuber',
      icon: Icons.face_outlined,
      selectedIcon: Icons.face_rounded,
    ),
  ];

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(
      builder: (context, bounds) {
        final wide = bounds.maxWidth >= 960;
        final compact = bounds.maxWidth < 540;
        return Scaffold(
          body: SafeArea(
            child: Column(
              children: [
                _topBar(compact),
                if (!_connected && !_loading) _connectionBanner(),
                Expanded(
                  child: wide
                      ? Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            _sideNavigation(),
                            Expanded(
                              child: _loading
                                  ? const Center(
                                      child: CircularProgressIndicator(),
                                    )
                                  : RefreshIndicator(
                                      color: _blue,
                                      onRefresh: _refresh,
                                      child: ListView(
                                        key: ValueKey('remote-page-$_page'),
                                        padding: const EdgeInsets.fromLTRB(
                                          22,
                                          18,
                                          22,
                                          34,
                                        ),
                                        children: [_pageContent(true, compact)],
                                      ),
                                    ),
                            ),
                            SizedBox(
                              width: _largeProgram ? 540 : 400,
                              child: Padding(
                                padding: const EdgeInsets.fromLTRB(
                                  0,
                                  18,
                                  18,
                                  18,
                                ),
                                child: _fixedProgramMonitor(
                                  compact: false,
                                  isSide: true,
                                ),
                              ),
                            ),
                          ],
                        )
                      : Column(
                          children: [
                            _fixedProgramMonitor(
                              compact: compact,
                              isSide: false,
                            ),
                            Expanded(
                              child: _loading
                                  ? const Center(
                                      child: CircularProgressIndicator(),
                                    )
                                  : RefreshIndicator(
                                      color: _blue,
                                      onRefresh: _refresh,
                                      child: ListView(
                                        key: ValueKey('remote-page-$_page'),
                                        padding: EdgeInsets.fromLTRB(
                                          compact ? 8 : 16,
                                          8,
                                          compact ? 8 : 16,
                                          34,
                                        ),
                                        children: [
                                          _pageContent(false, compact),
                                        ],
                                      ),
                                    ),
                            ),
                          ],
                        ),
                ),
                if (!wide) _bottomNavigation(compact),
              ],
            ),
          ),
        );
      },
    );
  }

  // ===========================================================================
  // TOP BAR & NAVIGATION
  // ===========================================================================

  Widget _topBar(bool compact) {
    final live = _streaming;
    final color = !_connected
        ? _red
        : live
        ? _red
        : _green;
    final statusLabel = !_connected
        ? 'SIN CONEXIÓN'
        : live
        ? 'AL AIRE'
        : 'EN LÍNEA';
    return Container(
      padding: EdgeInsets.fromLTRB(
        compact ? 14 : 22,
        10,
        compact ? 14 : 22,
        10,
      ),
      decoration: const BoxDecoration(
        color: Color(0xFF0B1017),
        border: Border(bottom: BorderSide(color: _border)),
      ),
      child: Row(
        children: [
          Container(
            width: 36,
            height: 36,
            decoration: BoxDecoration(
              color: _blue.withValues(alpha: 0.18),
              borderRadius: BorderRadius.circular(11),
            ),
            child: const Icon(Icons.graphic_eq_rounded, color: _blue, size: 20),
          ),
          const SizedBox(width: 11),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text(
                  'OBS STUDIO · REMOTE',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontWeight: FontWeight.w900,
                    letterSpacing: 1.0,
                    fontSize: 13.5,
                  ),
                ),
                Text(
                  'CONTROL REMOTO EN RED LOCAL',
                  style: TextStyle(
                    color: _muted,
                    fontSize: compact ? 8 : 9,
                    fontWeight: FontWeight.w700,
                    letterSpacing: 0.9,
                  ),
                ),
              ],
            ),
          ),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
            decoration: BoxDecoration(
              color: color.withValues(alpha: 0.12),
              borderRadius: BorderRadius.circular(999),
              border: Border.all(color: color.withValues(alpha: 0.38)),
            ),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  width: 7,
                  height: 7,
                  decoration: BoxDecoration(
                    color: color,
                    shape: BoxShape.circle,
                  ),
                ),
                const SizedBox(width: 6),
                Text(
                  statusLabel,
                  style: TextStyle(
                    color: color,
                    fontSize: 9,
                    fontWeight: FontWeight.w900,
                    letterSpacing: 0.7,
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(width: 6),
          IconButton(
            tooltip: 'Configurar token',
            onPressed: _promptTokenEntry,
            icon: const Icon(Icons.key_rounded, color: _muted, size: 19),
          ),
          if (!compact)
            IconButton(
              tooltip: 'Actualizar estado',
              onPressed: _refresh,
              icon: const Icon(Icons.refresh_rounded, color: _muted, size: 20),
            ),
        ],
      ),
    );
  }

  Widget _connectionBanner() {
    final msg = _token.isEmpty
        ? 'No se detectó el token. Escanea el QR en OBS Studio o pulsa el icono de llave.'
        : (_error ?? 'No se pudo conectar con OBS Studio.');
    return Container(
      color: const Color(0xFF351C24),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
      child: Row(
        children: [
          const Icon(Icons.wifi_off_rounded, color: _red, size: 16),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              msg,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(fontSize: 11.5),
            ),
          ),
          TextButton(onPressed: _promptTokenEntry, child: const Text('TOKEN')),
          TextButton(onPressed: _refresh, child: const Text('REINTENTAR')),
        ],
      ),
    );
  }

  Widget _sideNavigation() => Container(
    width: 204,
    decoration: const BoxDecoration(
      color: Color(0xFF0B1017),
      border: Border(right: BorderSide(color: _border)),
    ),
    padding: const EdgeInsets.fromLTRB(12, 16, 12, 16),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(12, 4, 12, 10),
          child: Text(
            'ESTUDIO OBS',
            style: TextStyle(
              color: _muted.withValues(alpha: 0.7),
              fontSize: 9,
              letterSpacing: 1.2,
              fontWeight: FontWeight.w800,
            ),
          ),
        ),
        Expanded(
          child: SingleChildScrollView(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                for (final item in _navDestinations)
                  InkWell(
                    borderRadius: BorderRadius.circular(12),
                    onTap: () => setState(() => _page = item.index),
                    child: AnimatedContainer(
                      duration: const Duration(milliseconds: 150),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 14,
                        vertical: 11,
                      ),
                      margin: const EdgeInsets.only(bottom: 4),
                      decoration: BoxDecoration(
                        color: _page == item.index
                            ? _blue.withValues(alpha: 0.16)
                            : Colors.transparent,
                        borderRadius: BorderRadius.circular(12),
                        border: Border.all(
                          color: _page == item.index
                              ? _blue.withValues(alpha: 0.4)
                              : Colors.transparent,
                        ),
                      ),
                      child: Row(
                        children: [
                          Icon(
                            item.selectedIcon,
                            size: 18,
                            color: _page == item.index ? _blue : _muted,
                          ),
                          const SizedBox(width: 11),
                          Expanded(
                            child: Text(
                              item.sideLabel,
                              style: TextStyle(
                                color: _page == item.index ? _text : _muted,
                                fontWeight: _page == item.index
                                    ? FontWeight.w800
                                    : FontWeight.w600,
                                fontSize: 13,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 8),
        Container(
          width: double.infinity,
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: _panel,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: _border),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Icon(Icons.security_rounded, size: 17, color: _green),
              const SizedBox(height: 6),
              const Text(
                'RED LOCAL · :4455',
                style: TextStyle(fontWeight: FontWeight.w800, fontSize: 10),
              ),
              const SizedBox(height: 2),
              Text(
                '${_state['baseW'] ?? 1920}×${_state['baseH'] ?? 1080} · WS v5 + HTTP',
                style: const TextStyle(color: _muted, fontSize: 10),
              ),
            ],
          ),
        ),
      ],
    ),
  );

  Widget _bottomNavigation(bool compact) => Container(
    decoration: const BoxDecoration(
      color: Color(0xFF0B1017),
      border: Border(top: BorderSide(color: _border)),
    ),
    child: LayoutBuilder(
      builder: (context, constraints) {
        final tabWidth = math.max(
          64.0,
          constraints.maxWidth / _navDestinations.length,
        );
        return SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          child: SizedBox(
            height: 60,
            child: Row(
              children: [
                for (final item in _navDestinations)
                  SizedBox(
                    width: tabWidth,
                    child: InkWell(
                      onTap: () => setState(() => _page = item.index),
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 11,
                              vertical: 4,
                            ),
                            decoration: BoxDecoration(
                              color: _page == item.index
                                  ? _blue.withValues(alpha: 0.18)
                                  : Colors.transparent,
                              borderRadius: BorderRadius.circular(999),
                            ),
                            child: Icon(
                              _page == item.index
                                  ? item.selectedIcon
                                  : item.icon,
                              size: 19,
                              color: _page == item.index ? _blue : _muted,
                            ),
                          ),
                          const SizedBox(height: 2),
                          Text(
                            item.bottomLabel,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              fontSize: 10,
                              fontWeight: _page == item.index
                                  ? FontWeight.w800
                                  : FontWeight.w600,
                              color: _page == item.index ? _text : _muted,
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
              ],
            ),
          ),
        );
      },
    ),
  );

  // ===========================================================================
  // LIVE PROGRAM MONITOR
  // ===========================================================================

  Widget _fixedProgramMonitor({required bool compact, bool isSide = false}) {
    final fps = ((_state['fps'] as num?)?.toDouble() ?? 0.0).round();
    final bitrate = ((_state['streamBitrateKbps'] as num?)?.toDouble() ?? 0.0)
        .round();
    final qualityLabel = switch (_streamQuality) {
      'low' => '⚡ Baja',
      'high' => '⚡ Alta',
      _ => '⚡ Media',
    };

    if (_programCollapsed && !isSide) {
      return Container(
        margin: EdgeInsets.fromLTRB(compact ? 10 : 18, 8, compact ? 10 : 18, 4),
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
        decoration: BoxDecoration(
          color: _panel,
          borderRadius: BorderRadius.circular(12),
          border: Border.all(
            color: _streaming ? _red.withValues(alpha: 0.6) : _border,
          ),
        ),
        child: Row(
          children: [
            Container(
              width: 9,
              height: 9,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                color: _streaming ? _red : _green,
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: Text(
                'PGM: $_programScene  ·  PVW: $_previewScene',
                style: const TextStyle(
                  fontWeight: FontWeight.bold,
                  fontSize: 12,
                ),
                overflow: TextOverflow.ellipsis,
              ),
            ),
            _iconButton(
              Icons.swap_horiz_rounded,
              'TAKE / Transición',
              () => _execObsAction({'action': 'transition'}),
            ),
            const SizedBox(width: 6),
            TextButton.icon(
              onPressed: () => setState(() => _programCollapsed = false),
              icon: const Icon(Icons.keyboard_arrow_down_rounded, size: 18),
              label: const Text('Video', style: TextStyle(fontSize: 11)),
            ),
          ],
        ),
      );
    }

    return Container(
      margin: EdgeInsets.fromLTRB(
        isSide
            ? 0
            : (compact ? (_largeProgram ? 4 : 10) : (_largeProgram ? 8 : 18)),
        isSide ? 0 : 6,
        isSide
            ? 0
            : (compact ? (_largeProgram ? 4 : 10) : (_largeProgram ? 8 : 18)),
        isSide ? 0 : 6,
      ),
      decoration: BoxDecoration(
        color: _panel,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(
          color: _streaming ? _red.withValues(alpha: 0.55) : _border,
          width: _streaming ? 1.5 : 1,
        ),
        boxShadow: [
          BoxShadow(
            color: Colors.black.withValues(alpha: 0.35),
            blurRadius: 10,
            offset: const Offset(0, 4),
          ),
        ],
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          ClipRRect(
            borderRadius: const BorderRadius.vertical(top: Radius.circular(15)),
            child: AspectRatio(
              aspectRatio: 16 / 9,
              child: Stack(
                fit: StackFit.expand,
                children: [
                  _ProgramStreamPlayer(
                    transport: widget.transport,
                    token: _token,
                    quality: _streamQuality,
                    epoch: _streamEpoch,
                    enabled: widget.enableLiveProgramLoop,
                  ),
                  Positioned(
                    left: 8,
                    top: 8,
                    child: Wrap(
                      spacing: 5,
                      children: [
                        _pill(
                          _streaming ? '● AL AIRE' : 'PROGRAM',
                          _streaming ? _red : _blue,
                        ),
                        if (_recording) _pill('● REC', _amber),
                        if (_replayActive) _pill('↺ REPLAY', _green),
                      ],
                    ),
                  ),
                  Positioned(
                    right: 8,
                    top: 8,
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        if (!compact || isSide)
                          _pill('$fps FPS · $bitrate KBPS', Colors.white70),
                        const SizedBox(width: 6),
                        PopupMenuButton<String>(
                          tooltip: 'Calidad de monitor',
                          initialValue: _streamQuality,
                          onSelected: _setQuality,
                          color: _raised,
                          child: _pill(qualityLabel, Colors.white),
                          itemBuilder: (_) => const [
                            PopupMenuItem(
                              value: 'low',
                              child: Text('Baja (ahorro de red)'),
                            ),
                            PopupMenuItem(
                              value: 'medium',
                              child: Text('Media (equilibrada)'),
                            ),
                            PopupMenuItem(
                              value: 'high',
                              child: Text('Alta (máxima nitidez)'),
                            ),
                          ],
                        ),
                        const SizedBox(width: 5),
                        InkWell(
                          borderRadius: BorderRadius.circular(999),
                          onTap: () =>
                              setState(() => _largeProgram = !_largeProgram),
                          child: _pill(
                            _largeProgram ? 'Grande' : 'Normal',
                            _largeProgram ? _blue : Colors.white70,
                          ),
                        ),
                        const SizedBox(width: 5),
                        InkWell(
                          borderRadius: BorderRadius.circular(999),
                          onTap: () => setState(() => _streamEpoch++),
                          child: Container(
                            padding: const EdgeInsets.all(5),
                            decoration: BoxDecoration(
                              color: Colors.black.withValues(alpha: 0.7),
                              shape: BoxShape.circle,
                              border: Border.all(color: Colors.white24),
                            ),
                            child: const Icon(
                              Icons.refresh_rounded,
                              size: 13,
                              color: Colors.white70,
                            ),
                          ),
                        ),
                        if (!isSide) ...[
                          const SizedBox(width: 5),
                          InkWell(
                            borderRadius: BorderRadius.circular(999),
                            onTap: () =>
                                setState(() => _programCollapsed = true),
                            child: Container(
                              padding: const EdgeInsets.all(5),
                              decoration: BoxDecoration(
                                color: Colors.black.withValues(alpha: 0.7),
                                shape: BoxShape.circle,
                                border: Border.all(color: Colors.white24),
                              ),
                              child: const Icon(
                                Icons.keyboard_arrow_up_rounded,
                                size: 13,
                                color: Colors.white70,
                              ),
                            ),
                          ),
                        ],
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
          Padding(
            padding: const EdgeInsets.fromLTRB(10, 8, 10, 8),
            child: Row(
              children: [
                Expanded(child: _sceneLabel('PROGRAM', _programScene, _red)),
                const SizedBox(width: 8),
                Expanded(
                  child: _sceneLabel(
                    _studioMode ? 'PREVIEW' : 'ESTUDIO',
                    _studioMode ? _previewScene : 'Directo',
                    _green,
                  ),
                ),
                const SizedBox(width: 8),
                _iconButton(
                  Icons.swap_horiz_rounded,
                  'TAKE (${_state['transitionName'] ?? 'Fundido'})',
                  () => _execObsAction({'action': 'transition'}),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  // ===========================================================================
  // PAGES ROUTER
  // ===========================================================================

  Widget _pageContent(bool wide, bool compact) => switch (_page) {
    0 => _productionPage(wide, compact),
    1 => _scenesPage(wide),
    2 => _graphicsPage(wide),
    3 => _biblePage(wide),
    4 => _moscasVerticalPage(wide),
    5 => _audioPage(wide),
    _ => _vtuberPage(wide),
  };

  // ===========================================================================
  // PAGE 0: PRODUCCIÓN
  // ===========================================================================

  Widget _productionPage(bool wide, bool compact) {
    final fps = ((_state['fps'] as num?)?.toDouble() ?? 0.0).toStringAsFixed(0);
    final bitrate = ((_state['streamBitrateKbps'] as num?)?.toDouble() ?? 0.0)
        .round();
    final tempC = ((_health['tempC'] as num?)?.toDouble() ?? 0.0);
    final battery = (_health['battery'] as num?)?.toInt() ?? -1;
    final streamSec = (_state['streamSec'] as num?)?.toInt() ?? 0;
    final recSec = (_state['recSec'] as num?)?.toInt() ?? 0;
    final adaptiveKbps = (_state['adaptiveBitrateKbps'] as num?)?.toInt() ?? 0;
    final dropped = (_state['droppedFrames'] as num?)?.toInt() ?? 0;
    final congestion =
        ((_state['streamCongestion'] as num?)?.toDouble() ?? 0.0).clamp(0.0, 1.0);
    final health = (_state['streamHealth'] as num?)?.toInt() ?? 0;
    final healthColor = !_streaming
        ? _muted
        : (health >= 2 ? _red : (health == 1 ? _amber : _green));
    final healthLabel = health >= 2
        ? 'Crítica ${(congestion * 100).round()}%'
        : (health == 1 ? 'Inestable ${(congestion * 100).round()}%' : 'Óptima');
    final allMuted =
        _audioChannels.isNotEmpty &&
        _audioChannels.every((c) => c['muted'] == true);

    final outputsCard = _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _sectionHeading('SALIDAS DE PRODUCCIÓN', Icons.sensors_rounded),
          const SizedBox(height: 12),
          Row(
            children: [
              Expanded(
                child: _actionButton(
                  icon: _streaming
                      ? Icons.stop_circle_rounded
                      : Icons.wifi_tethering_rounded,
                  label: _streaming
                      ? 'DETENER (${_formatHms(streamSec)})'
                      : 'TRANSMITIR',
                  color: _streaming ? _red : _green,
                  onPressed: _confirmStreamToggle,
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: _actionButton(
                  icon: _recording
                      ? Icons.stop_rounded
                      : Icons.fiber_manual_record_rounded,
                  label: _recording
                      ? 'PARAR (${_formatHms(recSec)})'
                      : 'GRABAR',
                  color: _recording ? _red : _amber,
                  onPressed: () => _execObsAction(
                    {'action': 'toggle_record'},
                    successToast: _recording
                        ? 'Grabación detenida'
                        : 'Grabación iniciada',
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(
                child: _actionButton(
                  icon: Icons.replay_30_rounded,
                  label: _replayActive ? 'PARAR REPLAY' : 'REPLAY 30S',
                  color: _replayActive ? _green : _blue,
                  onPressed: () => _execObsAction(
                    {'action': 'toggle_replay'},
                    successToast: _replayActive
                        ? 'Replay detenido'
                        : 'Replay 30s activado',
                  ),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: _actionButton(
                  icon: Icons.save_alt_rounded,
                  label: 'GUARDAR CLIP',
                  color: _purple,
                  onPressed: () => _execObsAction(
                    {'action': 'save_replay'},
                    successToast: 'Clip de repetición guardado',
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          _metricRow([
            _metric('FPS', '$fps fps', Icons.speed_rounded),
            _metric(
              'Bitrate',
              _streaming && adaptiveKbps > 0 && adaptiveKbps < bitrate - 300
                  ? '$bitrate kbps (AIMD $adaptiveKbps)'
                  : '$bitrate kbps',
              Icons.bolt_rounded,
              healthColor,
            ),
            _metric(
              'Red',
              _streaming
                  ? '$healthLabel${dropped > 0 ? ' · $dropped drop' : ''}'
                  : 'En espera',
              Icons.network_check_rounded,
              healthColor,
            ),
            _metric(
              'Salud',
              tempC > 0
                  ? '${tempC.toStringAsFixed(1)}°C${battery >= 0 ? ' · $battery%' : ''}'
                  : (battery >= 0 ? '$battery%' : 'OK'),
              Icons.monitor_heart_rounded,
              tempC >= 43 ? _red : _green,
            ),
          ]),
        ],
      ),
    );

    final quickCard = _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _sectionHeading('CONTROL RÁPIDO', Icons.tune_rounded),
          const SizedBox(height: 8),
          _quickRow(
            'Modo Estudio (Preview + Program)',
            _studioMode
                ? 'Activo · PREVIEW: $_previewScene'
                : 'Desactivado (corte directo)',
            Icons.view_column_rounded,
            _studioMode ? _green : _blue,
            () => _execObsAction({'action': 'toggle_studio'}),
          ),
          _quickRow(
            'Audio Maestro',
            allMuted ? 'Todas las pistas silenciadas' : 'Audio activo',
            allMuted ? Icons.mic_off_rounded : Icons.mic_rounded,
            allMuted ? _red : _green,
            () async {
              for (final ch in _audioChannels) {
                await _execObsAction({
                  'action': 'set_mute',
                  'source': '${ch['name'] ?? ''}',
                  'muted': !allMuted,
                });
              }
            },
          ),
          _quickRow(
            'Moscas Globales (DSK 1–4)',
            '${_bugs.where((b) => b['visible'] == true).length} activas en pantalla',
            Icons.branding_watermark_rounded,
            _amber,
            () => setState(() => _page = 4),
          ),
          _quickRow(
            'VTuber / Avatar',
            _activeVtuberGesture.isNotEmpty
                ? 'Último gesto: $_activeVtuberGesture'
                : 'Gestos, expresiones y encuadre',
            Icons.face_rounded,
            _purple,
            () => setState(() => _page = 6),
          ),
        ],
      ),
    );

    final scenesCard = _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(child: _sectionHeading('ESCENAS', Icons.layers_rounded)),
              TextButton(
                onPressed: () => setState(() => _page = 1),
                child: const Text('VER TODAS'),
              ),
            ],
          ),
          const SizedBox(height: 8),
          _sceneGrid(compact: true),
        ],
      ),
    );

    if (!wide) {
      return Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _pageTitle(
            'Operación en vivo',
            'Producción',
            'Controla salidas, escenas y estado de OBS Studio.',
          ),
          outputsCard,
          const SizedBox(height: 12),
          quickCard,
          const SizedBox(height: 12),
          scenesCard,
        ],
      );
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _pageTitle(
          'Operación en vivo',
          'Producción',
          'Controla salidas, escenas y telemetría en tiempo real.',
        ),
        outputsCard,
        const SizedBox(height: 14),
        Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Expanded(child: scenesCard),
            const SizedBox(width: 14),
            Expanded(child: quickCard),
          ],
        ),
      ],
    );
  }

  // ===========================================================================
  // PAGE 1: ESCENAS Y FUENTES
  // ===========================================================================

  Widget _scenesPage(bool wide) {
    final currentTransitionId = '${_state['transitionId'] ?? 'fade_transition'}';
    final currentDuration = (_state['transitionDuration'] as num?)?.toInt() ?? 300;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _pageTitle(
          'Cortes, transiciones y capas',
          'Escenas y Fuentes',
          _studioMode
              ? 'Modo Estudio activo: toca para Preview, mantén para Program o usa CUT / TAKE.'
              : 'Toca cualquier escena para pasarla al aire inmediatamente.',
        ),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _metricRow([
                _metric('PROGRAM', _programScene, Icons.circle, _red),
                _metric(
                  'PREVIEW',
                  _studioMode ? _previewScene : 'Directo',
                  Icons.visibility_rounded,
                  _green,
                ),
                _metric(
                  'TRANSICIÓN',
                  '${_state['transitionName'] ?? 'Fundido'} · ${currentDuration}ms',
                  Icons.swap_horiz_rounded,
                ),
              ]),
              const SizedBox(height: 14),
              Row(
                children: [
                  Expanded(
                    child: DropdownButtonFormField<String>(
                      initialValue: _obsTransitions.any(
                        (t) => t.$1 == currentTransitionId,
                      )
                          ? currentTransitionId
                          : _obsTransitions.first.$1,
                      isExpanded: true,
                      decoration: _inputDecoration('Transición'),
                      items: [
                        for (final t in _obsTransitions)
                          DropdownMenuItem(
                            value: t.$1,
                            child: Text(
                              t.$2,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                      ],
                      onChanged: (v) {
                        if (v != null) {
                          unawaited(
                            _execObsAction({
                              'action': 'set_transition',
                              'id': v,
                              'duration': currentDuration,
                            }),
                          );
                        }
                      },
                    ),
                  ),
                  const SizedBox(width: 10),
                  FilledButton.tonalIcon(
                    onPressed: () =>
                        _execObsAction({'action': 'toggle_studio'}),
                    icon: Icon(
                      _studioMode
                          ? Icons.view_column_rounded
                          : Icons.crop_landscape_rounded,
                      size: 17,
                    ),
                    label: Text(_studioMode ? 'Estudio ON' : 'Estudio OFF'),
                  ),
                ],
              ),
              const SizedBox(height: 16),
              _sceneGrid(compact: false),
              const SizedBox(height: 16),
              Row(
                children: [
                  Expanded(
                    child: _actionButton(
                      icon: Icons.content_cut_rounded,
                      label: 'CUT (CORTE)',
                      color: _blue,
                      onPressed: _performCut,
                    ),
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: _actionButton(
                      icon: Icons.play_arrow_rounded,
                      label: 'TAKE (TRANSICIÓN)',
                      color: _red,
                      onPressed: () => _execObsAction({'action': 'transition'}),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        _sourcesCard(),
      ],
    );
  }

  Widget _sceneGrid({required bool compact}) {
    final names = _sceneNames;
    if (names.isEmpty) {
      return const Text(
        'No hay escenas disponibles.',
        style: TextStyle(color: _muted),
      );
    }
    return LayoutBuilder(
      builder: (context, constraints) {
        final columns = compact
            ? (constraints.maxWidth > 620 ? 4 : 2)
            : (constraints.maxWidth > 800 ? 4 : 3);
        return GridView.builder(
          shrinkWrap: true,
          physics: const NeverScrollableScrollPhysics(),
          itemCount: names.length,
          gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
            crossAxisCount: columns,
            mainAxisExtent: 72,
            crossAxisSpacing: 9,
            mainAxisSpacing: 9,
          ),
          itemBuilder: (_, index) {
            final name = names[index];
            final isProgram = name == _programScene;
            final isPreview = _studioMode && name == _previewScene;
            final color = isProgram
                ? _red
                : isPreview
                ? _green
                : _border;
            return InkWell(
              borderRadius: BorderRadius.circular(13),
              onTap: () => _execObsAction({
                'action': 'switch_scene',
                'scene': name,
              }),
              onLongPress: () => _execObsAction({
                'action': 'set_program_scene',
                'scene': name,
              }, successToast: 'Program: $name'),
              child: Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 10,
                  vertical: 8,
                ),
                decoration: BoxDecoration(
                  color: isProgram
                      ? _red.withValues(alpha: 0.12)
                      : isPreview
                      ? _green.withValues(alpha: 0.10)
                      : _raised,
                  borderRadius: BorderRadius.circular(13),
                  border: Border.all(
                    color: color.withValues(alpha: 0.65),
                    width: isProgram || isPreview ? 1.5 : 1,
                  ),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    Row(
                      children: [
                        Icon(
                          isProgram
                              ? Icons.circle
                              : isPreview
                              ? Icons.visibility_rounded
                              : Icons.movie_outlined,
                          color: color,
                          size: 13,
                        ),
                        const Spacer(),
                        if (isProgram)
                          const Text(
                            'PGM',
                            style: TextStyle(
                              color: _red,
                              fontSize: 9,
                              fontWeight: FontWeight.w900,
                            ),
                          )
                        else if (isPreview)
                          const Text(
                            'PVW',
                            style: TextStyle(
                              color: _green,
                              fontSize: 9,
                              fontWeight: FontWeight.w900,
                            ),
                          ),
                      ],
                    ),
                    Text(
                      name,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontSize: 11.5,
                        fontWeight: FontWeight.w800,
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

  Widget _sourcesCard() {
    if (_sources.isEmpty) {
      return _card(
        child: const Text(
          'Sin fuentes en la escena seleccionada.',
          style: TextStyle(color: _muted, fontSize: 12),
        ),
      );
    }
    return _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _sectionHeading(
            'FUENTES EN ${_studioMode ? _previewScene : _programScene}',
            Icons.video_library_rounded,
          ),
          const SizedBox(height: 8),
          for (final src in _sources)
            Container(
              margin: const EdgeInsets.only(bottom: 7),
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
              decoration: BoxDecoration(
                color: _raised.withValues(alpha: 0.72),
                borderRadius: BorderRadius.circular(11),
                border: Border.all(color: _border),
              ),
              child: Row(
                children: [
                  Icon(
                    src['visible'] == true
                        ? Icons.visibility_rounded
                        : Icons.visibility_off_rounded,
                    size: 18,
                    color: src['visible'] == true ? _green : _muted,
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '${src['name'] ?? 'Fuente'}',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                            fontSize: 12.5,
                            fontWeight: FontWeight.w800,
                          ),
                        ),
                        Text(
                          '${src['kind'] ?? ''}',
                          style: const TextStyle(color: _muted, fontSize: 10),
                        ),
                      ],
                    ),
                  ),
                  IconButton(
                    tooltip: 'Ajustar al lienzo',
                    icon: const Icon(
                      Icons.fit_screen_rounded,
                      size: 18,
                      color: _blue,
                    ),
                    onPressed: () => _execSceneSourceAction({
                      'action': 'fit_source',
                      'id': src['id'],
                    }, successToast: 'Fuente ajustada al lienzo'),
                  ),
                  IconButton(
                    tooltip: src['locked'] == true ? 'Desbloquear' : 'Bloquear',
                    icon: Icon(
                      src['locked'] == true
                          ? Icons.lock_rounded
                          : Icons.lock_open_rounded,
                      size: 18,
                      color: src['locked'] == true ? _amber : _muted,
                    ),
                    onPressed: () => _execSceneSourceAction({
                      'action': 'set_source_locked',
                      'id': src['id'],
                      'locked': src['locked'] != true,
                    }),
                  ),
                  Switch.adaptive(
                    value: src['visible'] == true,
                    activeThumbColor: _green,
                    onChanged: (v) => _execObsAction({
                      'action': 'set_source_visible',
                      'id': src['id'],
                      'visible': v,
                    }),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  // ===========================================================================
  // PAGE 2: GRÁFICOS EN VIVO (MARCADOR, CRONÓMETRO, LOWER THIRD, TÍTULOS)
  // ===========================================================================

  Widget _graphicsPage(bool wide) {
    final sb = _scoreboardCard();
    final tm = _timerCard();
    final lt = _lowerThirdCard();
    final at = _advancedTitleCard();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _pageTitle(
          'Overlays de producción OBS',
          'Gráficos en Vivo',
          'Controla Marcador, Cronómetro, Lower Third y Títulos Animados en tiempo real.',
        ),
        LayoutBuilder(
          builder: (_, c) {
            final twoCols = wide || c.maxWidth > 640;
            if (!twoCols) {
              return Column(
                children: [
                  sb,
                  const SizedBox(height: 12),
                  tm,
                  const SizedBox(height: 12),
                  lt,
                  const SizedBox(height: 12),
                  at,
                ],
              );
            }
            return Column(
              children: [
                Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Expanded(child: sb),
                    const SizedBox(width: 12),
                    Expanded(child: tm),
                  ],
                ),
                const SizedBox(height: 12),
                Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Expanded(child: lt),
                    const SizedBox(width: 12),
                    Expanded(child: at),
                  ],
                ),
              ],
            );
          },
        ),
      ],
    );
  }

  Widget _scoreboardCard() {
    final visible = _scoreboard['visible'] == true;
    final clockRunning = _scoreboard['clockRunning'] == true;
    return _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: _sectionHeading('MARCADOR', Icons.sports_score_rounded),
              ),
              Switch.adaptive(
                value: visible,
                activeThumbColor: _green,
                onChanged: (v) =>
                    _execGraphicsAction({'action': 'sb_update', 'visible': v}),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(child: _textField(_sbHomeCtrl, 'Local')),
              const SizedBox(width: 8),
              Expanded(child: _textField(_sbAwayCtrl, 'Visitante')),
            ],
          ),
          const SizedBox(height: 12),
          Row(
            children: [
              Expanded(
                child: _scoreColumn(
                  'home',
                  '${_scoreboard['homeScore'] ?? 0}',
                  _sbHomeCtrl.text.isEmpty ? 'LOCAL' : _sbHomeCtrl.text,
                ),
              ),
              const Padding(
                padding: EdgeInsets.symmetric(horizontal: 10),
                child: Text('—', style: TextStyle(color: _muted, fontSize: 22)),
              ),
              Expanded(
                child: _scoreColumn(
                  'away',
                  '${_scoreboard['awayScore'] ?? 0}',
                  _sbAwayCtrl.text.isEmpty ? 'VISITA' : _sbAwayCtrl.text,
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          Row(
            children: [
              Expanded(child: _textField(_sbPeriodCtrl, 'Periodo (1T)')),
              const SizedBox(width: 8),
              Expanded(child: _textField(_sbLeagueCtrl, 'Liga / Evento')),
            ],
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(
                child: _actionButton(
                  icon: clockRunning
                      ? Icons.pause_rounded
                      : Icons.play_arrow_rounded,
                  label: 'RELOJ ${_scoreboard['clockText'] ?? '00:00'}',
                  color: clockRunning ? _amber : _green,
                  onPressed: () => _execGraphicsAction({
                    'action': 'sb_clock',
                    'op': 'toggle',
                  }),
                ),
              ),
              const SizedBox(width: 8),
              _tinyControl(
                Icons.replay_rounded,
                () => _execGraphicsAction({'action': 'sb_reset'}),
              ),
            ],
          ),
          const SizedBox(height: 8),
          _actionButton(
            icon: Icons.save_rounded,
            label: 'ACTUALIZAR MARCADOR',
            color: _blue,
            onPressed: () => _execGraphicsAction({
              'action': 'sb_update',
              'homeName': _sbHomeCtrl.text,
              'awayName': _sbAwayCtrl.text,
              'period': _sbPeriodCtrl.text,
              'league': _sbLeagueCtrl.text,
              'visible': true,
            }, successToast: 'Marcador actualizado'),
          ),
        ],
      ),
    );
  }

  Widget _scoreColumn(String team, String score, String name) => Column(
    children: [
      Text(
        name.toUpperCase(),
        maxLines: 1,
        overflow: TextOverflow.ellipsis,
        style: const TextStyle(
          color: _muted,
          fontSize: 9.5,
          fontWeight: FontWeight.w900,
        ),
      ),
      const SizedBox(height: 4),
      Text(
        score,
        style: const TextStyle(fontSize: 34, fontWeight: FontWeight.w900),
      ),
      Row(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          _tinyControl(
            Icons.remove_rounded,
            () => _execGraphicsAction({
              'action': 'sb_score',
              'team': team,
              'delta': -1,
            }),
          ),
          const SizedBox(width: 7),
          _tinyControl(
            Icons.add_rounded,
            () => _execGraphicsAction({
              'action': 'sb_score',
              'team': team,
              'delta': 1,
            }),
            primary: true,
          ),
        ],
      ),
    ],
  );

  Widget _timerCard() {
    final visible = _timer['visible'] == true;
    final running = _timer['running'] == true;
    final mode = '${_timer['mode'] ?? 'countdown'}';
    return _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: _sectionHeading('CRONÓMETRO', Icons.timer_rounded),
              ),
              Switch.adaptive(
                value: visible,
                activeThumbColor: _green,
                onChanged: (v) =>
                    _execGraphicsAction({'action': 'tm_update', 'visible': v}),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Center(
            child: Text(
              '${_timer['currentText'] ?? '05:00'}',
              style: const TextStyle(
                fontSize: 44,
                fontWeight: FontWeight.w800,
                fontFeatures: [FontFeature.tabularFigures()],
              ),
            ),
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(
                child: _actionButton(
                  icon: running
                      ? Icons.pause_rounded
                      : Icons.play_arrow_rounded,
                  label: running ? 'PAUSAR' : 'INICIAR',
                  color: running ? _amber : _green,
                  onPressed: () => _execGraphicsAction({
                    'action': 'tm_control',
                    'op': 'toggle',
                  }),
                ),
              ),
              const SizedBox(width: 8),
              _tinyControl(
                Icons.replay_rounded,
                () => _execGraphicsAction({
                  'action': 'tm_control',
                  'op': 'reset',
                }),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              Expanded(
                child: OutlinedButton(
                  onPressed: () => _execGraphicsAction({
                    'action': 'tm_control',
                    'op': 'add_sec',
                    'seconds': -60,
                  }),
                  child: const Text('−1 MIN'),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: OutlinedButton(
                  onPressed: () => _execGraphicsAction({
                    'action': 'tm_control',
                    'op': 'add_sec',
                    'seconds': 60,
                  }),
                  child: const Text('+1 MIN'),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              Expanded(
                child: ChoiceChip(
                  label: const Text('Regresiva'),
                  selected: mode == 'countdown',
                  onSelected: (_) => _execGraphicsAction({
                    'action': 'tm_update',
                    'mode': 'countdown',
                  }),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: ChoiceChip(
                  label: const Text('Cronómetro'),
                  selected: mode == 'stopwatch',
                  onSelected: (_) => _execGraphicsAction({
                    'action': 'tm_update',
                    'mode': 'stopwatch',
                  }),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          _textField(_tmLabelCtrl, 'Etiqueta superior'),
          const SizedBox(height: 8),
          _textField(_tmDoneCtrl, 'Texto al finalizar'),
          const SizedBox(height: 8),
          _actionButton(
            icon: Icons.check_rounded,
            label: 'GUARDAR TEXTOS',
            color: _blue,
            onPressed: () => _execGraphicsAction({
              'action': 'tm_update',
              'label': _tmLabelCtrl.text,
              'doneText': _tmDoneCtrl.text,
            }, successToast: 'Cronómetro actualizado'),
          ),
        ],
      ),
    );
  }

  Widget _lowerThirdCard() {
    final visible = _lowerThird['visible'] == true;
    final presets = _maps(_lowerThird['presets']);
    return _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: _sectionHeading(
                  'CINTILLO / LOWER THIRD',
                  Icons.subtitles_rounded,
                ),
              ),
              Switch.adaptive(
                value: visible,
                activeThumbColor: _green,
                onChanged: (_) => _execGraphicsAction({'action': 'lt_toggle'}),
              ),
            ],
          ),
          const SizedBox(height: 10),
          _textField(_ltBadgeCtrl, 'Etiqueta (ej. EN VIVO)'),
          const SizedBox(height: 8),
          _textField(_ltTitleCtrl, 'Título / Nombre'),
          const SizedBox(height: 8),
          _textField(_ltSubtitleCtrl, 'Subtítulo / Cargo'),
          const SizedBox(height: 10),
          _actionButton(
            icon: Icons.publish_rounded,
            label: 'PUBLICAR EN PROGRAM',
            color: _blue,
            onPressed: () => _execGraphicsAction({
              'action': 'lt_update',
              'badge': _ltBadgeCtrl.text,
              'title': _ltTitleCtrl.text,
              'subtitle': _ltSubtitleCtrl.text,
              'visible': true,
            }, successToast: 'Lower Third en pantalla'),
          ),
          if (presets.isNotEmpty) ...[
            const SizedBox(height: 10),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                for (int i = 0; i < presets.length; i++)
                  ActionChip(
                    label: Text(
                      '${presets[i]['title'] ?? 'Preset ${i + 1}'}',
                      style: const TextStyle(fontSize: 11),
                    ),
                    onPressed: () => _execGraphicsAction({
                      'action': 'lt_apply_preset',
                      'index': i,
                    }),
                  ),
              ],
            ),
          ],
        ],
      ),
    );
  }

  Widget _advancedTitleCard() {
    final onAir = _advTitle['onAir'] == true;
    return _card(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: _sectionHeading(
                  'TÍTULO ANIMADO',
                  Icons.title_rounded,
                ),
              ),
              _pill(onAir ? 'AL AIRE' : 'OCULTO', onAir ? _red : _muted),
            ],
          ),
          const SizedBox(height: 10),
          _textField(_atBadgeCtrl, 'Etiqueta'),
          const SizedBox(height: 8),
          _textField(_atTitleCtrl, 'Título principal'),
          const SizedBox(height: 8),
          _textField(_atSubtitleCtrl, 'Subtítulo'),
          const SizedBox(height: 8),
          _textField(_atTickerCtrl, 'Cinta / Ticker'),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(
                child: _actionButton(
                  icon: Icons.save_rounded,
                  label: 'ACTUALIZAR',
                  color: _blue,
                  onPressed: () => _execGraphicsAction({
                    'action': 'at_update',
                    'badge': _atBadgeCtrl.text,
                    'title': _atTitleCtrl.text,
                    'subtitle': _atSubtitleCtrl.text,
                    'ticker': _atTickerCtrl.text,
                  }, successToast: 'Título actualizado'),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: _actionButton(
                  icon: onAir
                      ? Icons.visibility_off_rounded
                      : Icons.play_arrow_rounded,
                  label: onAir ? 'OCULTAR' : 'LANZAR AL AIRE',
                  color: onAir ? _amber : _green,
                  onPressed: () => _execGraphicsAction({
                    'action': 'at_trigger',
                    'onAir': !onAir,
                  }),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  // ===========================================================================
  // PAGE 3: BIBLIA (OBS BIBLE DATABASE)
  // ===========================================================================

  Widget _biblePage(bool wide) {
    final versions = _maps(_bible['versions']);
    final activeVer = '${_bible['version'] ?? ''}';
    final bbVisible = _bible['visible'] == true;
    final activeRef = '${_bible['ref'] ?? ''}';
    final activeText = '${_bible['text'] ?? ''}';

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _pageTitle(
          'Proyección bíblica en vivo',
          'Biblia',
          'Selecciona libro y capítulo o busca cualquier palabra para proyectar al instante.',
        ),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: _sectionHeading(
                      activeRef.isNotEmpty ? activeRef : 'VERSÍCULO ACTIVO',
                      Icons.menu_book_rounded,
                    ),
                  ),
                  Switch.adaptive(
                    value: bbVisible,
                    activeThumbColor: _green,
                    onChanged: (_) =>
                        _execGraphicsAction({'action': 'bb_toggle'}),
                  ),
                ],
              ),
              if (activeText.isNotEmpty) ...[
                const SizedBox(height: 8),
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.all(12),
                  decoration: BoxDecoration(
                    color: _raised,
                    borderRadius: BorderRadius.circular(11),
                    border: Border.all(
                      color: bbVisible
                          ? _green.withValues(alpha: 0.45)
                          : _border,
                    ),
                  ),
                  child: Text(
                    activeText,
                    style: const TextStyle(fontSize: 13, height: 1.4),
                  ),
                ),
              ],
              const SizedBox(height: 10),
              Row(
                children: [
                  Expanded(
                    child: _actionButton(
                      icon: Icons.navigate_before_rounded,
                      label: 'ANTERIOR',
                      color: _blue,
                      onPressed: () => _execGraphicsAction({
                        'action': 'bb_step',
                        'delta': -1,
                      }),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: _actionButton(
                      icon: Icons.navigate_next_rounded,
                      label: 'SIGUIENTE',
                      color: _green,
                      onPressed: () => _execGraphicsAction({
                        'action': 'bb_step',
                        'delta': 1,
                      }),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (versions.isNotEmpty) ...[
                DropdownButtonFormField<String>(
                  initialValue: versions.any((v) => '${v['id']}' == activeVer)
                      ? activeVer
                      : '${versions.first['id']}',
                  isExpanded: true,
                  decoration: _inputDecoration('Versión bíblica'),
                  items: [
                    for (final v in versions)
                      DropdownMenuItem(
                        value: '${v['id']}',
                        child: Text(
                          '${v['name'] ?? v['id']}',
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                  ],
                  onChanged: (val) async {
                    if (val == null) return;
                    await _execGraphicsAction({
                      'action': 'bb_set_version',
                      'version': val,
                    });
                    await _loadBibleBooks();
                  },
                ),
                const SizedBox(height: 10),
              ],
              Row(
                children: [
                  Expanded(
                    child: DropdownButtonFormField<int>(
                      initialValue: _bibleBooks.isNotEmpty
                          ? _selectedBibleBook.clamp(0, _bibleBooks.length - 1)
                          : null,
                      isExpanded: true,
                      decoration: _inputDecoration('Libro'),
                      items: [
                        for (int i = 0; i < _bibleBooks.length; i++)
                          DropdownMenuItem(
                            value: i,
                            child: Text(
                              _bibleBooks[i],
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                      ],
                      onChanged: (val) {
                        if (val != null) {
                          unawaited(_loadBibleChapter(val, 1));
                        }
                      },
                    ),
                  ),
                  const SizedBox(width: 9),
                  SizedBox(
                    width: 112,
                    child: DropdownButtonFormField<int>(
                      initialValue: _selectedBibleChapter.clamp(
                        1,
                        _selectedBibleChapterCount,
                      ),
                      isExpanded: true,
                      decoration: _inputDecoration('Cap.'),
                      items: [
                        for (int c = 1; c <= _selectedBibleChapterCount; c++)
                          DropdownMenuItem(value: c, child: Text('$c')),
                      ],
                      onChanged: (val) {
                        if (val != null) {
                          unawaited(_loadBibleChapter(_selectedBibleBook, val));
                        }
                      },
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              TextField(
                controller: _bibleSearchCtrl,
                decoration: _inputDecoration('Buscar texto bíblico...').copyWith(
                  prefixIcon: const Icon(Icons.search_rounded),
                  suffixIcon: IconButton(
                    icon: const Icon(Icons.close_rounded),
                    onPressed: () {
                      _bibleSearchCtrl.clear();
                      setState(() => _bibleSearchResults = []);
                    },
                  ),
                ),
                onSubmitted: _searchBible,
              ),
              const SizedBox(height: 12),
              if (_bibleLoadingVerses)
                const Center(
                  child: Padding(
                    padding: EdgeInsets.all(16),
                    child: CircularProgressIndicator(),
                  ),
                )
              else if (_bibleSearchResults.isNotEmpty)
                for (final v in _bibleSearchResults.take(20)) _bibleVerseTile(v)
              else
                for (final v in _bibleVerses) _bibleVerseTile(v),
            ],
          ),
        ),
      ],
    );
  }

  Widget _bibleVerseTile(Map<String, dynamic> verse) {
    final book = (verse['book'] as num?)?.toInt() ?? _selectedBibleBook;
    final chapter =
        (verse['chapter'] as num?)?.toInt() ?? _selectedBibleChapter;
    final vNum = (verse['verse'] as num?)?.toInt() ?? 1;
    final ref = '${verse['ref'] ?? '$chapter:$vNum'}';
    final isCurrent =
        book == (_bible['book'] as num?)?.toInt() &&
        chapter == (_bible['chapter'] as num?)?.toInt() &&
        vNum == (_bible['verse'] as num?)?.toInt();

    return InkWell(
      borderRadius: BorderRadius.circular(10),
      onTap: () => _execGraphicsAction({
        'action': 'bb_set',
        'book': book,
        'chapter': chapter,
        'verse': vNum,
        'verseEnd': vNum,
        'visible': true,
      }, successToast: 'Proyectado: $ref'),
      child: Container(
        margin: const EdgeInsets.only(bottom: 6),
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 9),
        decoration: BoxDecoration(
          color: isCurrent
              ? _blue.withValues(alpha: 0.16)
              : _raised.withValues(alpha: 0.72),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: isCurrent ? _blue : _border),
        ),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            SizedBox(
              width: 34,
              child: Text(
                '$vNum',
                style: TextStyle(
                  color: isCurrent ? _green : _blue,
                  fontWeight: FontWeight.w900,
                ),
              ),
            ),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  if (_bibleSearchResults.isNotEmpty)
                    Text(
                      ref,
                      style: const TextStyle(
                        color: _blue,
                        fontSize: 10.5,
                        fontWeight: FontWeight.w800,
                      ),
                    ),
                  Text(
                    '${verse['text'] ?? ''}',
                    style: const TextStyle(fontSize: 12.5, height: 1.4),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 8),
            const Icon(Icons.send_rounded, color: _green, size: 16),
          ],
        ),
      ),
    );
  }

  // ===========================================================================
  // PAGE 4: MOSCAS (DSK 1-4), VERTICAL 9:16 & MULTISTREAM
  // ===========================================================================

  Widget _moscasVerticalPage(bool wide) {
    final vScenes = (_vertical['scenes'] is List)
        ? (_vertical['scenes'] as List).map((e) => '$e').toList()
        : <String>[];
    final vActive = '${_vertical['activeScene'] ?? ''}';
    final vLive = _vertical['active'] == true;
    final vRec = _vertical['recording'] == true;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _pageTitle(
          'Superposiciones y salidas extra',
          'Moscas · Vertical 9:16 · Multistream',
          'Activa Moscas globales DSK, controla el lienzo Vertical 9:16 y destinos adicionales.',
        ),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _sectionHeading(
                'MOSCAS GLOBALES (DSK 1–4)',
                Icons.branding_watermark_rounded,
              ),
              const SizedBox(height: 10),
              if (_bugs.isEmpty)
                const Text(
                  'Sin moscas configuradas aún en OBS Studio.',
                  style: TextStyle(color: _muted, fontSize: 12),
                )
              else
                Wrap(
                  spacing: 10,
                  runSpacing: 10,
                  children: [
                    for (final b in _bugs)
                      SizedBox(
                        width: 170,
                        child: _actionButton(
                          icon: b['visible'] == true
                              ? Icons.visibility_rounded
                              : Icons.visibility_off_rounded,
                          label:
                              'MOSCA ${(b['index'] as num? ?? 0).toInt() + 1}${b['assigned'] == true ? '' : ' (vacía)'}',
                          color: b['visible'] == true ? _green : _muted,
                          onPressed: () => _execObsAction({
                            'action': 'toggle_bug',
                            'index': (b['index'] as num? ?? 0).toInt(),
                          }),
                        ),
                      ),
                  ],
                ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              _sectionHeading(
                'ESTUDIO VERTICAL 9:16',
                Icons.stay_current_portrait_rounded,
              ),
              const SizedBox(height: 10),
              Row(
                children: [
                  Expanded(
                    child: _actionButton(
                      icon: vLive
                          ? Icons.stop_circle_rounded
                          : Icons.wifi_tethering_rounded,
                      label: vLive ? 'PARAR LIVE 9:16' : 'EMITIR 9:16',
                      color: vLive ? _red : _green,
                      onPressed: () => _execMultistreamAction({
                        'action': vLive ? 'vertical_stop' : 'vertical_start',
                      }),
                    ),
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: _actionButton(
                      icon: vRec
                          ? Icons.stop_rounded
                          : Icons.fiber_manual_record_rounded,
                      label: vRec ? 'PARAR REC 9:16' : 'GRABAR 9:16',
                      color: vRec ? _red : _amber,
                      onPressed: () => _execMultistreamAction({
                        'action': vRec
                            ? 'vertical_rec_stop'
                            : 'vertical_rec_start',
                      }),
                    ),
                  ),
                ],
              ),
              if (vScenes.isNotEmpty) ...[
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    for (final sc in vScenes)
                      ChoiceChip(
                        label: Text(sc),
                        selected: sc == vActive,
                        onSelected: (_) => _execMultistreamAction({
                          'action': 'vertical_switch_scene',
                          'scene': sc,
                        }),
                      ),
                  ],
                ),
              ],
            ],
          ),
        ),
        if (_extraTargets.isNotEmpty) ...[
          const SizedBox(height: 12),
          _card(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                _sectionHeading(
                  'DESTINOS MULTISTREAM',
                  Icons.hub_rounded,
                ),
                const SizedBox(height: 8),
                for (final t in _extraTargets)
                  _quickRow(
                    '${t['name'] ?? 'Destino'}',
                    t['active'] == true ? 'Transmitiendo' : 'Detenido',
                    Icons.podcasts_rounded,
                    t['active'] == true ? _green : _muted,
                    () => _execMultistreamAction({
                      'action': t['active'] == true
                          ? 'stop_target'
                          : 'start_target',
                      'id': t['id'],
                    }),
                    trailing: Switch.adaptive(
                      value: t['active'] == true,
                      activeThumbColor: _green,
                      onChanged: (v) => _execMultistreamAction({
                        'action': v ? 'start_target' : 'stop_target',
                        'id': t['id'],
                      }),
                    ),
                  ),
              ],
            ),
          ),
        ],
      ],
    );
  }

  // ===========================================================================
  // PAGE 5: AUDIO (MEZCLADOR MULTICANAL + VÚMETROS EN VIVO)
  // ===========================================================================

  Widget _audioPage(bool wide) {
    final allMuted =
        _audioChannels.isNotEmpty &&
        _audioChannels.every((c) => c['muted'] == true);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _pageTitle(
          'Mezclador multicanal OBS',
          'Audio',
          'Ajusta ganancia, silencio y vúmetros estéreo L/R en tiempo real.',
        ),
        _card(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: _sectionHeading(
                      'CANALES DE AUDIO (${_audioChannels.length})',
                      Icons.graphic_eq_rounded,
                    ),
                  ),
                  FilledButton.tonalIcon(
                    onPressed: () async {
                      for (final ch in _audioChannels) {
                        await _execObsAction({
                          'action': 'set_mute',
                          'source': '${ch['name'] ?? ''}',
                          'muted': !allMuted,
                        });
                      }
                    },
                    icon: Icon(
                      allMuted ? Icons.volume_up_rounded : Icons.volume_off_rounded,
                      size: 16,
                    ),
                    label: Text(allMuted ? 'Activar todo' : 'Silenciar todo'),
                  ),
                ],
              ),
              const SizedBox(height: 12),
              if (_audioChannels.isEmpty)
                const Text(
                  'No hay pistas de audio activas.',
                  style: TextStyle(color: _muted),
                )
              else
                for (final ch in _audioChannels) _audioChannelTile(ch),
            ],
          ),
        ),
      ],
    );
  }

  Widget _audioChannelTile(Map<String, dynamic> ch) {
    final name = '${ch['name'] ?? 'Audio'}';
    final muted = ch['muted'] == true;
    final vol =
        _draggingVolumes[name] ??
        ((ch['volume'] as num?)?.toDouble() ?? 1.0).clamp(0.0, 1.0);
    final lvl = _map(_audioLevels[name]);
    final peakL = muted
        ? 0.0
        : _dbToLinear((lvl['peakL'] as num?)?.toDouble() ?? -60.0);
    final peakR = muted
        ? 0.0
        : _dbToLinear((lvl['peakR'] as num?)?.toDouble() ?? -60.0);

    return Container(
      margin: const EdgeInsets.only(bottom: 10),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: _raised.withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
          color: muted ? _red.withValues(alpha: 0.4) : _border,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  name,
                  style: const TextStyle(
                    fontWeight: FontWeight.w800,
                    fontSize: 13,
                  ),
                ),
              ),
              Text(
                '${(vol * 100).round()}%',
                style: const TextStyle(color: _muted, fontSize: 11.5),
              ),
              const SizedBox(width: 6),
              InkWell(
                borderRadius: BorderRadius.circular(8),
                onTap: () => _execObsAction({
                  'action': 'toggle_vocal_pro',
                  'source': name,
                  'enabled': ch['vocalPro'] != true,
                }, successToast: ch['vocalPro'] == true
                    ? 'Voz Pro desactivada'
                    : 'Voz Pro activada'),
                child: Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 7,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: ch['vocalPro'] == true
                        ? _blue.withValues(alpha: 0.22)
                        : _panel,
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(
                      color: ch['vocalPro'] == true ? _blue : _border,
                    ),
                  ),
                  child: Text(
                    'VOZ PRO',
                    style: TextStyle(
                      fontSize: 9.5,
                      fontWeight: FontWeight.w900,
                      color: ch['vocalPro'] == true ? _blue : _muted,
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 4),
              IconButton(
                tooltip: muted ? 'Activar' : 'Silenciar',
                onPressed: () => _execObsAction({
                  'action': 'set_mute',
                  'source': name,
                  'muted': !muted,
                }),
                icon: Icon(
                  muted ? Icons.volume_off_rounded : Icons.volume_up_rounded,
                  color: muted ? _red : _green,
                  size: 20,
                ),
              ),
            ],
          ),
          Slider(
            value: vol,
            onChanged: (v) {
              setState(() => _draggingVolumes[name] = v);
              unawaited(
                _execObsAction({
                  'action': 'set_volume',
                  'source': name,
                  'volume': v,
                }),
              );
            },
            onChangeEnd: (v) async {
              await _execObsAction({
                'action': 'set_volume',
                'source': name,
                'volume': v,
              });
              if (mounted) setState(() => _draggingVolumes.remove(name));
            },
          ),
          _meterBar('L', peakL),
          const SizedBox(height: 5),
          _meterBar('R', peakR),
        ],
      ),
    );
  }

  Widget _meterBar(String label, double level) => Row(
    children: [
      SizedBox(
        width: 16,
        child: Text(
          label,
          style: const TextStyle(
            color: _muted,
            fontSize: 10,
            fontWeight: FontWeight.w900,
          ),
        ),
      ),
      Expanded(
        child: ClipRRect(
          borderRadius: BorderRadius.circular(99),
          child: LinearProgressIndicator(
            value: level.clamp(0.0, 1.0),
            minHeight: 7,
            backgroundColor: _panel,
            color: level > 0.9
                ? _red
                : level > 0.7
                ? _amber
                : _green,
          ),
        ),
      ),
    ],
  );

  // ===========================================================================
  // PAGE 6: VTUBER
  // ===========================================================================

  Widget _vtuberPage(bool wide) => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      _pageTitle(
        'Control remoto de avatar 3D / Live2D',
        'VTuber',
        'Dispara gestos, activa expresiones Live2D y cambia el encuadre en vivo.',
      ),
      _card(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _sectionHeading('GESTOS RÁPIDOS', Icons.waving_hand_rounded),
            const SizedBox(height: 12),
            Wrap(
              spacing: 9,
              runSpacing: 9,
              children: [
                for (final g in _vtuberGestures)
                  SizedBox(
                    width: 152,
                    child: _actionButton(
                      icon: g.$3,
                      label: g.$2.toUpperCase(),
                      color: _activeVtuberGesture == g.$1 ? _purple : _blue,
                      onPressed: () {
                        setState(
                          () => _activeVtuberGesture = g.$1 == 'reset'
                              ? ''
                              : g.$1,
                        );
                        unawaited(
                          _execVtuberAction({
                            'action': 'gesture',
                            'gesture': g.$1,
                            'durationMs': g.$1 == 'reset' ? 500 : 4500,
                          }, successToast: 'Gesto: ${g.$2}'),
                        );
                      },
                    ),
                  ),
              ],
            ),
          ],
        ),
      ),
      const SizedBox(height: 12),
      _card(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _sectionHeading('EXPRESIONES LIVE2D', Icons.mood_rounded),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final e in _vtuberExpressions)
                  FilterChip(
                    label: Text(e.$2),
                    selected: _vtuberExpr[e.$1] == true,
                    selectedColor: _purple.withValues(alpha: 0.25),
                    onSelected: (v) {
                      setState(() => _vtuberExpr[e.$1] = v);
                      unawaited(
                        _execVtuberAction({
                          'action': 'expression',
                          'expression': e.$1,
                          'active': v,
                        }),
                      );
                    },
                  ),
              ],
            ),
          ],
        ),
      ),
      const SizedBox(height: 12),
      _card(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _sectionHeading('ENCUADRE DE CÁMARA', Icons.crop_free_rounded),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final f in _vtuberFramings)
                  OutlinedButton(
                    onPressed: () => _execVtuberAction({
                      'action': 'framing',
                      'framing': f.$1,
                    }, successToast: 'Encuadre: ${f.$2}'),
                    child: Text(f.$2),
                  ),
              ],
            ),
          ],
        ),
      ),
    ],
  );

  // ===========================================================================
  // SHARED UI PRIMITIVES
  // ===========================================================================

  Widget _pageTitle(String eyebrow, String title, String subtitle) => Padding(
    padding: const EdgeInsets.only(bottom: 16),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          eyebrow.toUpperCase(),
          style: const TextStyle(
            color: _blue,
            letterSpacing: 1.2,
            fontSize: 9,
            fontWeight: FontWeight.w900,
          ),
        ),
        const SizedBox(height: 4),
        Text(
          title,
          style: const TextStyle(
            fontSize: 22,
            fontWeight: FontWeight.w900,
            letterSpacing: -0.4,
          ),
        ),
        const SizedBox(height: 4),
        Text(subtitle, style: const TextStyle(color: _muted, fontSize: 12)),
      ],
    ),
  );

  Widget _card({
    required Widget child,
    EdgeInsets padding = const EdgeInsets.all(15),
  }) => Container(
    width: double.infinity,
    padding: padding,
    decoration: BoxDecoration(
      color: _panel,
      borderRadius: BorderRadius.circular(16),
      border: Border.all(color: _border),
    ),
    child: child,
  );

  Widget _sectionHeading(String title, IconData icon) => Row(
    children: [
      Icon(icon, size: 16, color: _blue),
      const SizedBox(width: 8),
      Expanded(
        child: Text(
          title,
          style: const TextStyle(
            fontSize: 11,
            fontWeight: FontWeight.w900,
            letterSpacing: 0.6,
          ),
        ),
      ),
    ],
  );

  Widget _metric(
    String label,
    String value,
    IconData icon, [
    Color color = _muted,
  ]) => Expanded(
    child: Container(
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: _raised.withValues(alpha: 0.65),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(icon, size: 13, color: color),
          const SizedBox(height: 6),
          Text(
            label.toUpperCase(),
            style: const TextStyle(
              color: _muted,
              fontSize: 8,
              fontWeight: FontWeight.w800,
              letterSpacing: 0.6,
            ),
          ),
          const SizedBox(height: 2),
          Text(
            value,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(
              color: color == _muted ? _text : color,
              fontSize: 11,
              fontWeight: FontWeight.w800,
            ),
          ),
        ],
      ),
    ),
  );

  Widget _metricRow(List<Widget> metrics) => Row(
    children: [
      for (var i = 0; i < metrics.length; i++) ...[
        if (i > 0) const SizedBox(width: 8),
        metrics[i],
      ],
    ],
  );

  Widget _actionButton({
    required IconData icon,
    required String label,
    required Color color,
    required VoidCallback onPressed,
  }) => SizedBox(
    height: 44,
    child: FilledButton.icon(
      onPressed: onPressed,
      style: FilledButton.styleFrom(
        backgroundColor: color.withValues(alpha: 0.16),
        foregroundColor: color,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(11),
          side: BorderSide(color: color.withValues(alpha: 0.38)),
        ),
        padding: const EdgeInsets.symmetric(horizontal: 10),
      ),
      icon: Icon(icon, size: 17),
      label: FittedBox(
        fit: BoxFit.scaleDown,
        child: Text(
          label,
          style: const TextStyle(
            fontSize: 10.5,
            fontWeight: FontWeight.w900,
            letterSpacing: 0.4,
          ),
        ),
      ),
    ),
  );

  Widget _iconButton(
    IconData icon,
    String tooltip,
    Future<void> Function() action,
  ) => Tooltip(
    message: tooltip,
    child: InkWell(
      onTap: () => unawaited(action()),
      borderRadius: BorderRadius.circular(10),
      child: Container(
        width: 38,
        height: 38,
        decoration: BoxDecoration(
          color: _raised,
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: _border),
        ),
        child: Icon(icon, color: _blue, size: 18),
      ),
    ),
  );

  Widget _tinyControl(
    IconData icon,
    VoidCallback onPressed, {
    bool primary = false,
  }) => SizedBox(
    width: 38,
    height: 36,
    child: Material(
      color: primary ? _blue : _raised,
      borderRadius: BorderRadius.circular(10),
      child: InkWell(
        borderRadius: BorderRadius.circular(10),
        onTap: onPressed,
        child: Icon(icon, color: primary ? Colors.white : _text, size: 18),
      ),
    ),
  );

  Widget _sceneLabel(String label, String value, Color color) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
    decoration: BoxDecoration(
      color: _raised,
      borderRadius: BorderRadius.circular(10),
    ),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          label,
          style: TextStyle(
            color: color,
            fontSize: 8,
            fontWeight: FontWeight.w900,
            letterSpacing: 0.7,
          ),
        ),
        const SizedBox(height: 2),
        Text(
          value,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: const TextStyle(fontSize: 11.5, fontWeight: FontWeight.w800),
        ),
      ],
    ),
  );

  Widget _pill(String label, Color color) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
    decoration: BoxDecoration(
      color: Colors.black.withValues(alpha: 0.7),
      borderRadius: BorderRadius.circular(999),
      border: Border.all(color: color.withValues(alpha: 0.45)),
    ),
    child: Text(
      label,
      style: TextStyle(
        color: color,
        fontSize: 8.5,
        fontWeight: FontWeight.w900,
        letterSpacing: 0.5,
      ),
    ),
  );

  Widget _quickRow(
    String title,
    String subtitle,
    IconData icon,
    Color color,
    VoidCallback onTap, {
    Widget? trailing,
  }) => InkWell(
    onTap: onTap,
    borderRadius: BorderRadius.circular(10),
    child: Padding(
      padding: const EdgeInsets.symmetric(vertical: 8),
      child: Row(
        children: [
          Container(
            width: 34,
            height: 34,
            decoration: BoxDecoration(
              color: color.withValues(alpha: 0.14),
              borderRadius: BorderRadius.circular(10),
            ),
            child: Icon(icon, color: color, size: 17),
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  title,
                  style: const TextStyle(
                    fontSize: 12.5,
                    fontWeight: FontWeight.w800,
                  ),
                ),
                const SizedBox(height: 2),
                Text(
                  subtitle,
                  style: const TextStyle(color: _muted, fontSize: 10.5),
                ),
              ],
            ),
          ),
          trailing ??
              Icon(
                Icons.chevron_right_rounded,
                color: _muted.withValues(alpha: 0.7),
                size: 18,
              ),
        ],
      ),
    ),
  );

  InputDecoration _inputDecoration(String label) => InputDecoration(
    labelText: label,
    labelStyle: const TextStyle(color: _muted, fontSize: 12),
    filled: true,
    fillColor: _raised.withValues(alpha: 0.65),
    contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 11),
    border: OutlineInputBorder(
      borderRadius: BorderRadius.circular(11),
      borderSide: const BorderSide(color: _border),
    ),
    enabledBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(11),
      borderSide: const BorderSide(color: _border),
    ),
    focusedBorder: OutlineInputBorder(
      borderRadius: BorderRadius.circular(11),
      borderSide: const BorderSide(color: _blue),
    ),
  );

  Widget _textField(TextEditingController controller, String label) =>
      TextField(
        controller: controller,
        style: const TextStyle(fontSize: 12.5),
        decoration: _inputDecoration(label),
      );
}
