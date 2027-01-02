// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:async';
import 'dart:math' as math;
import 'dart:ui' as ui;
import 'package:flutter/foundation.dart' show ValueListenable;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'l10n/app_l10n.dart';
import 'services/obs_bridge.dart';
import 'services/stream_platforms.dart';
import 'theme/obs_theme.dart';
import 'theme/tc_theme.dart';
import 'widgets/director_deck_sheet.dart';
import 'widgets/mobile_performance.dart';
import 'widgets/multiview_sheet.dart';
import 'widgets/pc_remote_studio_screen.dart';
import 'widgets/production_tools_sheet.dart';
import 'widgets/studio_pro_widgets.dart';
import 'widgets/studio_sheets.dart';
import 'widgets/tc_controls.dart';
import 'widgets/tc_general_settings.dart';
import 'widgets/tc_production_panel.dart';
import 'widgets/tc_studio_workspace.dart';
import 'widgets/text_prompt_dialog.dart';
import 'widgets/vertical_studio.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
  runApp(const ObsMobileStudioApp());
}

/// Default maximum edge (px) for the Flutter Program preview SurfaceTexture.
/// Does not affect OBS output/recording/streaming resolution.
const int kDefaultPreviewMaxEdge = 1920;

/// Normalizes a persisted or user-selected preview resolution cap into one of
/// the supported tiers: 540p (960), 720p (1280), or 1080p (1920).
int normalizePreviewMaxEdge(int? value) {
  if (value == null) return kDefaultPreviewMaxEdge;
  if (value <= 960) return 960;
  if (value <= 1280) return 1280;
  return 1920;
}

/// Companion cap for the secondary Studio Mode preview tile.
int studioPreviewMaxEdgeFor(int programMaxEdge) {
  final cap = normalizePreviewMaxEdge(programMaxEdge);
  if (cap <= 960) return 720;
  if (cap <= 1280) return 960;
  return 1280;
}

/// Computes even SurfaceTexture dimensions matching the OBS base canvas aspect
/// ratio so native rendering fills the buffer edge-to-edge without pillarboxing
/// or Flutter Texture horizontal/vertical stretch distortion.
({int width, int height}) previewTextureSizeForCanvas(
  int baseW,
  int baseH, {
  int maxEdge = 1280,
}) {
  final bw = baseW > 0 ? baseW : 1920;
  final bh = baseH > 0 ? baseH : 1080;
  int even(double v) => ((v / 2).round() * 2).clamp(64, maxEdge);
  if (bw >= bh) {
    return (width: even(maxEdge.toDouble()), height: even(maxEdge * bh / bw));
  }
  return (width: even(maxEdge * bw / bh), height: even(maxEdge.toDouble()));
}

class ObsTransitionPreset {
  final String id;
  final String label;
  final IconData icon;
  const ObsTransitionPreset(this.id, this.label, this.icon);

  String get localizedLabel => tr(label);
}

const List<ObsTransitionPreset> kObsTransitions = [
  ObsTransitionPreset('fade_transition', 'Fundido', Icons.gradient_rounded),
  ObsTransitionPreset('cut_transition', 'Corte', Icons.content_cut_rounded),
  ObsTransitionPreset(
    'android_move_transition',
    'Move Transition',
    Icons.open_with_rounded,
  ),
  ObsTransitionPreset(
    'obs_stinger_transition',
    'Stinger (Video)',
    Icons.movie_filter_rounded,
  ),
  ObsTransitionPreset('swipe_transition', 'Deslizamiento', Icons.swipe_rounded),
  ObsTransitionPreset(
    'slide_transition',
    'Diapositiva',
    Icons.slideshow_rounded,
  ),
  ObsTransitionPreset(
    'fade_to_color_transition',
    'Desvanecer a color',
    Icons.invert_colors_rounded,
  ),
  ObsTransitionPreset(
    'wipe_transition',
    'Luma Wipe',
    Icons.blur_linear_rounded,
  ),
];

typedef LiveDashboardPreset = ({
  String id,
  String title,
  String url,
  String hostMatch,
  String platformId,
  IconData icon,
  Color color,
});

const List<LiveDashboardPreset> kLiveDashboardPresets = [
  (
    id: 'youtube',
    title: 'YouTube Live',
    url: 'https://studio.youtube.com/channel/UC/livestreaming',
    hostMatch: 'studio.youtube.com',
    platformId: 'youtube',
    icon: Icons.play_circle_filled_rounded,
    color: Color(0xFFFF0033),
  ),
  (
    id: 'facebook',
    title: 'Facebook Live',
    url: 'https://www.facebook.com/live/producer/',
    hostMatch: 'facebook.com',
    platformId: 'facebook',
    icon: Icons.facebook_rounded,
    color: Color(0xFF1877F2),
  ),
  (
    id: 'twitch',
    title: 'Twitch Panel',
    url: 'https://dashboard.twitch.tv/stream-manager',
    hostMatch: 'dashboard.twitch.tv',
    platformId: 'twitch',
    icon: Icons.live_tv_rounded,
    color: Color(0xFF9146FF),
  ),
  (
    id: 'kick',
    title: 'Kick Panel',
    url: 'https://dashboard.kick.com/stream',
    hostMatch: 'dashboard.kick.com',
    platformId: 'kick',
    icon: Icons.bolt_rounded,
    color: Color(0xFF53FC18),
  ),
  (
    id: 'tiktok',
    title: 'TikTok Live',
    url: 'https://www.tiktok.com/studio/live',
    hostMatch: 'tiktok.com',
    platformId: 'tiktok',
    icon: Icons.music_note_rounded,
    color: Color(0xFFFF2C55),
  ),
];

class ObsMobileStudioApp extends StatelessWidget {
  const ObsMobileStudioApp({super.key});

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: Listenable.merge([
        TcThemeController.instance,
        AppLanguageController.instance,
      ]),
      builder: (context, _) {
        final themeId = TcThemeController.instance.value;
        final lang = AppLanguageController.instance.value;
        return MaterialApp(
          title: 'OBS Studio',
          debugShowCheckedModeBanner: false,
          locale: lang.locale,
          theme: buildTcTheme(themeId),
          builder: (context, child) => AppL10nScope(
            controller: AppLanguageController.instance,
            child: child ?? const SizedBox.shrink(),
          ),
          home: const StudioHomeScreen(),
        );
      },
    );
  }
}

class StudioHomeScreen extends StatefulWidget {
  const StudioHomeScreen({super.key});

  @override
  State<StudioHomeScreen> createState() => _StudioHomeScreenState();
}

class _StudioHomeScreenState extends State<StudioHomeScreen>
    with WidgetsBindingObserver {
  final ObsBridge _bridge = ObsBridge();

  ObsStudioState _state = const ObsStudioState();
  int? _previewTextureId;
  int? _previewTexW;
  int? _previewTexH;
  bool _attachingPreview = false;
  int? _studioPreviewTextureId;
  int? _studioPreviewTexW;
  int? _studioPreviewTexH;
  bool _attachingStudioPreview = false;
  int? _selectedSourceId;

  // Live audio VU, telemetry & pinch-zoom notifiers (avoid rebuilding full console).
  final _audioLevels = ValueNotifier<Map<String, ObsAudioLevel>>(const {});
  final _statusBarState = ValueNotifier<ObsStudioState>(const ObsStudioState());
  final _cropPreviewTexture = ValueNotifier<int?>(null);
  final _livePinchZoom = ValueNotifier<double?>(null);
  bool _cameraProBarOpen = false;
  Timer? _vuTimer;
  StreamSubscription<Map<String, ObsAudioLevel>>? _vuSub;
  bool _vuPushUnsupported = false;
  bool _vuBusy = false;
  int _lastFullStateRev = -1;

  // TC Studio console overlay state
  bool _leftPanelOpen = false;
  int _productionTab = TcProductionPanel.tabScenes;
  bool _settingsScreenOpen = false;
  ObsDirectSettings? _loadedSettings;
  bool _operatorDockEnabled = true;
  bool _oneHand = false;
  int _previewMaxEdge = kDefaultPreviewMaxEdge;
  bool _hotkeysEnabled = true;
  bool _multiviewOpen = false;
  bool _netAlertDismissed = false;
  int _lastNetAlertHealth = 0;

  // Host / UI capabilities
  bool _hasDesktopFallback = true;
  String _defaultUiMode = 'flutter';
  String _activeVtuberGesture = '';
  final Map<String, bool> _vtuberExpr = {
    'happy': false,
    'star': false,
    'gloom': false,
    'cry': false,
    'coat': false,
  };
  final Map<String, double> _draggingVolumes = {};
  final Map<String, double> _pendingVolumes = {};
  bool _sendingVolumes = false;
  int _lastVolumeSentMs = 0;

  // Polling state
  Timer? _pollTimer;
  final _pollClock = Stopwatch()..start();
  Future<void>? _pollInFlight;
  int _lastPollMs = -3000;
  int _lastFullPollMs = -3000;
  int _consecutivePollFailures = 0;
  bool _foreground = true;
  int _extraActiveStreams = 0;

  // Live HD PC OBS preview frames (decoded into managed ui.Image to avoid 100 MB ImageCache churn)
  final ValueNotifier<ui.Image?> _pcProgramShot = ValueNotifier<ui.Image?>(null);
  final ValueNotifier<ui.Image?> _pcPreviewShot = ValueNotifier<ui.Image?>(null);
  int _pcShotGen = 0;
  bool _pcShotLoopActive = false;

  // Shared Custom Browser Docks (Mozilla GeckoView, synced with Qt user.ini)
  List<ObsBrowserDock> _browserDocks = [];
  int _selectedDockIndex = 0;
  bool _dockExpanded = false;
  bool _panelsRaised = false;
  bool _modalSuspended = false;
  final GlobalKey _browserSlotKey = GlobalKey();
  final Set<int> _startedDockIds = {};
  final _lastDockBounds = <int, (int, int, int, int, bool)>{};
  bool _dockSyncScheduled = false;
  bool _dockSyncRunning = false;
  bool _dockSyncRequested = false;

  // Safe Live Lock (Modo Directo Seguro para eventos largos)
  bool _safeLockActive = false;
  bool _safeLockPausePreview = true;
  bool _safeLockDimScreen = true;

  // Vertical studio editor state
  bool _verticalEditorOpen = false;
  int _verticalRevision = 0;

  // Stream error notification tracking (never miss async RTMP/RTMPS/encoder errors)
  String _activeStreamError = '';
  int _lastShownStreamErrorSeq = 0;
  String _lastShownStreamErrorText = '';
  bool _streamErrorDialogOpen = false;

  // Compact non-intrusive screen-authorization & silent-audio notice state
  bool _screenAuthDismissed = false;
  Timer? _screenAuthHideTimer;
  String _lastScreenAuthScene = '';
  bool _playbackSilenceDismissed = false;
  Timer? _playbackSilenceHideTimer;

  TcPalette get _tc => TcThemeController.instance.palette;
  ObsThemePalette get _p => TcThemeController.instance.obsPalette;

  void _onLanguageChanged() {
    if (mounted) setState(() {});
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    HardwareKeyboard.instance.addHandler(_handleHardwareKey);
    AppLanguageController.instance.addListener(_onLanguageChanged);
    TcThemeController.instance.onThemeChanged = (theme) {
      unawaited(_bridge.uiPrefs(tcTheme: theme.id));
    };
    AppLanguageController.instance.onLanguageChanged = (lang) {
      unawaited(_bridge.setLanguage(lang.code));
    };
    _initSession();
  }

  Future<void> _initSession() async {
    final mode = await _bridge.getDefaultUiMode();
    final hasDesktop = await _bridge.hasDesktopFallback();
    final docks = await _bridge.getBrowserDocks();
    final prefs = await _bridge.uiPrefs();
    bool oneHand = false;
    try {
      oneHand = await _bridge.oneHand();
    } on PlatformException {
      // Leave standard layout active during mode switch.
    } on MissingPluginException {
      // Widget test without Android host.
    }
    TcThemeController.instance.applyFromNative(prefs.tcTheme);
    AppLanguageController.instance.applyFromNative(prefs.language);
    if (mounted) {
      setState(() {
        _defaultUiMode = mode;
        _hasDesktopFallback = hasDesktop;
        _browserDocks = docks;
        _operatorDockEnabled = prefs.operatorDock;
        _oneHand = oneHand;
        _previewMaxEdge = normalizePreviewMaxEdge(prefs.previewMaxEdge);
        _hotkeysEnabled = prefs.hotkeysEnabled;
        if (_selectedDockIndex >= _browserDocks.length) _selectedDockIndex = 0;
      });
    }
    await _refreshState();
    if (!mounted) return;
    _syncStateTimer();
    final quickAction = await _bridge.consumeQuickAction();
    if (mounted && quickAction == 'open_vertical') {
      unawaited(_openVerticalEditor(''));
    }
  }

  void _syncStateTimer() {
    if (!_foreground || _verticalEditorOpen) {
      _pollTimer?.cancel();
      _pollTimer = null;
      return;
    }
    _pollTimer ??= Timer.periodic(const Duration(seconds: 1), (_) {
      if (_pollInFlight != null) return;
      final now = _pollClock.elapsedMilliseconds;
      final reducedPolling = _safeLockActive;
      if (reducedPolling && now - _lastPollMs < 3000) return;
      final revChanged =
          _state.stateRev > 0 && _state.stateRev != _lastFullStateRev;
      final periodicFull =
          !reducedPolling &&
          now - _lastFullPollMs >= (_state.stateRev > 0 ? 10000 : 3000);
      final full = revChanged || periodicFull || !_state.connected;
      unawaited(_pollState(includeSceneDetails: full));
    });
  }

  void _syncVuMeterTimer() {
    final wantVu =
        _foreground &&
        _state.connected &&
        !_safeLockActive &&
        !_dockExpanded &&
        !_settingsScreenOpen &&
        !_verticalEditorOpen;
    final usePush = wantVu && !_state.pcRemoteMode && !_vuPushUnsupported;
    if (usePush) {
      _vuTimer?.cancel();
      _vuTimer = null;
      _vuSub ??= _bridge.audioLevelsStream.listen(
        (levels) {
          if (mounted && _foreground && !_safeLockActive) {
            _audioLevels.value = levels;
          }
        },
        onError: (_) {
          // Headless widget tests or legacy hosts fall back seamlessly to MethodChannel polling.
          _vuPushUnsupported = true;
          _vuSub?.cancel();
          _vuSub = null;
          if (mounted) _syncVuMeterTimer();
        },
        cancelOnError: true,
      );
      return;
    }
    if (_vuSub != null) {
      unawaited(_vuSub!.cancel());
      _vuSub = null;
    }
    if (wantVu && _vuTimer == null) {
      _vuTimer = Timer.periodic(
        const Duration(milliseconds: 90),
        (_) => _pollAudioLevels(),
      );
    } else if (!wantVu && _vuTimer != null) {
      _vuTimer?.cancel();
      _vuTimer = null;
    }
  }

  Future<void> _pollAudioLevels() async {
    if (_vuBusy || !mounted || !_foreground || _safeLockActive) return;
    _vuBusy = true;
    try {
      final levels = await _bridge.getAudioLevels();
      if (mounted && _foreground && !_safeLockActive) {
        _audioLevels.value = levels;
      }
    } finally {
      _vuBusy = false;
    }
  }

  Future<T> _withDockSuspended<T>(Future<T> Function() fn) async {
    _modalSuspended = true;
    await _bridge.browserDockSuspend(true);
    try {
      return await fn();
    } finally {
      _modalSuspended = false;
      if (!_safeLockActive && !_settingsScreenOpen) {
        await _bridge.browserDockSuspend(false);
        _scheduleBrowserDockSync();
      }
    }
  }

  bool get _canShowBrowserDock =>
      ((_leftPanelOpen && _productionTab == TcProductionPanel.tabPanels) ||
          _dockExpanded) &&
      !_settingsScreenOpen &&
      !_multiviewOpen &&
      !_modalSuspended &&
      !_safeLockActive;

  void _setDockExpanded(bool expanded) {
    if (_dockExpanded == expanded) return;
    setState(() => _dockExpanded = expanded);
    _syncPreviewAttachments();
    _syncVuMeterTimer();
    _scheduleBrowserDockSync();
  }

  void _scheduleBrowserDockSync() {
    if (_dockSyncRunning) {
      _dockSyncRequested = true;
      return;
    }
    if (_dockSyncScheduled) return;
    _dockSyncScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _dockSyncScheduled = false;
      if (mounted) unawaited(_runBrowserDockSync());
    });
    WidgetsBinding.instance.ensureVisualUpdate();
  }

  Future<void> _runBrowserDockSync() async {
    _dockSyncRunning = true;
    try {
      await _syncBrowserDockBounds();
    } finally {
      _dockSyncRunning = false;
      if (_dockSyncRequested && mounted) {
        _dockSyncRequested = false;
        _scheduleBrowserDockSync();
      }
    }
  }

  Future<void> _sendBrowserDockBounds(
    int id,
    int x,
    int y,
    int width,
    int height,
    bool visible,
  ) async {
    final next = (x, y, width, height, visible);
    if (_lastDockBounds[id] == next) return;
    final sent = await _bridge.browserDockBounds(
      id,
      x,
      y,
      width,
      height,
      visible,
    );
    if (sent && _startedDockIds.contains(id)) _lastDockBounds[id] = next;
  }

  Future<void> _syncBrowserDockBounds() async {
    if (!_canShowBrowserDock || _browserDocks.isEmpty) {
      for (final id in _startedDockIds.toList()) {
        await _sendBrowserDockBounds(id, 0, 0, 0, 0, false);
      }
      return;
    }
    if (_selectedDockIndex >= _browserDocks.length) {
      _selectedDockIndex = 0;
    }
    final active = _browserDocks[_selectedDockIndex];
    final activeId = active.nativeId;
    if (!_startedDockIds.contains(activeId)) {
      _startedDockIds.add(activeId);
      await _bridge.browserDockUpsert(activeId, active.url, active.desktop);
    }
    for (final id in _startedDockIds.toList()) {
      if (id != activeId) {
        await _sendBrowserDockBounds(id, 0, 0, 0, 0, false);
      }
    }
    if (!mounted ||
        !_canShowBrowserDock ||
        _selectedDockIndex >= _browserDocks.length ||
        _browserDocks[_selectedDockIndex].nativeId != activeId) {
      return;
    }
    final ctx = _browserSlotKey.currentContext;
    if (ctx == null || !ctx.mounted) return;
    final box = ctx.findRenderObject() as RenderBox?;
    if (box == null || !box.hasSize || !box.attached) return;
    final topLeft = box.localToGlobal(Offset.zero);
    final mq = MediaQuery.of(context);
    final dpr = mq.devicePixelRatio;
    var top = topLeft.dy;
    var height = box.size.height;
    if (mq.viewInsets.bottom > 0) {
      final bottom = mq.size.height - mq.viewInsets.bottom;
      final space = bottom - mq.viewPadding.top;
      if (space * dpr < 32) return;
      height = height.clamp(0.0, space);
      top =
          mq.viewPadding.top +
          (top - mq.viewPadding.top).clamp(0.0, space - height);
    }
    final x = (topLeft.dx * dpr).round();
    final y = (top * dpr).round();
    final w = (box.size.width * dpr).round();
    final h = (height * dpr).round();
    await _sendBrowserDockBounds(activeId, x, y, w, h, w >= 32 && h >= 32);
  }

  @override
  void didChangeMetrics() {
    if (_canShowBrowserDock) {
      _scheduleBrowserDockSync();
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _foreground = state == AppLifecycleState.resumed;
    _syncStateTimer();
    if (_foreground) _syncPcShotLoop();
    _syncVuMeterTimer();
    if (state == AppLifecycleState.resumed) {
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      _syncPreviewAttachments();
      _refreshState();
    } else if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.inactive) {
      _detachPreview();
    }
  }

  bool get _canAttachPreviews =>
      !_verticalEditorOpen &&
      !_multiviewOpen &&
      _foreground &&
      !_dockExpanded &&
      !_settingsScreenOpen &&
      _state.connected &&
      !_state.pcRemoteMode &&
      !(_safeLockActive && _safeLockPausePreview);

  void _syncPreviewAttachments() {
    if (!_canAttachPreviews) {
      unawaited(_detachPreview());
      return;
    }
    unawaited(_ensurePreviewAttached());
    if (_state.studioMode) {
      unawaited(_ensureStudioPreviewAttached());
    } else {
      unawaited(_detachStudioPreview());
    }
  }

  int _programPreviewMaxEdge() {
    final cap = normalizePreviewMaxEdge(_previewMaxEdge);
    final canvasMax = math.max(_state.baseW, _state.baseH);
    return canvasMax > 0 ? canvasMax.clamp(640, cap) : cap;
  }

  void _setPreviewMaxEdge(int next) {
    final normalized = normalizePreviewMaxEdge(next);
    if (_previewMaxEdge == normalized) return;
    setState(() => _previewMaxEdge = normalized);
    unawaited(_bridge.uiPrefs(previewMaxEdge: normalized));
    _syncPreviewAttachments();
  }

  Future<void> _ensurePreviewAttached() async {
    final maxEdge = _programPreviewMaxEdge();
    final target = previewTextureSizeForCanvas(
      _state.baseW,
      _state.baseH,
      maxEdge: maxEdge,
    );
    final matchesSize =
        _previewTextureId != null &&
        _previewTexW == target.width &&
        _previewTexH == target.height;
    if (matchesSize || _attachingPreview || !_canAttachPreviews) return;
    _attachingPreview = true;
    if (_previewTextureId != null && mounted) {
      setState(() {
        _previewTextureId = null;
        _previewTexW = null;
        _previewTexH = null;
      });
      if (!_state.studioMode) _cropPreviewTexture.value = null;
    }
    bool discarded = false;
    try {
      final id = await _bridge.attachPreview(
        width: target.width,
        height: target.height,
      );
      if (id == null || id < 0) return;
      final nextMaxEdge = _programPreviewMaxEdge();
      final current = previewTextureSizeForCanvas(
        _state.baseW,
        _state.baseH,
        maxEdge: nextMaxEdge,
      );
      if (!mounted ||
          !_canAttachPreviews ||
          current.width != target.width ||
          current.height != target.height) {
        discarded = true;
        await _bridge.detachPreview();
      } else {
        setState(() {
          _previewTextureId = id;
          _previewTexW = target.width;
          _previewTexH = target.height;
        });
        if (!_state.studioMode) _cropPreviewTexture.value = id;
      }
    } finally {
      _attachingPreview = false;
      if (discarded && mounted && _canAttachPreviews) {
        unawaited(_ensurePreviewAttached());
      }
    }
  }

  Future<void> _ensureStudioPreviewAttached() async {
    final target = previewTextureSizeForCanvas(
      _state.baseW,
      _state.baseH,
      maxEdge: studioPreviewMaxEdgeFor(_previewMaxEdge),
    );
    final matchesSize =
        _studioPreviewTextureId != null &&
        _studioPreviewTexW == target.width &&
        _studioPreviewTexH == target.height;
    if (matchesSize ||
        _attachingStudioPreview ||
        !_canAttachPreviews ||
        !_state.studioMode) {
      return;
    }
    _attachingStudioPreview = true;
    if (_studioPreviewTextureId != null && mounted) {
      setState(() {
        _studioPreviewTextureId = null;
        _studioPreviewTexW = null;
        _studioPreviewTexH = null;
      });
      if (_state.studioMode) _cropPreviewTexture.value = null;
    }
    bool discarded = false;
    try {
      final id = await _bridge.attachStudioPreview(
        width: target.width,
        height: target.height,
      );
      if (id == null || id < 0) return;
      final current = previewTextureSizeForCanvas(
        _state.baseW,
        _state.baseH,
        maxEdge: studioPreviewMaxEdgeFor(_previewMaxEdge),
      );
      if (!mounted ||
          !_canAttachPreviews ||
          !_state.studioMode ||
          current.width != target.width ||
          current.height != target.height) {
        discarded = true;
        if (!_verticalEditorOpen) await _bridge.detachStudioPreview();
      } else {
        setState(() {
          _studioPreviewTextureId = id;
          _studioPreviewTexW = target.width;
          _studioPreviewTexH = target.height;
        });
        if (_state.studioMode) _cropPreviewTexture.value = id;
      }
    } finally {
      _attachingStudioPreview = false;
      if (discarded && mounted && _canAttachPreviews && _state.studioMode) {
        unawaited(_ensureStudioPreviewAttached());
      }
    }
  }

  Future<void> _detachStudioPreview() async {
    if (_studioPreviewTextureId == null) return;
    setState(() {
      _studioPreviewTextureId = null;
      _studioPreviewTexW = null;
      _studioPreviewTexH = null;
    });
    await _bridge.detachStudioPreview();
  }

  Future<void> _detachPreview() async {
    final programAttached = _previewTextureId != null;
    final studioAttached = _studioPreviewTextureId != null;
    if (!programAttached && !studioAttached) return;
    setState(() {
      _previewTextureId = null;
      _previewTexW = null;
      _previewTexH = null;
      _studioPreviewTextureId = null;
      _studioPreviewTexW = null;
      _studioPreviewTexH = null;
    });
    await Future.wait<void>([
      if (programAttached) _bridge.detachPreview(),
      if (studioAttached) _bridge.detachStudioPreview(),
    ]);
  }

  Future<void> _refreshState() async {
    while (mounted) {
      final pending = _pollInFlight;
      if (pending == null) {
        await _pollState(includeSceneDetails: true);
        return;
      }
      await pending;
    }
  }

  Future<void> _pollState({required bool includeSceneDetails}) async {
    _lastPollMs = _pollClock.elapsedMilliseconds;
    final pending = _readState(includeSceneDetails: includeSceneDetails);
    _pollInFlight = pending;
    try {
      await pending;
    } finally {
      _pollInFlight = null;
    }
  }

  Future<void> _readState({required bool includeSceneDetails}) async {
    final next = await _bridge.getState(
      includeSceneDetails: includeSceneDetails,
      previous: _state,
    );
    if (!next.connected && _state.connected) {
      _consecutivePollFailures++;
      if (_consecutivePollFailures < 3) return;
    } else if (next.connected) {
      _consecutivePollFailures = 0;
    }
    final extra = !next.connected || next.pcRemoteMode
        ? 0
        : next.extraActiveCount ??
              (includeSceneDetails
                  ? (await _bridge.getMultistream()).extraActiveCount
                  : _extraActiveStreams);
    if (!mounted) return;
    if (includeSceneDetails && next.connected) {
      _lastFullPollMs = _pollClock.elapsedMilliseconds;
      _lastFullStateRev = next.stateRev;
    }
    final selected = _selectedSourceId;
    final keepSelection =
        selected != null && next.sources.any((s) => s.id == selected);
    final incomingErr = next.streamError.trim();
    final incomingSeq = next.streamErrorSeq;
    final bool isNewStreamError =
        incomingErr.isNotEmpty &&
        ((incomingSeq > 0 && incomingSeq != _lastShownStreamErrorSeq) ||
            (incomingSeq == 0 && incomingErr != _lastShownStreamErrorText));
    final bool clearBanner =
        next.streaming &&
        !next.reconnecting &&
        incomingErr.isEmpty &&
        _activeStreamError.isNotEmpty;
    final bool prevNeedsScreenAuth = !const [
      'stopped',
      'active',
    ].contains(_state.screenCaptureStatus);
    final bool nextNeedsScreenAuth = !const [
      'stopped',
      'active',
    ].contains(next.screenCaptureStatus);
    final bool screenSceneSwitched =
        nextNeedsScreenAuth &&
        next.activeScene.isNotEmpty &&
        next.activeScene != _lastScreenAuthScene;
    bool screenAuthChanged = false;
    if (!nextNeedsScreenAuth) {
      _screenAuthHideTimer?.cancel();
      _screenAuthHideTimer = null;
      _lastScreenAuthScene = '';
      if (_screenAuthDismissed) {
        _screenAuthDismissed = false;
        screenAuthChanged = true;
      }
    } else if (!prevNeedsScreenAuth || screenSceneSwitched) {
      _lastScreenAuthScene = next.activeScene;
      _screenAuthDismissed = false;
      screenAuthChanged = true;
      _scheduleScreenAuthAutoHide();
    }

    bool silenceNoticeChanged = false;
    if (!next.playbackSilenced) {
      _playbackSilenceHideTimer?.cancel();
      _playbackSilenceHideTimer = null;
      if (_playbackSilenceDismissed) {
        _playbackSilenceDismissed = false;
        silenceNoticeChanged = true;
      }
    } else if (!_state.playbackSilenced) {
      _playbackSilenceDismissed = false;
      silenceNoticeChanged = true;
      _schedulePlaybackSilenceAutoHide();
    }

    bool netAlertChanged = false;
    final int nextNetLevel =
        next.streaming && !next.reconnecting
            ? (next.streamHealth >= 2 || next.streamCongestion >= 0.70
                  ? 2
                  : (next.streamHealth == 1 || next.streamCongestion >= 0.45
                        ? 1
                        : 0))
            : 0;
    if (nextNetLevel == 0) {
      if (_netAlertDismissed || _lastNetAlertHealth != 0) {
        _netAlertDismissed = false;
        _lastNetAlertHealth = 0;
        netAlertChanged = true;
      }
    } else if (nextNetLevel > _lastNetAlertHealth) {
      _netAlertDismissed = false;
      _lastNetAlertHealth = nextNetLevel;
      netAlertChanged = true;
    }

    final editorChanged =
        next.editorState != _state.editorState ||
        extra != _extraActiveStreams ||
        isNewStreamError ||
        clearBanner ||
        screenAuthChanged ||
        silenceNoticeChanged ||
        netAlertChanged ||
        (selected != null && !keepSelection);
    if (editorChanged) {
      setState(() {
        _state = next;
        _extraActiveStreams = extra;
        if (next.studioMode) _cameraProBarOpen = false;
        if (!keepSelection) _selectedSourceId = null;
        if (isNewStreamError) {
          _lastShownStreamErrorSeq = incomingSeq;
          _lastShownStreamErrorText = incomingErr;
          _activeStreamError = incomingErr;
        } else if (clearBanner) {
          _activeStreamError = '';
        }
      });
    } else {
      _state = next;
      if (next.studioMode && _cameraProBarOpen) {
        setState(() => _cameraProBarOpen = false);
      }
    }
    if (next.studioMode && _livePinchZoom.value != null) {
      _livePinchZoom.value = null;
    }
    if (isNewStreamError && !_modalSuspended && !_streamErrorDialogOpen) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && !_modalSuspended && !_streamErrorDialogOpen) {
          unawaited(_showStreamErrorDialog(incomingErr));
        }
      });
    }
    if (_statusBarKey(next) != _statusBarKey(_statusBarState.value)) {
      _statusBarState.value = next;
    }
    _cropPreviewTexture.value = next.studioMode
        ? _studioPreviewTextureId
        : _previewTextureId;
    if (!next.pcRemoteMode) {
      _setPcShot(_pcProgramShot, null);
      _setPcShot(_pcPreviewShot, null);
    }
    _syncPreviewAttachments();
    _syncPcShotLoop();
    _syncVuMeterTimer();
  }

  Object _statusBarKey(ObsStudioState state) => (
    state.connected,
    state.studioMode,
    state.pcRemoteMode,
    state.pcRemoteHost,
    state.streaming,
    state.recording,
    state.recordingPaused,
    state.canPauseRecording,
    state.replayActive,
    state.reconnecting,
    state.streamSec,
    state.recSec,
    state.baseW,
    state.baseH,
    state.fps.toStringAsFixed(0),
    state.streamBitrateKbps.toStringAsFixed(0),
    state.streamHealth,
    state.droppedFrames,
    state.streamCongestion.toStringAsFixed(2),
    state.tempC.toStringAsFixed(1),
    state.ramMb,
    state.battery,
    state.charging,
  );

  void _setPcShot(ValueNotifier<ui.Image?> target, ui.Image? next) {
    final old = target.value;
    if (identical(old, next)) return;
    target.value = next;
    if (old != null &&
        !identical(old, _pcProgramShot.value) &&
        !identical(old, _pcPreviewShot.value)) {
      old.dispose();
    }
  }

  Future<ui.Image?> _decodePcShot(Uint8List? bytes) async {
    if (bytes == null || bytes.isEmpty) return null;
    try {
      final codec = await ui.instantiateImageCodec(bytes);
      final frame = await codec.getNextFrame();
      codec.dispose();
      return frame.image;
    } catch (_) {
      return null;
    }
  }

  void _syncPcShotLoop() {
    final wantShots =
        _foreground &&
        _state.pcRemoteMode &&
        !_safeLockActive &&
        !_settingsScreenOpen &&
        !_dockExpanded &&
        !_verticalEditorOpen;
    if (wantShots && !_pcShotLoopActive) {
      _pcShotLoopActive = true;
      final gen = ++_pcShotGen;
      unawaited(_runPcShotLoop(gen));
    } else if (!wantShots) {
      _pcShotGen++;
      _pcShotLoopActive = false;
    }
  }

  Future<void> _runPcShotLoop(int gen) async {
    while (_pcShotLoopActive &&
        gen == _pcShotGen &&
        mounted &&
        _foreground &&
        _state.pcRemoteMode &&
        !_safeLockActive &&
        !_settingsScreenOpen &&
        !_dockExpanded &&
        !_verticalEditorOpen) {
      final sw = Stopwatch()..start();
      final progScene = _state.activeScene;
      final studio = _state.studioMode;
      final prevScene = studio ? _state.previewScene : '';
      try {
        if (studio &&
            progScene.isNotEmpty &&
            prevScene.isNotEmpty &&
            prevScene != progScene) {
          final results = await Future.wait<Uint8List?>([
            _bridge.pcRemoteGetScreenshotBytes(
              progScene,
              width: 960,
              height: 0,
              quality: 84,
            ),
            _bridge.pcRemoteGetScreenshotBytes(
              prevScene,
              width: 960,
              height: 0,
              quality: 84,
            ),
          ]);
          final decoded = await Future.wait<ui.Image?>([
            _decodePcShot(results[0]),
            _decodePcShot(results[1]),
          ]);
          if (mounted && gen == _pcShotGen && _state.pcRemoteMode) {
            if (decoded[0] != null) _setPcShot(_pcProgramShot, decoded[0]);
            if (decoded[1] != null) _setPcShot(_pcPreviewShot, decoded[1]);
          } else {
            decoded[0]?.dispose();
            decoded[1]?.dispose();
          }
        } else if (progScene.isNotEmpty) {
          final bytes = await _bridge.pcRemoteGetScreenshotBytes(
            progScene,
            width: 1280,
            height: 0,
            quality: 88,
          );
          final img = await _decodePcShot(bytes);
          if (mounted && gen == _pcShotGen && _state.pcRemoteMode && img != null) {
            _setPcShot(_pcProgramShot, img);
            if (prevScene.isNotEmpty) _setPcShot(_pcPreviewShot, img);
          } else {
            img?.dispose();
          }
        } else {
          await Future<void>.delayed(const Duration(milliseconds: 120));
          continue;
        }
      } catch (_) {
        await Future<void>.delayed(const Duration(milliseconds: 120));
        continue;
      }
      final waitMs = (100 - sw.elapsedMilliseconds).clamp(0, 100);
      if (waitMs > 0) {
        await Future<void>.delayed(Duration(milliseconds: waitMs));
      }
    }
    if (gen == _pcShotGen) _pcShotLoopActive = false;
  }

  @override
  void dispose() {
    HardwareKeyboard.instance.removeHandler(_handleHardwareKey);
    WidgetsBinding.instance.removeObserver(this);
    AppLanguageController.instance.removeListener(_onLanguageChanged);
    TcThemeController.instance.onThemeChanged = null;
    AppLanguageController.instance.onLanguageChanged = null;
    _pollTimer?.cancel();
    _pcShotGen++;
    _pcShotLoopActive = false;
    _setPcShot(_pcProgramShot, null);
    _setPcShot(_pcPreviewShot, null);
    _pcProgramShot.dispose();
    _pcPreviewShot.dispose();
    _vuTimer?.cancel();
    _screenAuthHideTimer?.cancel();
    _playbackSilenceHideTimer?.cancel();
    unawaited(_vuSub?.cancel());
    _audioLevels.dispose();
    _statusBarState.dispose();
    _cropPreviewTexture.dispose();
    _livePinchZoom.dispose();
    unawaited(_bridge.setSafeLockMode(locked: false, dimScreen: false));
    _bridge.detachStudioPreview();
    _bridge.detachPreview();
    super.dispose();
  }

  void _showSnack(String msg, {bool isError = false}) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).clearSnackBars();
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(msg),
        duration: Duration(milliseconds: isError ? 3400 : 1800),
        behavior: SnackBarBehavior.floating,
        backgroundColor: isError ? _tc.liveRed : _tc.panelRaised,
      ),
    );
  }

  Future<void> _dismissStreamError() async {
    if (mounted) {
      setState(() => _activeStreamError = '');
    }
    await _bridge.executeAction({'action': 'clear_stream_error'});
  }

  Future<void> _showStreamErrorDialog(String rawError) async {
    if (!mounted || _streamErrorDialogOpen) return;
    final formatted = formatStreamError(rawError);
    _streamErrorDialogOpen = true;
    try {
      await _withDockSuspended(() async {
        if (!mounted) return;
        await showDialog<void>(
          context: context,
          builder: (ctx) => AlertDialog(
            key: const ValueKey('stream-error-dialog'),
            backgroundColor: _tc.panelBlack,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(TcUi.panelRadius),
              side: BorderSide(color: _tc.liveRed.withValues(alpha: 0.7)),
            ),
            title: Row(
              children: [
                Icon(Icons.error_rounded, color: _tc.liveRed, size: 22),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    trDynamic(formatted.title),
                    style: const TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.w800,
                    ),
                  ),
                ),
              ],
            ),
            content: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  trDynamic(formatted.message),
                  style: TextStyle(
                    fontSize: 13,
                    color: _tc.textPrimary,
                    height: 1.35,
                  ),
                ),
                const SizedBox(height: 10),
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.all(9),
                  decoration: BoxDecoration(
                    color: _tc.panelRaised,
                    borderRadius: BorderRadius.circular(6),
                    border: Border.all(color: _tc.borderGray),
                  ),
                  child: Text(
                    trDynamic(formatted.hint),
                    style: TextStyle(
                      fontSize: 11.5,
                      color: _tc.textSecondary,
                      height: 1.35,
                    ),
                  ),
                ),
              ],
            ),
            actions: [
              TextButton(
                onPressed: () {
                  Navigator.pop(ctx);
                  unawaited(_dismissStreamError());
                },
                child: Text(tr('Cerrar')),
              ),
              FilledButton.icon(
                style: FilledButton.styleFrom(
                  backgroundColor: _tc.liveRed,
                  foregroundColor: Colors.white,
                ),
                onPressed: () {
                  Navigator.pop(ctx);
                  unawaited(_dismissStreamError());
                  unawaited(_handleLiveButtonTap());
                },
                icon: const Icon(Icons.settings_input_antenna_rounded, size: 16),
                label: Text(tr('Configurar emisión')),
              ),
            ],
          ),
        );
      });
    } finally {
      _streamErrorDialogOpen = false;
    }
  }

  Widget _buildStreamAlertBanner() {
    if (_activeStreamError.isNotEmpty) {
      final formatted = formatStreamError(_activeStreamError);
      return Material(
        key: const ValueKey('stream-error-banner'),
        color: Colors.transparent,
        child: Container(
          constraints: const BoxConstraints(maxWidth: 520),
          padding: const EdgeInsets.fromLTRB(10, 6, 4, 6),
          decoration: BoxDecoration(
            color: const Color(0xEB450A0A),
            borderRadius: BorderRadius.circular(8),
            border: Border.all(color: _tc.liveRed, width: 1.2),
            boxShadow: const [
              BoxShadow(
                color: Color(0x66000000),
                blurRadius: 10,
                offset: Offset(0, 3),
              ),
            ],
          ),
          child: Row(
            children: [
              Icon(Icons.error_outline_rounded, color: _tc.liveRed, size: 18),
              const SizedBox(width: 8),
              Expanded(
                child: GestureDetector(
                  onTap: () => unawaited(_showStreamErrorDialog(_activeStreamError)),
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        trDynamic(formatted.title),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                          fontSize: 11.5,
                          fontWeight: FontWeight.w800,
                          color: Colors.white,
                        ),
                      ),
                      Text(
                        trDynamic(formatted.message),
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                          fontSize: 10.5,
                          color: Color(0xFFFECACA),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
              TextButton(
                style: TextButton.styleFrom(
                  visualDensity: VisualDensity.compact,
                  foregroundColor: Colors.white,
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                ),
                onPressed: () {
                  unawaited(_dismissStreamError());
                  unawaited(_handleLiveButtonTap());
                },
                child: Text(
                  tr('Configurar'),
                  style: const TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w700,
                  ),
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints(minWidth: 28, minHeight: 28),
                onPressed: () => unawaited(_dismissStreamError()),
                icon: const Icon(
                  Icons.close_rounded,
                  size: 16,
                  color: Colors.white70,
                ),
              ),
            ],
          ),
        ),
      );
    }
    if (_state.reconnecting) {
      return Material(
        key: const ValueKey('stream-reconnecting-banner'),
        color: Colors.transparent,
        child: Container(
          constraints: const BoxConstraints(maxWidth: 420),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
          decoration: BoxDecoration(
            color: const Color(0xEB451A03),
            borderRadius: BorderRadius.circular(8),
            border: Border.all(color: const Color(0xFFF59E0B), width: 1.2),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              const SizedBox(
                width: 13,
                height: 13,
                child: CircularProgressIndicator(
                  strokeWidth: 2,
                  color: Color(0xFFFBBF24),
                ),
              ),
              const SizedBox(width: 8),
              Flexible(
                child: Text(
                  tr('Conexión inestable · Reconectando transmisión...'),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(
                    fontSize: 11.5,
                    fontWeight: FontWeight.w700,
                    color: Color(0xFFFEF3C7),
                  ),
                ),
              ),
            ],
          ),
        ),
      );
    }
    return const SizedBox.shrink();
  }

  // ===========================================================================
  // ACTIONS & OVERLAYS
  // ===========================================================================

  void _openProductionTab(int tab) {
    final compactHeight = MediaQuery.sizeOf(context).height < 480;
    setState(() {
      _settingsScreenOpen = false;
      _leftPanelOpen = true;
      _productionTab = tab;
      if (tab == TcProductionPanel.tabPanels && compactHeight) {
        _panelsRaised = true;
      } else if (tab != TcProductionPanel.tabPanels) {
        _panelsRaised = false;
      }
    });
    _scheduleBrowserDockSync();
  }

  void _setPanelsRaised(bool raised) {
    if (_panelsRaised == raised) return;
    setState(() => _panelsRaised = raised);
    _scheduleBrowserDockSync();
  }

  ObsSourceItem? get _activeCameraSource {
    final sel = _selectedSource;
    if (sel != null && sel.visible && sel.kind == 'android_camera') {
      return sel;
    }
    for (int i = _state.sources.length - 1; i >= 0; i--) {
      final s = _state.sources[i];
      if (s.visible && s.kind == 'android_camera') return s;
    }
    return null;
  }

  Future<void> _applyCameraQuickControl(Map<String, dynamic> patch) async {
    final cam = _activeCameraSource;
    if (cam == null) return;
    if (patch.containsKey('zoom')) {
      _livePinchZoom.value = (patch['zoom'] as num).toDouble();
    }
    await _bridge.sceneSourceAction({
      'action': 'camera_quick_controls',
      'id': cam.id,
      'save': true,
      ...patch,
    });
    await _refreshState();
    if (mounted && patch.containsKey('zoom')) _livePinchZoom.value = null;
  }

  Future<void> _cycleActiveCameraZoom() async {
    final cam = _activeCameraSource;
    if (cam == null) return;
    const presets = [0.6, 1.0, 2.0, 3.0];
    final cur = cam.cameraZoom;
    double next = 1.0;
    for (final p in presets) {
      if (p > cur + 0.08) {
        next = p;
        break;
      }
      next = presets.first;
    }
    _livePinchZoom.value = next;
    await _bridge.sceneSourceAction({
      'action': 'camera_zoom',
      'id': cam.id,
      'zoom': next,
      'save': true,
    });
    await _refreshState();
    if (mounted) _livePinchZoom.value = null;
  }

  void _toggleProductionDrawer() {
    setState(() {
      _leftPanelOpen = !_leftPanelOpen;
      if (!_leftPanelOpen && _dockExpanded) {
        _dockExpanded = false;
      }
    });
    _syncPreviewAttachments();
    _scheduleBrowserDockSync();
  }

  Future<void> _openGeneralSettings() async {
    await _bridge.browserDockSuspend(true);
    final cfg = await _bridge.getSettings();
    if (!mounted) return;
    setState(() {
      _loadedSettings = cfg;
      _settingsScreenOpen = true;
      _leftPanelOpen = false;
      _dockExpanded = false;
    });
    _syncPreviewAttachments();
    _syncVuMeterTimer();
    _scheduleBrowserDockSync();
  }

  void _closeGeneralSettings() {
    setState(() => _settingsScreenOpen = false);
    if (!_safeLockActive && !_modalSuspended) {
      unawaited(_bridge.browserDockSuspend(false));
    }
    _syncPreviewAttachments();
    _syncVuMeterTimer();
    _scheduleBrowserDockSync();
    unawaited(_refreshState());
  }

  Future<void> _confirmAndSwitchToDesktop() async {
    final label = tr('Escritorio (Qt)');
    final outputs = await _bridge.getMultistream();
    if (!mounted) return;
    if (_state.streaming ||
        _state.recording ||
        outputs.extraActiveCount > 0 ||
        outputs.vertical.active) {
      final go = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: Text(tr('Transmisión o grabación activa')),
          content: Text(
            tr(
              'La interfaz {label} corre en un proceso independiente sin Flutter. '
              'Si cambias ahora, se detendrá la transmisión o grabación actual.\n\n'
              '¿Deseas detenerla y abrir {label}?',
              {'label': label},
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: Text(tr('Cancelar')),
            ),
            FilledButton(
              style: FilledButton.styleFrom(backgroundColor: _tc.liveRed),
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(tr('Detener e ir a {label}', {'label': label})),
            ),
          ],
        ),
      );
      if (go != true) return;
    }
    try {
      if (_state.pcRemoteMode) {
        await _bridge.pcRemoteDisconnect();
      }
      final stopped = await _bridge.multistreamAction({'action': 'stop_all'});
      if (!stopped.ok) throw StateError(stopped.error);
      final state = await _bridge.getState();
      if (state.recording && !state.pcRemoteMode) {
        final recording = await _bridge.executeAction({
          'action': 'stop_record',
        });
        if (!recording.ok) throw StateError(recording.error);
      }
      await _bridge.switchToDesktop();
    } catch (error) {
      _showSnack(
        tr('No se pudo abrir {label}: {error}', {
          'label': label,
          'error': error,
        }),
        isError: true,
      );
      await _ensurePreviewAttached();
    }
  }

  Future<void> _performTake() async {
    await _bridge.executeAction({'action': 'transition'});
    await _refreshState();
  }

  Future<void> _performCut() async {
    if (!_state.pcRemoteMode) {
      await _bridge.executeAction({'action': 'cut'});
      await _refreshState();
      return;
    }
    final prevId = _state.transitionId;
    final prevDuration = _state.transitionDuration;
    final prevStingerPath = _state.stingerPath;
    final prevStingerPoint = _state.stingerPointMs;
    if (prevId == 'cut_transition') {
      await _performTake();
      return;
    }
    await _bridge.executeAction({
      'action': 'set_transition',
      'id': 'cut_transition',
      'duration': 50,
    });
    await _bridge.executeAction({'action': 'transition'});
    final restore = <String, dynamic>{
      'action': 'set_transition',
      'id': prevId,
      'duration': prevDuration,
      if (prevId == 'obs_stinger_transition') ...{
        'stingerPath': prevStingerPath,
        'stingerPointMs': prevStingerPoint,
      },
    };
    await _bridge.executeAction(restore);
    await _refreshState();
  }

  Future<void> _toggleCanvasOrientation() async {
    if (_state.streaming || _state.recording) {
      _showSnack(
        tr('Detén la emisión y grabación antes de cambiar 16:9 ↔ 9:16'),
        isError: true,
      );
      return;
    }
    final cfg = await _bridge.getSettings();
    final currentlyVertical = _state.baseH > _state.baseW;
    final maxDim = math.max(cfg.baseW, cfg.baseH) >= 1920 ? 1920 : 1280;
    final minDim = maxDim == 1920 ? 1080 : 720;
    if (currentlyVertical) {
      cfg.baseW = maxDim;
      cfg.baseH = minDim;
      cfg.outW = maxDim;
      cfg.outH = minDim;
    } else {
      cfg.baseW = minDim;
      cfg.baseH = maxDim;
      cfg.outW = minDim;
      cfg.outH = maxDim;
    }
    final ok = await _bridge.saveSettings(cfg);
    await _refreshState();
    _showSnack(
      ok
          ? (currentlyVertical
                ? tr('Lienzo cambiado a Horizontal {width}×{height}', {
                    'width': cfg.baseW,
                    'height': cfg.baseH,
                  })
                : tr('Lienzo cambiado a Vertical {width}×{height}', {
                    'width': cfg.baseW,
                    'height': cfg.baseH,
                  }))
          : tr('No se pudo cambiar la orientación del lienzo'),
      isError: !ok,
    );
  }

  Future<void> _toggleAllAudioMute() async {
    if (_state.audio.isEmpty) return;
    final allMuted = _state.audio.every((a) => a.muted);
    for (final ch in _state.audio) {
      await _bridge.executeAction({
        'action': 'set_mute',
        'source': ch.name,
        'muted': !allMuted,
      });
    }
    await _refreshState();
  }

  Future<void> _handleLiveButtonTap() async {
    if (_state.pcRemoteMode) {
      final res = await _bridge.executeAction({'action': 'toggle_stream'});
      await _refreshState();
      if (!res.ok && res.error.isNotEmpty) {
        _showSnack(trDynamic(res.error), isError: true);
      }
      return;
    }
    await _withDockSuspended(() async {
      await showMultistreamGoLiveSheet(
        context: context,
        bridge: _bridge,
        palette: _p,
        studioState: _state,
        onStateChanged: _refreshState,
        onSnack: _showSnack,
      );
    });
    if (mounted) setState(() => _verticalRevision++);
  }

  Future<void> _toggleRecord() async {
    final res = await _bridge.executeAction({'action': 'toggle_record'});
    await _refreshState();
    if (!res.ok && res.error.isNotEmpty) {
      _showSnack(trDynamic(res.error), isError: true);
    }
  }

  Future<void> _togglePauseRecord() async {
    if (!_state.recording || !_state.canPauseRecording) return;
    final res = await _bridge.executeAction({'action': 'toggle_pause_record'});
    await _refreshState();
    if (!res.ok && res.error.isNotEmpty) {
      _showSnack(trDynamic(res.error), isError: true);
    } else {
      _showSnack(
        _state.recordingPaused
            ? tr('Grabación en pausa (sin cortar el archivo)')
            : tr('Grabación reanudada'),
      );
    }
  }

  void _openMultiview() {
    if (_multiviewOpen || !_state.connected || _state.pcRemoteMode) return;
    setState(() {
      _multiviewOpen = true;
      _leftPanelOpen = false;
      _dockExpanded = false;
    });
    unawaited(_bridge.browserDockSuspend(true));
    _syncPreviewAttachments();
    _scheduleBrowserDockSync();
  }

  void _closeMultiview() {
    if (!_multiviewOpen) return;
    setState(() => _multiviewOpen = false);
    if (!_safeLockActive && !_modalSuspended && !_settingsScreenOpen) {
      unawaited(_bridge.browserDockSuspend(false));
    }
    _syncPreviewAttachments();
    _scheduleBrowserDockSync();
  }

  Future<void> _openSceneTransitionDialog(String sceneName) async {
    if (_state.pcRemoteMode) return;
    await _withDockSuspended(() async {
      final existing = _state.sceneTransitions[sceneName];
      String selectedId = existing?.id ?? 'default';
      double duration = (existing?.duration ?? _state.transitionDuration)
          .toDouble()
          .clamp(50, 3000);
      String stingerPath = existing?.stingerPath ?? _state.stingerPath;
      double stingerPoint = (existing?.stingerPointMs ?? _state.stingerPointMs)
          .toDouble()
          .clamp(0, 5000);

      final saved = await showDialog<bool>(
        context: context,
        builder: (ctx) => StatefulBuilder(
          builder: (ctx, setDlg) => AlertDialog(
            title: Text(tr('Transición · {scene}', {'scene': sceneName})),
            content: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    tr(
                      'Se aplica automáticamente cada vez que pasas a "{scene}".',
                      {'scene': sceneName},
                    ),
                    style: TextStyle(fontSize: 12, color: _tc.textSecondary),
                  ),
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 6,
                    runSpacing: 6,
                    children: [
                      ChoiceChip(
                        key: const ValueKey('scene-tr-default'),
                        label: Text(tr('Usar global')),
                        selected: selectedId == 'default',
                        onSelected: (_) => setDlg(() => selectedId = 'default'),
                      ),
                      for (final t in kObsTransitions)
                        ChoiceChip(
                          key: ValueKey('scene-tr-${t.id}'),
                          avatar: Icon(t.icon, size: 15),
                          label: Text(t.localizedLabel),
                          selected: selectedId == t.id,
                          onSelected: (_) => setDlg(() => selectedId = t.id),
                        ),
                    ],
                  ),
                  if (selectedId == 'obs_stinger_transition') ...[
                    const SizedBox(height: 10),
                    TcDarkButton(
                      label: stingerPath.isNotEmpty
                          ? tr('Stinger: {file}', {
                              'file': stingerPath.split('/').last,
                            })
                          : tr('Elegir video Stinger (MP4 / WebM)'),
                      icon: Icons.movie_filter_outlined,
                      onPressed: () async {
                        final picked = await _bridge.pickBugMedia();
                        if (picked != null && ctx.mounted) {
                          setDlg(() => stingerPath = picked.path);
                        }
                      },
                    ),
                    const SizedBox(height: 6),
                    Text(
                      tr('Punto de corte: {ms} ms', {
                        'ms': stingerPoint.round(),
                      }),
                    ),
                    Slider(
                      value: stingerPoint,
                      min: 0,
                      max: 5000,
                      divisions: 100,
                      onChanged: (v) => setDlg(() => stingerPoint = v),
                    ),
                  ] else if (selectedId != 'default' &&
                      selectedId != 'cut_transition') ...[
                    const SizedBox(height: 10),
                    Row(
                      children: [
                        Expanded(child: Text(tr('Duración'))),
                        Text(
                          '${duration.round()} ms',
                          style: TextStyle(
                            color: _tc.accent,
                            fontWeight: FontWeight.w800,
                          ),
                        ),
                      ],
                    ),
                    Slider(
                      value: duration,
                      min: 50,
                      max: 3000,
                      divisions: 59,
                      onChanged: (v) => setDlg(() => duration = v),
                    ),
                  ],
                ],
              ),
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: Text(tr('Cancelar')),
              ),
              FilledButton(
                key: const ValueKey('scene-tr-save'),
                onPressed: () => Navigator.pop(ctx, true),
                child: Text(tr('Guardar')),
              ),
            ],
          ),
        ),
      );

      if (saved != true || !mounted) return;
      final res = await _bridge.executeAction({
        'action': 'set_scene_transition',
        'scene': sceneName,
        'id': selectedId,
        'duration': duration.round(),
        if (selectedId == 'obs_stinger_transition') ...{
          'stingerPath': stingerPath,
          'stingerPointMs': stingerPoint.round(),
        },
      });
      await _refreshState();
      if (!res.ok) {
        _showSnack(
          res.error.isNotEmpty
              ? trDynamic(res.error)
              : tr('No se pudo guardar la transición de escena.'),
          isError: true,
        );
      } else {
        _showSnack(
          selectedId == 'default'
              ? tr('"{scene}" volverá a usar la transición global.', {
                  'scene': sceneName,
                })
              : tr('Transición propia guardada para "{scene}".', {
                  'scene': sceneName,
                }),
        );
      }
    });
  }

  Future<void> _toggleAudioDucking(ObsAudioChannel ch, bool enabled) async {
    final res = await _bridge.executeAction({
      'action': 'set_audio_ducking',
      'source': ch.name,
      'enabled': enabled,
      if (ch.duckingSource.isNotEmpty && ch.duckingSource != ch.name)
        'sidechainSource': ch.duckingSource,
    });
    await _refreshState();
    if (!res.ok) {
      _showSnack(
        res.error.isNotEmpty
            ? trDynamic(res.error)
            : tr('No se pudo configurar Audio Ducking en {name}.', {
                'name': ch.name,
              }),
        isError: true,
      );
    } else {
      _showSnack(
        enabled
            ? tr(
                'Ducking activado en "{name}" (baja automáticamente al hablar)',
                {'name': ch.name},
              )
            : tr('Ducking desactivado en "{name}"', {'name': ch.name}),
      );
    }
  }

  Future<void> _openAudioDuckingDialog(ObsAudioChannel ch) async {
    final candidates = _state.audio
        .map((a) => a.name)
        .where((name) => name.isNotEmpty && name != ch.name)
        .toList();
    if (candidates.isEmpty) {
      _showSnack(
        tr(
          'Se necesitan al menos 2 pistas de audio (ej. Micrófono y Música) para elegir el disparador de Ducking.',
        ),
        isError: true,
      );
      return;
    }
    await _withDockSuspended(() async {
      String selectedSrc = candidates.contains(ch.duckingSource)
          ? ch.duckingSource
          : candidates.first;
      bool enabled = ch.ducking || true;
      final ok = await showDialog<bool>(
        context: context,
        builder: (ctx) => StatefulBuilder(
          builder: (ctx, setDlg) => AlertDialog(
            title: Text(tr('Audio Ducking · {name}', {'name': ch.name})),
            content: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    tr(
                      'Atenúa automáticamente "{name}" cuando entra señal en la fuente seleccionada (Sidechain).',
                      {'name': ch.name},
                    ),
                    style: TextStyle(fontSize: 12, color: _tc.textSecondary),
                  ),
                  const SizedBox(height: 8),
                  SwitchListTile(
                    contentPadding: EdgeInsets.zero,
                    title: Text(tr('Ducking activo')),
                    value: enabled,
                    onChanged: (v) => setDlg(() => enabled = v),
                  ),
                  const SizedBox(height: 6),
                  Text(
                    tr('Fuente disparadora (voz / micrófono):'),
                    style: const TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                  const SizedBox(height: 6),
                  Wrap(
                    spacing: 6,
                    runSpacing: 6,
                    children: [
                      for (final cand in candidates)
                        ChoiceChip(
                          label: Text(cand),
                          selected: selectedSrc == cand,
                          onSelected: (_) => setDlg(() => selectedSrc = cand),
                        ),
                    ],
                  ),
                ],
              ),
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: Text(tr('Cancelar')),
              ),
              FilledButton(
                onPressed: () => Navigator.pop(ctx, true),
                child: Text(tr('Aplicar')),
              ),
            ],
          ),
        ),
      );
      if (ok != true || !mounted) return;
      final res = await _bridge.executeAction({
        'action': 'set_audio_ducking',
        'source': ch.name,
        'enabled': enabled,
        'sidechainSource': selectedSrc,
      });
      await _refreshState();
      if (!res.ok) {
        _showSnack(
          res.error.isNotEmpty
              ? trDynamic(res.error)
              : tr('Error al aplicar Ducking.'),
          isError: true,
        );
      } else {
        _showSnack(
          enabled
              ? tr('Ducking en "{name}" activado con "{source}"', {
                  'name': ch.name,
                  'source': selectedSrc,
                })
              : tr('Ducking desactivado en "{name}"', {'name': ch.name}),
        );
      }
    });
  }

  bool _isTextInputFocused() {
    final focus = FocusManager.instance.primaryFocus;
    final ctx = focus?.context;
    if (ctx == null) return false;
    if (ctx.widget is EditableText) return true;
    return ctx.findAncestorWidgetOfExactType<EditableText>() != null;
  }

  bool _handleHardwareKey(KeyEvent event) {
    if (event is! KeyDownEvent) return false;
    if (!_hotkeysEnabled ||
        !_foreground ||
        !_state.connected ||
        _settingsScreenOpen ||
        _safeLockActive ||
        _modalSuspended ||
        _verticalEditorOpen ||
        _isTextInputFocused()) {
      return false;
    }
    final hw = HardwareKeyboard.instance;
    if (hw.isControlPressed || hw.isAltPressed || hw.isMetaPressed) {
      return false;
    }
    final key = event.logicalKey;

    if (key == LogicalKeyboardKey.escape && _multiviewOpen) {
      _closeMultiview();
      return true;
    }

    // 1..9 (top row & numpad) -> direct scene switch
    const digitKeys = <LogicalKeyboardKey>[
      LogicalKeyboardKey.digit1,
      LogicalKeyboardKey.digit2,
      LogicalKeyboardKey.digit3,
      LogicalKeyboardKey.digit4,
      LogicalKeyboardKey.digit5,
      LogicalKeyboardKey.digit6,
      LogicalKeyboardKey.digit7,
      LogicalKeyboardKey.digit8,
      LogicalKeyboardKey.digit9,
    ];
    const numpadKeys = <LogicalKeyboardKey>[
      LogicalKeyboardKey.numpad1,
      LogicalKeyboardKey.numpad2,
      LogicalKeyboardKey.numpad3,
      LogicalKeyboardKey.numpad4,
      LogicalKeyboardKey.numpad5,
      LogicalKeyboardKey.numpad6,
      LogicalKeyboardKey.numpad7,
      LogicalKeyboardKey.numpad8,
      LogicalKeyboardKey.numpad9,
    ];
    int sceneIdx = digitKeys.indexOf(key);
    if (sceneIdx < 0) sceneIdx = numpadKeys.indexOf(key);
    if (sceneIdx >= 0) {
      if (sceneIdx < _state.scenes.length) {
        final target = _state.scenes[sceneIdx];
        unawaited(_switchSceneQuick(target));
        return true;
      }
      return false;
    }

    if (key == LogicalKeyboardKey.space ||
        key == LogicalKeyboardKey.enter ||
        key == LogicalKeyboardKey.numpadEnter) {
      unawaited(_state.studioMode ? _performTake() : _performCut());
      return true;
    }
    if (key == LogicalKeyboardKey.keyC) {
      unawaited(_performCut());
      return true;
    }
    if (key == LogicalKeyboardKey.keyM) {
      unawaited(_togglePrimaryMicOrAllMute());
      return true;
    }
    if (key == LogicalKeyboardKey.keyR) {
      unawaited(_toggleRecord());
      return true;
    }
    if (key == LogicalKeyboardKey.keyP) {
      if (_state.recording && _state.canPauseRecording) {
        unawaited(_togglePauseRecord());
        return true;
      }
      return false;
    }
    if (key == LogicalKeyboardKey.f10) {
      unawaited(_state.replayActive ? _saveReplay() : _toggleReplay());
      return true;
    }
    if (key == LogicalKeyboardKey.f11) {
      if (_multiviewOpen) {
        _closeMultiview();
      } else {
        _openMultiview();
      }
      return true;
    }
    if (key == LogicalKeyboardKey.f12) {
      unawaited(
        _bridge.executeAction({'action': 'toggle_studio'}).then((_) {
          if (mounted) return _refreshState();
        }),
      );
      return true;
    }
    if (key == LogicalKeyboardKey.pageUp ||
        key == LogicalKeyboardKey.arrowLeft) {
      unawaited(_stepScene(-1));
      return true;
    }
    if (key == LogicalKeyboardKey.pageDown ||
        key == LogicalKeyboardKey.arrowRight) {
      unawaited(_stepScene(1));
      return true;
    }
    return false;
  }

  Future<void> _switchSceneQuick(String scene) async {
    await _bridge.executeAction({'action': 'switch_scene', 'scene': scene});
    await _refreshState();
  }

  Future<void> _stepScene(int delta) async {
    if (_state.scenes.length < 2) return;
    final curName = _state.studioMode && _state.previewScene.isNotEmpty
        ? _state.previewScene
        : _state.activeScene;
    final idx = _state.scenes.indexOf(curName);
    final nextIdx =
        ((idx < 0 ? 0 : idx) + delta) % _state.scenes.length;
    final wrapped = nextIdx < 0 ? nextIdx + _state.scenes.length : nextIdx;
    await _switchSceneQuick(_state.scenes[wrapped]);
  }

  Future<void> _togglePrimaryMicOrAllMute() async {
    if (_state.audio.isEmpty) return;
    ObsAudioChannel? mic;
    for (final ch in _state.audio) {
      final low = ch.name.toLowerCase();
      if (low.contains('mic') || low.contains('voz')) {
        mic = ch;
        break;
      }
    }
    if (mic != null) {
      await _bridge.executeAction({
        'action': 'set_mute',
        'source': mic.name,
        'muted': !mic.muted,
      });
      await _refreshState();
      _showSnack(
        !mic.muted
            ? tr('{name} silenciado', {'name': mic.name})
            : tr('{name} activado', {'name': mic.name}),
      );
    } else {
      await _toggleAllAudioMute();
    }
  }

  Future<void> _toggleReplay() async {
    final res = await _bridge.executeAction({'action': 'toggle_replay'});
    await _refreshState();
    if (!res.ok && res.error.isNotEmpty) {
      _showSnack(trDynamic(res.error), isError: true);
    } else {
      _showSnack(
        _state.replayActive
            ? tr('Búfer de repetición (30s) activo')
            : tr('Búfer de repetición detenido'),
      );
    }
  }

  Future<void> _saveReplay() async {
    final res = await _bridge.executeAction({'action': 'save_replay'});
    if (res.ok) {
      _showSnack(tr('Clip de repetición guardado en MP4'));
    } else {
      _showSnack(
        res.error.isNotEmpty
            ? trDynamic(res.error)
            : tr('No se pudo guardar el clip'),
        isError: true,
      );
    }
  }

  Future<void> _enterSafeLock() async {
    if (_safeLockActive) return;
    setState(() => _safeLockActive = true);
    _syncVuMeterTimer();
    await _bridge.browserDockSuspend(true);
    await _bridge.setSafeLockMode(locked: true, dimScreen: _safeLockDimScreen);
    if (_safeLockPausePreview) {
      await _detachPreview();
    }
  }

  Future<void> _exitSafeLock() async {
    if (!_safeLockActive) return;
    setState(() => _safeLockActive = false);
    await _bridge.setSafeLockMode(locked: false, dimScreen: false);
    if (!_modalSuspended && !_settingsScreenOpen) {
      await _bridge.browserDockSuspend(false);
      _scheduleBrowserDockSync();
    }
    _syncPreviewAttachments();
    _syncVuMeterTimer();
    _showSnack(tr('Pantalla desbloqueada'));
  }

  Future<void> _updateSafeLockOptions({
    bool? pausePreview,
    bool? dimScreen,
  }) async {
    final nextPause = pausePreview ?? _safeLockPausePreview;
    final nextDim = dimScreen ?? _safeLockDimScreen;
    setState(() {
      _safeLockPausePreview = nextPause;
      _safeLockDimScreen = nextDim;
    });
    if (_safeLockActive) {
      await _bridge.setSafeLockMode(locked: true, dimScreen: nextDim);
      if (nextPause) {
        await _detachPreview();
      } else {
        _syncPreviewAttachments();
      }
    }
  }

  Future<void> _openVerticalEditor(String scene) async {
    if (_verticalEditorOpen) return;
    _verticalEditorOpen = true;
    _syncStateTimer();
    _syncVuMeterTimer();
    _syncPcShotLoop();
    try {
      await _detachPreview();
      if (!mounted) return;
      await Navigator.of(context).push<void>(
        MaterialPageRoute(
          builder: (_) =>
              VerticalEditor(bridge: _bridge, palette: _p, scene: scene),
        ),
      );
    } finally {
      await _bridge.detachStudioPreview();
      _verticalEditorOpen = false;
      if (mounted) {
        _syncStateTimer();
        _syncVuMeterTimer();
        _syncPcShotLoop();
        _syncPreviewAttachments();
      }
    }
  }

  Future<void> _openMobilePerformance() async {
    await _withDockSuspended(() async {
      if (!mounted) return;
      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        useSafeArea: true,
        backgroundColor: _p.bgBase,
        builder: (_) => MobilePerformanceSheet(
          palette: _p,
          bridge: _bridge,
          oneHand: _oneHand,
          previewMaxEdge: _previewMaxEdge,
          onLayout: (enabled) {
            if (mounted) setState(() => _oneHand = enabled);
          },
          onPreviewMaxEdgeChanged: _setPreviewMaxEdge,
        ),
      );
    });
  }

  Future<void> _openProductionTools({int initialTab = 0}) async {
    await _withDockSuspended(() async {
      await showProductionToolsSheet(
        context: context,
        bridge: _bridge,
        palette: _p,
        sceneSources: _state.sources.map((s) => s.name).toList(),
        onOpenWebRemoteQr: _bridge.openWebRemoteQr,
        initialTab: initialTab,
      );
    });
  }

  Future<void> _openPcRemoteStudio() async {
    await _withDockSuspended(() async {
      final res = await showPcRemoteConnectDialog(
        context: context,
        bridge: _bridge,
        palette: _p,
        state: _state,
      );
      if (res == true) {
        await _refreshState();
        _syncPcShotLoop();
        _showSnack(tr('Conectado a OBS Studio de PC'));
      } else if (res == false) {
        _pcShotGen++;
        _pcShotLoopActive = false;
        _setPcShot(_pcProgramShot, null);
        _setPcShot(_pcPreviewShot, null);
        await _refreshState();
        unawaited(_ensurePreviewAttached());
        _showSnack(tr('Desconectado de OBS PC · Volviste al celular'));
      }
    });
  }

  Future<void> _openDirectorDeck() async {
    await _withDockSuspended(() async {
      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: Colors.transparent,
        builder: (sheetCtx) => StatefulBuilder(
          builder: (ctx, setSheetState) {
            Future<void> runDeckAction(Map<String, dynamic> payload) async {
              final res = await _bridge.executeAction(payload);
              await _refreshState();
              if (ctx.mounted) setSheetState(() {});
              if (!res.ok && res.error.isNotEmpty) {
                if (payload['action'] == 'toggle_stream' ||
                    payload['action'] == 'start_stream') {
                  if (ctx.mounted) Navigator.pop(ctx);
                  unawaited(_showStreamErrorDialog(res.error));
                } else {
                  _showSnack(trDynamic(res.error), isError: true);
                }
              }
            }

            return DirectorDeckSheet(
              palette: _p,
              state: _state,
              onSelectScene: (name) =>
                  runDeckAction({'action': 'switch_scene', 'scene': name}),
              onTransition: () => runDeckAction({'action': 'transition'}),
              onToggleStudioMode: () =>
                  runDeckAction({'action': 'toggle_studio'}),
              onToggleStream: () => runDeckAction({'action': 'toggle_stream'}),
              onToggleRecord: () => runDeckAction({'action': 'toggle_record'}),
              onToggleMute: (name, muted) => runDeckAction({
                'action': 'set_mute',
                'source': name,
                'muted': muted,
              }),
              onOpenWebRemoteQr: _bridge.openWebRemoteQr,
            );
          },
        ),
      );
    });
  }

  Future<void> _openRemoteAndToolsMenu() async {
    await _withDockSuspended(() async {
      await showModalBottomSheet<void>(
        context: context,
        backgroundColor: _tc.panelBlack,
        shape: const RoundedRectangleBorder(
          borderRadius: BorderRadius.vertical(
            top: Radius.circular(TcUi.panelRadius),
          ),
        ),
        builder: (ctx) => SafeArea(
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(14, 12, 14, 16),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                TcPanelTitle(
                  title: tr('Control remoto y ventanas flotantes'),
                  icon: Icons.cell_tower_rounded,
                ),
                const SizedBox(height: 8),
                ListTile(
                  leading: Icon(
                    Icons.desktop_windows_rounded,
                    color: _state.pcRemoteMode ? _tc.statusReady : _tc.accent,
                  ),
                  title: Text(
                    _state.pcRemoteMode
                        ? tr('OBS Studio de PC ({host})', {
                            'host': _state.pcRemoteHost,
                          })
                        : tr('Conectar a OBS Studio de PC (Wi-Fi)'),
                  ),
                  subtitle: Text(
                    tr('Controla escenas, audio, filtros y vista previa HD'),
                  ),
                  onTap: () {
                    Navigator.pop(ctx);
                    unawaited(_openPcRemoteStudio());
                  },
                ),
                ListTile(
                  leading: Icon(Icons.qr_code_2_rounded, color: _tc.accent),
                  title: Text(tr('Control Remoto Web / WS v5 (QR :4455)')),
                  subtitle: Text(
                    tr('Abre el panel web desde otro dispositivo en tu red'),
                  ),
                  onTap: () {
                    Navigator.pop(ctx);
                    unawaited(_bridge.openWebRemoteQr());
                  },
                ),
                ListTile(
                  leading: Icon(Icons.grid_view_rounded, color: _tc.accent),
                  title: Text(tr('Director Deck en Vivo')),
                  subtitle: Text(
                    tr('Switcher táctil rápido de escenas y audio'),
                  ),
                  onTap: () {
                    Navigator.pop(ctx);
                    unawaited(_openDirectorDeck());
                  },
                ),
                ListTile(
                  leading: Icon(Icons.speed_rounded, color: _tc.accent),
                  title: Text(tr('Rendimiento del celular y perfilador')),
                  subtitle: Text(
                    tr(
                      'Eco / Equilibrado / Pro, estado térmico y tiempos por fuente',
                    ),
                  ),
                  onTap: () {
                    Navigator.pop(ctx);
                    unawaited(_openMobilePerformance());
                  },
                ),
                ListTile(
                  leading: Icon(
                    Icons.picture_in_picture_rounded,
                    color: _tc.accent,
                  ),
                  title: Text(tr('Vista flotante PiP')),
                  onTap: () {
                    Navigator.pop(ctx);
                    unawaited(_bridge.openPictureInPicture(mode: 0));
                  },
                ),
                ListTile(
                  leading: Icon(
                    Icons.chat_bubble_outline_rounded,
                    color: _tc.accent,
                  ),
                  title: Text(tr('Chat flotante (Modo Gaming)')),
                  onTap: () {
                    Navigator.pop(ctx);
                    unawaited(_bridge.openFloatingChat());
                  },
                ),
                ListTile(
                  leading: Icon(Icons.layers_outlined, color: _tc.accent),
                  title: Text(tr('Mostrar / ocultar Overlay flotante')),
                  onTap: () {
                    Navigator.pop(ctx);
                    unawaited(_bridge.toggleFloatingOverlay());
                  },
                ),
              ],
            ),
          ),
        ),
      );
    });
  }

  Future<String?> _showTextPromptDialog({
    required String title,
    required String labelText,
    required String initialValue,
    required String confirmLabel,
  }) {
    return showDialog<String>(
      context: context,
      builder: (_) => ObsTextPromptDialog(
        title: title,
        labelText: labelText,
        initialValue: initialValue,
        confirmLabel: confirmLabel,
      ),
    );
  }

  Future<void> _promptCreateScene() async {
    await _withDockSuspended(() async {
      if (!_state.pcRemoteMode) {
        final profile = await showDialog<String>(
          context: context,
          builder: (ctx) => SimpleDialog(
            title: Text(tr('Preparar escena')),
            children: [
              Padding(
                padding: const EdgeInsets.all(16),
                child: Text(
                  tr(
                    '1. Prepara las fuentes. 2. Configura el destino en Emisión. 3. Comprueba el video y el audio antes de iniciar. La cámara usa 720p30; se conserva el lienzo actual.',
                  ),
                ),
              ),
              SimpleDialogOption(
                onPressed: () => Navigator.pop(ctx, 'camera'),
                child: SizedBox(
                  height: 44,
                  child: Center(child: Text(tr('Crear Cámara + Micrófono'))),
                ),
              ),
              SimpleDialogOption(
                onPressed: () => Navigator.pop(ctx, 'screen_camera'),
                child: SizedBox(
                  height: 44,
                  child: Center(
                    child: Text(tr('Crear Pantalla + Cámara + Micrófono')),
                  ),
                ),
              ),
              SimpleDialogOption(
                onPressed: () => Navigator.pop(ctx, 'empty'),
                child: SizedBox(
                  height: 44,
                  child: Center(child: Text(tr('Crear escena vacía'))),
                ),
              ),
              TextButton(
                onPressed: () => Navigator.pop(ctx),
                child: Text(tr('Cancelar')),
              ),
            ],
          ),
        );
        if (profile == null) return;
        if (profile != 'empty') {
          final result = await _bridge.sceneSourceAction({
            'action': 'prepare_mobile_profile',
            'profile': profile,
          });
          await _refreshState();
          _showSnack(
            result['ok'] == true
                ? tr(
                    'Escena preparada. Revisa los permisos y configura el destino en Emisión.',
                  )
                : (result['error'] is String
                      ? trDynamic(result['error'] as String)
                      : tr('No se pudo preparar la escena')),
            isError: result['ok'] != true,
          );
          return;
        }
      }
      final name = await _showTextPromptDialog(
        title: tr('Nueva escena'),
        labelText: tr('Nombre de la escena'),
        initialValue: tr('Escena {index}', {'index': _state.scenes.length + 1}),
        confirmLabel: tr('Crear'),
      );
      if (name != null && name.isNotEmpty) {
        final res = await _bridge.sceneSourceAction({
          'action': 'create_scene',
          'name': name,
        });
        await _refreshState();
        if (res['ok'] == true) {
          _showSnack(
            tr('Escena "{name}" creada', {'name': res['name'] ?? name}),
          );
        } else if (res['error'] is String) {
          _showSnack(trDynamic(res['error'] as String), isError: true);
        }
      }
    });
  }

  Future<void> _promptRenameScene(String currentName) async {
    if (currentName.isEmpty) return;
    await _withDockSuspended(() async {
      final next = await _showTextPromptDialog(
        title: tr('Renombrar escena'),
        labelText: tr('Nuevo nombre'),
        initialValue: currentName,
        confirmLabel: tr('Renombrar'),
      );
      if (next != null && next.isNotEmpty && next != currentName) {
        final res = await _bridge.sceneSourceAction({
          'action': 'rename_scene',
          'oldName': currentName,
          'newName': next,
        });
        await _refreshState();
        if (res['ok'] == true) {
          _showSnack(tr('Escena renombrada a "{name}"', {'name': next}));
        } else if (res['error'] is String) {
          _showSnack(trDynamic(res['error'] as String), isError: true);
        }
      }
    });
  }

  Future<void> _confirmDeleteScene(String sceneName) async {
    if (sceneName.isEmpty) return;
    await _withDockSuspended(() async {
      final ok = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: Text(tr('Eliminar escena')),
          content: Text(
            tr('¿Seguro que quieres eliminar la escena "{scene}"?', {
              'scene': sceneName,
            }),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: Text(tr('Cancelar')),
            ),
            FilledButton(
              style: FilledButton.styleFrom(backgroundColor: _tc.liveRed),
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(tr('Eliminar')),
            ),
          ],
        ),
      );
      if (ok == true) {
        final res = await _bridge.sceneSourceAction({
          'action': 'delete_scene',
          'name': sceneName,
        });
        await _refreshState();
        if (res['ok'] == true) {
          _showSnack(tr('Escena "{scene}" eliminada', {'scene': sceneName}));
        } else if (res['error'] is String) {
          _showSnack(trDynamic(res['error'] as String), isError: true);
        }
      }
    });
  }

  Future<void> _openAddSource() async {
    await _withDockSuspended(() async {
      final created = await showAddSourceSheet(
        context: context,
        bridge: _bridge,
        palette: _p,
      );
      await _refreshState();
      if (created != null && created.isNotEmpty && mounted) {
        _showSnack(tr('Fuente "{name}" agregada', {'name': created}));
        await showDynamicPropertiesSheet(
          context: context,
          bridge: _bridge,
          palette: _p,
          sourceName: created,
        );
        await _refreshState();
      }
    });
  }

  Future<void> _openCreateGroupDialog({ObsSourceItem? initialSource}) async {
    final topLevelSources = _state.sources
        .where((s) => !s.isGroup && s.parentGroupId < 0)
        .toList();
    await _withDockSuspended(() async {
      final result = await showDialog<({String name, List<int> itemIds})>(
        context: context,
        builder: (_) => _CreateGroupDialog(
          initialName: initialSource != null
              ? tr('Grupo {name}', {'name': initialSource.name})
              : tr('Grupo'),
          initialSelectedIds: {
            if (initialSource != null && !initialSource.isGroup)
              initialSource.id,
          },
          candidates: topLevelSources,
          secondaryTextColor: _tc.textSecondary,
        ),
      );
      if (result == null || !mounted) return;
      final grpName = result.name.trim().isEmpty
          ? tr('Grupo')
          : result.name.trim();
      final res = await _bridge.sceneSourceAction({
        'action': 'create_group',
        'name': grpName,
        if (result.itemIds.isNotEmpty) 'itemIds': result.itemIds,
      });
      if (res['ok'] == true) {
        await _refreshState();
        _showSnack(
          tr('Grupo "{name}" creado', {'name': res['name'] ?? grpName}),
        );
      } else {
        _showSnack(
          res['error'] is String
              ? trDynamic(res['error'] as String)
              : tr('No se pudo crear el grupo'),
          isError: true,
        );
      }
    });
  }

  Future<void> _openAddSourceToGroupDialog(ObsSourceItem group) async {
    final candidates = _state.sources
        .where((s) => !s.isGroup && s.parentGroupId < 0)
        .toList();
    if (candidates.isEmpty) {
      _showSnack(
        tr(
          'No hay fuentes sueltas en esta escena para meter en "{name}"',
          {'name': group.name},
        ),
        isError: true,
      );
      return;
    }
    final picked = <int>{};
    await _withDockSuspended(() async {
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => StatefulBuilder(
          builder: (ctx, setDlg) => AlertDialog(
            title: Text(tr('Meter en "{name}"', {'name': group.name})),
            content: SizedBox(
              width: 340,
              child: SingleChildScrollView(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    for (final src in candidates.reversed)
                      CheckboxListTile(
                        dense: true,
                        contentPadding: EdgeInsets.zero,
                        value: picked.contains(src.id),
                        title: Text(
                          src.name,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                        onChanged: (v) => setDlg(() {
                          if (v == true) {
                            picked.add(src.id);
                          } else {
                            picked.remove(src.id);
                          }
                        }),
                      ),
                  ],
                ),
              ),
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.of(ctx).pop(false),
                child: Text(tr('Cancelar')),
              ),
              FilledButton(
                onPressed: picked.isEmpty
                    ? null
                    : () => Navigator.of(ctx).pop(true),
                child: Text(tr('Agregar ({count})', {'count': picked.length})),
              ),
            ],
          ),
        ),
      );
      if (confirmed != true || picked.isEmpty || !mounted) return;
      for (final id in picked) {
        await _bridge.sceneSourceAction({
          'action': 'add_to_group',
          'id': id,
          'targetGroupId': group.id,
        });
      }
      await _refreshState();
      _showSnack(tr('Fuentes agregadas a "{name}"', {'name': group.name}));
    });
  }

  Future<void> _openMoveSourceToGroupDialog(ObsSourceItem source) async {
    final groups = _state.sources
        .where((s) => s.isGroup && s.id != source.parentGroupId)
        .toList();
    if (groups.isEmpty) {
      await _openCreateGroupDialog(initialSource: source);
      return;
    }
    await _withDockSuspended(() async {
      final targetGroup = await showDialog<ObsSourceItem>(
        context: context,
        builder: (ctx) => SimpleDialog(
          title: Text(tr('Mover "{name}" a grupo', {'name': source.name})),
          children: [
            for (final grp in groups.reversed)
              SimpleDialogOption(
                onPressed: () => Navigator.of(ctx).pop(grp),
                child: Row(
                  children: [
                    Icon(Icons.folder_rounded, size: 18, color: _tc.accent),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Text(
                        '${grp.name} (${grp.children.length})',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                  ],
                ),
              ),
          ],
        ),
      );
      if (targetGroup == null || !mounted) return;
      final res = await _bridge.sceneSourceAction({
        'action': 'add_to_group',
        'id': source.id,
        if (source.parentGroupId > 0) 'groupId': source.parentGroupId,
        'targetGroupId': targetGroup.id,
      });
      if (res['ok'] == true) {
        await _refreshState();
        _showSnack(
          tr('"{source}" movida a "{group}"', {
            'source': source.name,
            'group': targetGroup.name,
          }),
        );
      } else {
        _showSnack(
          res['error'] is String
              ? trDynamic(res['error'] as String)
              : tr('No se pudo mover la fuente al grupo'),
          isError: true,
        );
      }
    });
  }

  Future<void> _openRenameSourceDialog(ObsSourceItem source) async {
    await _withDockSuspended(() async {
      final raw = await _showTextPromptDialog(
        title: source.isGroup ? tr('Renombrar grupo') : tr('Renombrar fuente'),
        labelText: tr('Nuevo nombre'),
        initialValue: source.name,
        confirmLabel: tr('Guardar'),
      );
      final nextName = (raw ?? '').trim();
      if (nextName.isEmpty || nextName == source.name || !mounted) {
        return;
      }
      final res = await _bridge.sceneSourceAction({
        'action': 'rename_source',
        'id': source.id,
        if (source.parentGroupId > 0) 'groupId': source.parentGroupId,
        'name': nextName,
      });
      if (res['ok'] == true) {
        await _refreshState();
      } else {
        _showSnack(
          tr('No se pudo renombrar "{name}"', {'name': source.name}),
          isError: true,
        );
      }
    });
  }

  Future<void> _openSourceTransformEditor(ObsSourceItem sel) async {
    await _withDockSuspended(() async {
      _cropPreviewTexture.value = _state.studioMode
          ? _studioPreviewTextureId
          : _previewTextureId;
      await showTransformEditorSheet(
        context: context,
        bridge: _bridge,
        palette: _p,
        source: sel,
        scene: _state.studioMode ? _state.previewScene : _state.activeScene,
        preview: _state.pcRemoteMode
            ? ValueListenableBuilder<ui.Image?>(
                valueListenable: _state.studioMode
                    ? _pcPreviewShot
                    : _pcProgramShot,
                builder: (_, img, _) => img == null
                    ? Center(child: Text(tr('Vista previa OBS PC...')))
                    : Center(
                        child: AspectRatio(
                          aspectRatio: _state.baseH > 0
                              ? _state.baseW / _state.baseH
                              : 16 / 9,
                          child: RawImage(
                            image: img,
                            fit: BoxFit.contain,
                            filterQuality: FilterQuality.low,
                          ),
                        ),
                      ),
              )
            : ValueListenableBuilder<int?>(
                valueListenable: _cropPreviewTexture,
                builder: (_, id, _) => id == null
                    ? Center(child: Text(tr('Vista previa no disponible')))
                    : Center(
                        child: AspectRatio(
                          aspectRatio: _state.baseH > 0
                              ? _state.baseW / _state.baseH
                              : 16 / 9,
                          child: Texture(
                            textureId: id,
                            filterQuality: FilterQuality.low,
                          ),
                        ),
                      ),
              ),
        onUpdated: _refreshState,
      );
    });
  }

  Future<void> _openTransitionsSheet() async {
    await _withDockSuspended(() async {
      String selectedId = _state.transitionId;
      double duration = _state.transitionDuration.toDouble().clamp(50, 3000);
      String stingerPath = _state.stingerPath;
      double stingerPoint = _state.stingerPointMs.toDouble().clamp(0, 5000);

      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: _p.bgBase,
        builder: (ctx) {
          return StatefulBuilder(
            builder: (ctx, setSheet) {
              final stingerName = stingerPath.isNotEmpty
                  ? stingerPath.split('/').last
                  : tr('Sin video Stinger seleccionado');
              return keyboardSafeSheetFrame(
                ctx,
                maxFraction: 0.86,
                child: SingleChildScrollView(
                  padding: const EdgeInsets.fromLTRB(16, 14, 16, 16),
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Icon(
                            Icons.auto_awesome_motion_rounded,
                            color: _tc.accent,
                            size: 20,
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              tr('Transiciones de escena'),
                              style: const TextStyle(
                                fontSize: 15.5,
                                fontWeight: FontWeight.w800,
                              ),
                            ),
                          ),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            onPressed: () => Navigator.pop(ctx),
                            icon: const Icon(Icons.close_rounded),
                          ),
                        ],
                      ),
                      const SizedBox(height: 10),
                      Wrap(
                        spacing: 6,
                        runSpacing: 6,
                        children: [
                          for (final t in kObsTransitions)
                            ChoiceChip(
                              avatar: Icon(t.icon, size: 15),
                              label: Text(t.localizedLabel),
                              selected: selectedId == t.id,
                              onSelected: (_) =>
                                  setSheet(() => selectedId = t.id),
                            ),
                        ],
                      ),
                      if (selectedId == 'obs_stinger_transition') ...[
                        const SizedBox(height: 12),
                        OutlinedButton.icon(
                          onPressed: () async {
                            final picked = await _bridge.pickBugMedia();
                            if (picked != null) {
                              setSheet(() => stingerPath = picked.path);
                            }
                          },
                          icon: const Icon(Icons.movie_rounded, size: 17),
                          label: Text(
                            stingerPath.isNotEmpty
                                ? tr('Video: {name} (Cambiar...)', {
                                    'name': stingerName,
                                  })
                                : tr('Seleccionar video Stinger...'),
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                        const SizedBox(height: 8),
                        Text(
                          tr('Punto de transición: {ms} ms', {
                            'ms': stingerPoint.round(),
                          }),
                        ),
                        Slider(
                          value: stingerPoint,
                          min: 0,
                          max: 5000,
                          divisions: 100,
                          onChanged: (v) => setSheet(() => stingerPoint = v),
                        ),
                      ] else if (selectedId != 'cut_transition') ...[
                        const SizedBox(height: 12),
                        Row(
                          children: [
                            Text(
                              tr('Duración: {ms} ms', {
                                'ms': duration.round(),
                              }),
                            ),
                            const Spacer(),
                            for (final preset in const [150, 300, 500, 800, 1200])
                              Padding(
                                padding: const EdgeInsets.only(left: 4),
                                child: ChoiceChip(
                                  visualDensity: VisualDensity.compact,
                                  label: Text('$preset'),
                                  selected: duration.round() == preset,
                                  onSelected: (_) => setSheet(
                                    () => duration = preset.toDouble(),
                                  ),
                                ),
                              ),
                          ],
                        ),
                        Slider(
                          value: duration,
                          min: 50,
                          max: 3000,
                          divisions: 59,
                          onChanged: (v) => setSheet(() => duration = v),
                        ),
                      ],
                      const SizedBox(height: 12),
                      SizedBox(
                        width: double.infinity,
                        child: FilledButton.icon(
                          onPressed: () async {
                            final payload = <String, dynamic>{
                              'action': 'set_transition',
                              'id': selectedId,
                              'duration': duration.round(),
                              if (selectedId == 'obs_stinger_transition') ...{
                                'stingerPath': stingerPath,
                                'stingerPointMs': stingerPoint.round(),
                              },
                            };
                            final res = await _bridge.executeAction(payload);
                            if (ctx.mounted) Navigator.pop(ctx);
                            await _refreshState();
                            if (res.ok) {
                              _showSnack(
                                tr('Transición activa: {name}', {
                                  'name': trDynamic(_state.transitionName),
                                }),
                              );
                            } else if (res.error.isNotEmpty) {
                              _showSnack(trDynamic(res.error), isError: true);
                            }
                          },
                          icon: const Icon(Icons.check_rounded, size: 18),
                          label: Text(tr('Aplicar transición')),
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
    });
  }

  Future<void> _openBugConfigSheet(ObsBugSlot slot) async {
    await _withDockSuspended(() async {
      String selectedUuid = slot.uuid;
      String selectedSourceName = slot.sourceName;
      String selectedFilePath = slot.filePath;
      bool selectedIsVideo = slot.isVideo;
      double x = slot.x.toDouble();
      double y = slot.y.toDouble();
      double w = slot.width.toDouble();
      double h = slot.height.toDouble();
      bool visible = slot.assigned ? slot.visible : true;
      final sources = _state.allVideoSources;

      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: _p.bgBase,
        builder: (ctx) {
          return StatefulBuilder(
            builder: (ctx, setSheet) {
              final fileLabel = selectedFilePath.isNotEmpty
                  ? selectedFilePath.split('/').last
                  : tr('Ningún archivo seleccionado');
              return keyboardSafeSheetFrame(
                ctx,
                maxFraction: 0.9,
                child: SingleChildScrollView(
                  padding: const EdgeInsets.fromLTRB(18, 14, 18, 18),
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Icon(Icons.layers_rounded, color: _tc.accent),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              tr('Mosca global {index}', {
                                'index': slot.index + 1,
                              }),
                              style: const TextStyle(
                                fontSize: 16,
                                fontWeight: FontWeight.w800,
                              ),
                            ),
                          ),
                          if (slot.assigned)
                            TextButton.icon(
                              onPressed: () async {
                                await _bridge.executeAction({
                                  'action': 'configure_bug',
                                  'index': slot.index,
                                  'clear': true,
                                });
                                if (ctx.mounted) Navigator.pop(ctx);
                                await _refreshState();
                                _showSnack(
                                  tr('Mosca {index} limpiada', {
                                    'index': slot.index + 1,
                                  }),
                                );
                              },
                              icon: Icon(
                                Icons.delete_outline_rounded,
                                size: 17,
                                color: _tc.liveRed,
                              ),
                              label: Text(
                                tr('Quitar'),
                                style: TextStyle(color: _tc.liveRed),
                              ),
                            ),
                          IconButton(
                            onPressed: () => Navigator.pop(ctx),
                            icon: const Icon(Icons.close_rounded),
                          ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      if (sources.isNotEmpty) ...[
                        Text(
                          tr('Fuente OBS existente'),
                          style: TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w700,
                            color: _tc.textSecondary,
                          ),
                        ),
                        const SizedBox(height: 6),
                        Wrap(
                          spacing: 6,
                          runSpacing: 6,
                          children: [
                            for (final src in sources)
                              ChoiceChip(
                                label: Text(src.name),
                                selected:
                                    selectedFilePath.isEmpty &&
                                    ((selectedUuid.isNotEmpty &&
                                            selectedUuid == src.uuid) ||
                                        (selectedSourceName.isNotEmpty &&
                                            selectedSourceName == src.name)),
                                onSelected: (_) => setSheet(() {
                                  selectedUuid = src.uuid;
                                  selectedSourceName = src.name;
                                  selectedFilePath = '';
                                  selectedIsVideo = false;
                                }),
                              ),
                          ],
                        ),
                        const SizedBox(height: 10),
                      ],
                      OutlinedButton.icon(
                        onPressed: () async {
                          final picked = await _bridge.pickBugMedia();
                          if (picked != null) {
                            setSheet(() {
                              selectedFilePath = picked.path;
                              selectedIsVideo = picked.isVideo;
                              selectedUuid = '';
                              selectedSourceName = '';
                            });
                          }
                        },
                        icon: const Icon(Icons.image_rounded, size: 18),
                        label: Text(
                          selectedFilePath.isNotEmpty
                              ? tr('Archivo: {file} (Cambiar...)', {
                                  'file': fileLabel,
                                })
                              : tr('Cargar imagen o video (PNG / MP4)...'),
                        ),
                      ),
                      const SizedBox(height: 8),
                      SwitchListTile(
                        dense: true,
                        contentPadding: EdgeInsets.zero,
                        title: Text(tr('Visible en Programa')),
                        value: visible,
                        onChanged: (v) => setSheet(() => visible = v),
                      ),
                      _bugSlider(
                        tr('Centro X'),
                        x,
                        0,
                        100,
                        (v) => setSheet(() => x = v),
                      ),
                      _bugSlider(
                        tr('Centro Y'),
                        y,
                        0,
                        100,
                        (v) => setSheet(() => y = v),
                      ),
                      _bugSlider(
                        tr('Ancho'),
                        w,
                        1,
                        100,
                        (v) => setSheet(() => w = v),
                      ),
                      _bugSlider(
                        tr('Alto'),
                        h,
                        1,
                        100,
                        (v) => setSheet(() => h = v),
                      ),
                      const SizedBox(height: 12),
                      SizedBox(
                        width: double.infinity,
                        child: FilledButton.icon(
                          onPressed: () async {
                            final payload = <String, dynamic>{
                              'action': 'configure_bug',
                              'index': slot.index,
                              'x': x.round(),
                              'y': y.round(),
                              'width': w.round(),
                              'height': h.round(),
                              'visible': visible,
                              if (selectedFilePath.isNotEmpty) ...{
                                'filePath': selectedFilePath,
                                'isVideo': selectedIsVideo,
                              } else if (selectedUuid.isNotEmpty ||
                                  selectedSourceName.isNotEmpty) ...{
                                'uuid': selectedUuid,
                                'sourceName': selectedSourceName,
                              },
                            };
                            final res = await _bridge.executeAction(payload);
                            if (ctx.mounted) Navigator.pop(ctx);
                            await _refreshState();
                            if (res.ok) {
                              _showSnack(
                                tr(
                                  'Mosca {index} guardada (sincronizada con Qt)',
                                  {'index': slot.index + 1},
                                ),
                              );
                            } else if (res.error.isNotEmpty) {
                              _showSnack(trDynamic(res.error), isError: true);
                            }
                          },
                          icon: const Icon(Icons.check_rounded),
                          label: Text(tr('Guardar Mosca')),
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
    });
  }

  Widget _bugSlider(
    String label,
    double value,
    double min,
    double max,
    ValueChanged<double> onChanged,
  ) {
    return Row(
      children: [
        SizedBox(
          width: 78,
          child: Text(
            '$label ${value.round()}%',
            style: TextStyle(fontSize: 12, color: _tc.textSecondary),
          ),
        ),
        Expanded(
          child: Slider(
            value: value.clamp(min, max),
            min: min,
            max: max,
            onChanged: onChanged,
          ),
        ),
      ],
    );
  }

  // ===========================================================================
  // CUSTOM BROWSER DOCKS (GECKOVIEW) PANEL (USED IN PRODUCCIÓN -> PANELES & FULLSCREEN)
  // ===========================================================================

  Widget _buildBrowserDocksView() {
    final hasDocks = _browserDocks.isNotEmpty;
    final active = hasDocks
        ? _browserDocks[_selectedDockIndex.clamp(0, _browserDocks.length - 1)]
        : null;

    Widget tinyBtn({
      required IconData icon,
      required String tooltip,
      required VoidCallback onPressed,
      Color? color,
    }) => IconButton(
      tooltip: tooltip,
      onPressed: onPressed,
      icon: Icon(icon, size: 17, color: color),
      padding: EdgeInsets.zero,
      constraints: const BoxConstraints.tightFor(width: 30, height: 28),
      visualDensity: VisualDensity.compact,
      style: IconButton.styleFrom(
        tapTargetSize: MaterialTapTargetSize.shrinkWrap,
      ),
    );

    return Column(
      children: [
        // Draggable raise/lower handle + dock tabs & compact controls in minimal height
        GestureDetector(
          behavior: HitTestBehavior.opaque,
          onVerticalDragEnd: _dockExpanded
              ? null
              : (details) {
                  final v = details.primaryVelocity ?? 0;
                  if (v < -80) {
                    _setPanelsRaised(true);
                  } else if (v > 80) {
                    _setPanelsRaised(false);
                  }
                },
          child: Container(
            padding: const EdgeInsets.fromLTRB(6, 3, 6, 3),
            decoration: BoxDecoration(
              color: _tc.panelBlack,
              border: Border(bottom: BorderSide(color: _tc.borderGray)),
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (!_dockExpanded)
                  InkWell(
                    key: const ValueKey('browser-panel-raise-toggle'),
                    borderRadius: BorderRadius.circular(6),
                    onTap: () => _setPanelsRaised(!_panelsRaised),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 6,
                        vertical: 2,
                      ),
                      child: Row(
                        children: [
                          Icon(
                            _panelsRaised
                                ? Icons.keyboard_arrow_down_rounded
                                : Icons.keyboard_arrow_up_rounded,
                            size: 16,
                            color: _tc.accent,
                          ),
                          const SizedBox(width: 4),
                          Expanded(
                            child: Text(
                              _panelsRaised
                                  ? tr('Bajar · Mostrar pestañas')
                                  : tr('Subir panel · Más espacio'),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 10.5,
                                fontWeight: FontWeight.w700,
                                color: _tc.accent,
                              ),
                            ),
                          ),
                          const SizedBox(width: 6),
                          Container(
                            width: 24,
                            height: 3,
                            decoration: BoxDecoration(
                              color: _tc.borderGray,
                              borderRadius: BorderRadius.circular(2),
                            ),
                          ),
                          if (_panelsRaised) ...[
                            const SizedBox(width: 6),
                            InkWell(
                              onTap: _toggleProductionDrawer,
                              borderRadius: BorderRadius.circular(6),
                              child: Padding(
                                padding: const EdgeInsets.all(2),
                                child: Icon(
                                  Icons.close_rounded,
                                  size: 15,
                                  color: _tc.textSecondary,
                                ),
                              ),
                            ),
                          ],
                        ],
                      ),
                    ),
                  ),
                SizedBox(
                  height: 32,
                  width: double.infinity,
                  child: SingleChildScrollView(
                    scrollDirection: Axis.horizontal,
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        if (_dockExpanded) ...[
                          OutlinedButton.icon(
                            style: OutlinedButton.styleFrom(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 8,
                                vertical: 2,
                              ),
                              minimumSize: const Size(0, 26),
                              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                            ),
                            onPressed: () => _setDockExpanded(false),
                            icon: Icon(
                              Icons.close_fullscreen_rounded,
                              size: 13,
                              color: _tc.accent,
                            ),
                            label: Text(
                              tr('Volver'),
                              style: const TextStyle(fontSize: 11),
                            ),
                          ),
                          const SizedBox(width: 4),
                        ],
                        for (int i = 0; i < _browserDocks.length; i++)
                          Padding(
                            padding: const EdgeInsets.only(right: 4),
                            child: ChoiceChip(
                              visualDensity: const VisualDensity(
                                horizontal: -3,
                                vertical: -4,
                              ),
                              materialTapTargetSize:
                                  MaterialTapTargetSize.shrinkWrap,
                              labelPadding: const EdgeInsets.symmetric(
                                horizontal: 4,
                              ),
                              label: Text(
                                trDynamic(_browserDocks[i].title),
                                style: const TextStyle(
                                  fontSize: 11,
                                  fontWeight: FontWeight.w700,
                                ),
                              ),
                              selected: i == _selectedDockIndex,
                              onSelected: (_) {
                                setState(() => _selectedDockIndex = i);
                                _scheduleBrowserDockSync();
                              },
                            ),
                          ),
                        ActionChip(
                          visualDensity: const VisualDensity(
                            horizontal: -3,
                            vertical: -4,
                          ),
                          materialTapTargetSize:
                              MaterialTapTargetSize.shrinkWrap,
                          labelPadding: const EdgeInsets.only(right: 4),
                          avatar: Icon(
                            Icons.add_rounded,
                            size: 14,
                            color: _tc.accent,
                          ),
                          label: Text(
                            tr('Nuevo'),
                            style: const TextStyle(
                              fontSize: 11,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                          onPressed: () => _openBrowserDockEditor(null),
                        ),
                        const SizedBox(width: 4),
                        PopupMenuButton<LiveDashboardPreset>(
                          key: const ValueKey('panels-live-dashboards-menu'),
                          tooltip: tr(
                            'Abrir panel en vivo (YouTube, Facebook, Twitch, Kick, TikTok)',
                          ),
                          onSelected: (preset) =>
                              unawaited(_openLiveDashboardPreset(preset)),
                          itemBuilder: (_) => [
                            for (final preset in kLiveDashboardPresets)
                              PopupMenuItem<LiveDashboardPreset>(
                                value: preset,
                                child: Row(
                                  children: [
                                    Icon(
                                      preset.icon,
                                      size: 16,
                                      color: preset.color,
                                    ),
                                    const SizedBox(width: 8),
                                    Text(tr(preset.title)),
                                  ],
                                ),
                              ),
                          ],
                          child: Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 7,
                              vertical: 4,
                            ),
                            decoration: BoxDecoration(
                              color: _tc.panelRaised,
                              borderRadius: BorderRadius.circular(14),
                              border: Border.all(color: _tc.borderGray),
                            ),
                            child: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                Icon(
                                  Icons.dashboard_customize_rounded,
                                  size: 13,
                                  color: _tc.accent,
                                ),
                                const SizedBox(width: 4),
                                Text(
                                  tr('Dashboards'),
                                  style: TextStyle(
                                    fontSize: 10.5,
                                    fontWeight: FontWeight.w700,
                                    color: _tc.textPrimary,
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ),
                        const SizedBox(width: 4),
                        ActionChip(
                          key: const ValueKey('panels-paste-stream-key'),
                          visualDensity: const VisualDensity(
                            horizontal: -3,
                            vertical: -4,
                          ),
                          materialTapTargetSize:
                              MaterialTapTargetSize.shrinkWrap,
                          labelPadding: const EdgeInsets.only(right: 4),
                          avatar: Icon(
                            Icons.vpn_key_rounded,
                            size: 13,
                            color: _tc.statusReady,
                          ),
                          label: Text(
                            tr('Pegar clave'),
                            style: const TextStyle(
                              fontSize: 10.5,
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                          onPressed: () =>
                              unawaited(_pasteStreamKeyFromClipboard()),
                        ),
                        if (active != null) ...[
                          const SizedBox(width: 4),
                          tinyBtn(
                            icon: Icons.arrow_back_rounded,
                            tooltip: tr('Atrás'),
                            onPressed: () =>
                                _bridge.browserDockNavigate(active.nativeId, 1),
                          ),
                          tinyBtn(
                            icon: Icons.refresh_rounded,
                            tooltip: tr('Recargar'),
                            onPressed: () =>
                                _bridge.browserDockNavigate(active.nativeId, 0),
                          ),
                          InkWell(
                            borderRadius: BorderRadius.circular(6),
                            onTap: () async {
                              setState(() => active.desktop = !active.desktop);
                              if (await _bridge.saveBrowserDocks(
                                _browserDocks,
                              )) {
                                await _bridge.browserDockNavigate(
                                  active.nativeId,
                                  3,
                                );
                              } else if (mounted) {
                                setState(
                                  () => active.desktop = !active.desktop,
                                );
                                _showSnack(
                                  tr('No se pudo guardar el modo del panel.'),
                                  isError: true,
                                );
                              }
                            },
                            child: Padding(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 5,
                                vertical: 4,
                              ),
                              child: Text(
                                active.desktop ? tr('PC') : tr('Móvil'),
                                style: TextStyle(
                                  fontSize: 10.5,
                                  fontWeight: FontWeight.w800,
                                  color: _tc.accent,
                                ),
                              ),
                            ),
                          ),
                          tinyBtn(
                            icon: Icons.zoom_out_rounded,
                            tooltip: tr('Alejar texto'),
                            onPressed: () =>
                                _bridge.browserDockNavigate(active.nativeId, 5),
                          ),
                          tinyBtn(
                            icon: Icons.zoom_in_rounded,
                            tooltip: tr('Acercar texto'),
                            onPressed: () =>
                                _bridge.browserDockNavigate(active.nativeId, 4),
                          ),
                          tinyBtn(
                            icon: Icons.edit_rounded,
                            tooltip: tr('Editar panel'),
                            onPressed: () =>
                                _openBrowserDockEditor(_selectedDockIndex),
                          ),
                          tinyBtn(
                            icon: _dockExpanded
                                ? Icons.close_fullscreen_rounded
                                : Icons.open_in_full_rounded,
                            tooltip: _dockExpanded
                                ? tr('Reducir')
                                : tr('Pantalla completa'),
                            color: _tc.accent,
                            onPressed: () => _setDockExpanded(!_dockExpanded),
                          ),
                        ],
                      ],
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
        if (active != null)
          Expanded(
            child: Container(
              key: _browserSlotKey,
              color: const Color(0xFF181A20),
              alignment: Alignment.center,
              child: Text(
                tr('Panel de navegador'),
                style: const TextStyle(fontSize: 12, color: Color(0xFF94A3B8)),
              ),
            ),
          )
        else
          Expanded(
            child: Center(
              child: SingleChildScrollView(
                padding: const EdgeInsets.all(16),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(
                      Icons.language_rounded,
                      size: 40,
                      color: _tc.textSecondary,
                    ),
                    const SizedBox(height: 10),
                    Text(
                      tr('Sin paneles personalizados'),
                      style: TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w700,
                        color: _tc.textPrimary,
                      ),
                    ),
                    const SizedBox(height: 6),
                    Text(
                      tr(
                        'Agrega YouTube Studio, Facebook, Twitch o Multichat (sincronizados con Qt y con motor Firefox GeckoView).',
                      ),
                      textAlign: TextAlign.center,
                      style: TextStyle(fontSize: 12, color: _tc.textSecondary),
                    ),
                    const SizedBox(height: 12),
                    Wrap(
                      spacing: 6,
                      runSpacing: 6,
                      alignment: WrapAlignment.center,
                      children: [
                        for (final preset in kLiveDashboardPresets)
                          ActionChip(
                            key: ValueKey('panels-quick-${preset.id}'),
                            avatar: Icon(
                              preset.icon,
                              size: 15,
                              color: preset.color,
                            ),
                            label: Text(
                              tr(preset.title),
                              style: const TextStyle(fontSize: 11.5),
                            ),
                            onPressed: () =>
                                unawaited(_openLiveDashboardPreset(preset)),
                          ),
                      ],
                    ),
                    const SizedBox(height: 14),
                    FilledButton.icon(
                      onPressed: () => _openBrowserDockEditor(null),
                      icon: const Icon(Icons.add_rounded),
                      label: Text(tr('Agregar panel personalizado')),
                    ),
                  ],
                ),
              ),
            ),
          ),
      ],
    );
  }

  Future<void> _openLiveDashboardPreset(LiveDashboardPreset preset) async {
    final existingIdx = _browserDocks.indexWhere(
      (d) =>
          d.url.toLowerCase().contains(preset.hostMatch) ||
          d.title.toLowerCase() == preset.title.toLowerCase(),
    );
    if (existingIdx >= 0) {
      setState(() => _selectedDockIndex = existingIdx);
      _scheduleBrowserDockSync();
      return;
    }
    final dock = ObsBrowserDock(
      uuid: '${DateTime.now().microsecondsSinceEpoch.toRadixString(16)}dock',
      title: preset.title,
      url: preset.url,
      desktop: true,
    );
    final next = [..._browserDocks, dock];
    final ok = await _bridge.saveBrowserDocks(next);
    if (!mounted) return;
    if (!ok) {
      _showSnack(
        tr('No se pudo abrir {title}.', {'title': tr(preset.title)}),
        isError: true,
      );
      return;
    }
    setState(() {
      _browserDocks = next;
      _selectedDockIndex = next.length - 1;
    });
    _scheduleBrowserDockSync();
    _showSnack(tr('{title} listo en Firefox', {'title': tr(preset.title)}));
  }

  Future<void> _pasteStreamKeyFromClipboard() async {
    final clip = await Clipboard.getData(Clipboard.kTextPlain);
    final text = clip?.text?.trim() ?? '';
    if (!mounted) return;
    if (text.isEmpty) {
      _showSnack(
        tr(
          'El portapapeles está vacío. Copia tu clave o servidor desde el panel web y toca Pegar clave.',
        ),
        isError: true,
      );
      return;
    }
    final lower = text.toLowerCase();
    final isServerUrl =
        lower.startsWith('rtmp://') ||
        lower.startsWith('rtmps://') ||
        lower.startsWith('srt://') ||
        lower.startsWith('rist://') ||
        lower.startsWith('http://') ||
        lower.startsWith('https://');
    final cfg = await _bridge.getSettings();
    if (!mounted) return;

    // Infer platform from the currently active browser dock if possible.
    String inferredPlatform = cfg.platform;
    if (_browserDocks.isNotEmpty &&
        _selectedDockIndex < _browserDocks.length) {
      final curUrl = _browserDocks[_selectedDockIndex].url.toLowerCase();
      for (final preset in kLiveDashboardPresets) {
        if (curUrl.contains(preset.hostMatch)) {
          inferredPlatform = preset.platformId;
          break;
        }
      }
    }

    await _withDockSuspended(() async {
      String targetPlatform = inferredPlatform;
      final saved = await showDialog<bool>(
        context: context,
        builder: (ctx) => StatefulBuilder(
          builder: (ctx, setDlg) {
            final preset = presetForId(targetPlatform);
            final previewText = isServerUrl
                ? text
                : (text.length > 10
                      ? '${text.substring(0, 4)}••••${text.substring(text.length - 4)}'
                      : '••••••');
            return AlertDialog(
              title: Text(
                isServerUrl
                    ? tr('Guardar servidor desde portapapeles')
                    : tr('Guardar clave desde portapapeles'),
              ),
              content: SingleChildScrollView(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      isServerUrl
                          ? tr('Servidor detectado:')
                          : tr('Clave detectada:'),
                      style: TextStyle(fontSize: 11.5, color: _tc.textSecondary),
                    ),
                    const SizedBox(height: 4),
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.all(8),
                      decoration: BoxDecoration(
                        color: _tc.panelRaised,
                        borderRadius: BorderRadius.circular(8),
                        border: Border.all(color: _tc.borderGray),
                      ),
                      child: Text(
                        previewText,
                        style: const TextStyle(
                          fontSize: 12,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                    const SizedBox(height: 10),
                    Text(
                      tr('Guardar en plataforma:'),
                      style: const TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                    const SizedBox(height: 6),
                    Wrap(
                      spacing: 6,
                      runSpacing: 6,
                      children: [
                        for (final p in kStreamPlatforms)
                          ChoiceChip(
                            label: Text(tr(p.label)),
                            selected: targetPlatform == p.id,
                            onSelected: (_) =>
                                setDlg(() => targetPlatform = p.id),
                          ),
                      ],
                    ),
                    if (!isServerUrl && preset.hasOfficialServer) ...[
                      const SizedBox(height: 8),
                      Text(
                        tr(
                          'Si el servidor de {platform} estaba vacío, se completará con el servidor oficial.',
                          {'platform': tr(preset.label)},
                        ),
                        style: TextStyle(
                          fontSize: 11,
                          color: _tc.textSecondary,
                        ),
                      ),
                    ],
                  ],
                ),
              ),
              actions: [
                TextButton(
                  onPressed: () => Navigator.pop(ctx, false),
                  child: Text(tr('Cancelar')),
                ),
                FilledButton.icon(
                  onPressed: () => Navigator.pop(ctx, true),
                  icon: const Icon(Icons.save_rounded, size: 16),
                  label: Text(tr('Guardar')),
                ),
              ],
            );
          },
        ),
      );

      if (saved != true || !mounted) return;
      final existingProfile = cfg.profileFor(targetPlatform);
      final preset = presetForId(targetPlatform);
      String nextServer = existingProfile.server.isNotEmpty
          ? existingProfile.server
          : (targetPlatform == cfg.platform ? cfg.server : '');
      String nextKey = existingProfile.key.isNotEmpty
          ? existingProfile.key
          : (targetPlatform == cfg.platform ? cfg.key : '');
      if (isServerUrl) {
        nextServer = normalizeStreamServer(text, platformId: targetPlatform);
      } else {
        nextKey = text;
        if (nextServer.trim().isEmpty && preset.hasOfficialServer) {
          nextServer = preset.defaultServer;
        }
      }
      cfg.platform = targetPlatform;
      cfg.server = nextServer;
      cfg.key = nextKey;
      cfg.setProfile(targetPlatform, server: nextServer, key: nextKey);
      final ok = await _bridge.saveSettings(cfg);
      await _refreshState();
      _showSnack(
        ok
            ? (isServerUrl
                  ? tr(
                      'Servidor guardada para {platform}. ¡Listo para transmitir!',
                      {'platform': tr(preset.label)},
                    )
                  : tr(
                      'Clave guardada para {platform}. ¡Listo para transmitir!',
                      {'platform': tr(preset.label)},
                    ))
            : tr('No se pudo guardar la configuración de transmisión.'),
        isError: !ok,
      );
    });
  }

  Future<void> _openBrowserDockEditor(int? editIndex) async {
    await _withDockSuspended(() async {
      final existing =
          (editIndex != null &&
              editIndex >= 0 &&
              editIndex < _browserDocks.length)
          ? _browserDocks[editIndex]
          : null;
      final titleCtrl = TextEditingController(text: existing?.title ?? '');
      final urlCtrl = TextEditingController(text: existing?.url ?? 'https://');
      bool desktop = existing?.desktop ?? true;
      bool saving = false;
      String? saveError;

      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        backgroundColor: _tc.panelBlack,
        builder: (ctx) {
          return StatefulBuilder(
            builder: (ctx, setSheet) {
              return keyboardSafeSheetFrame(
                ctx,
                maxFraction: 0.9,
                child: SingleChildScrollView(
                  padding: const EdgeInsets.fromLTRB(18, 14, 18, 18),
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Icon(Icons.language_rounded, color: _tc.accent),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              existing == null
                                  ? tr('Nuevo panel personalizado')
                                  : tr('Editar panel personalizado'),
                              style: const TextStyle(
                                fontSize: 16,
                                fontWeight: FontWeight.w800,
                              ),
                            ),
                          ),
                          if (existing != null)
                            TextButton.icon(
                              onPressed: saving
                                  ? null
                                  : () async {
                                      final delId = existing.nativeId;
                                      setSheet(() => saving = true);
                                      final next = [..._browserDocks]
                                        ..remove(existing);
                                      final ok = await _bridge.saveBrowserDocks(
                                        next,
                                      );
                                      if (!mounted) return;
                                      if (!ok) {
                                        if (ctx.mounted) {
                                          setSheet(() {
                                            saving = false;
                                            saveError = tr(
                                              'No se pudo eliminar el panel.',
                                            );
                                          });
                                        }
                                        return;
                                      }
                                      setState(() {
                                        _browserDocks = next;
                                        _startedDockIds.remove(delId);
                                        _lastDockBounds.remove(delId);
                                        if (_selectedDockIndex >=
                                            _browserDocks.length) {
                                          _selectedDockIndex =
                                              _browserDocks.isEmpty
                                              ? 0
                                              : _browserDocks.length - 1;
                                        }
                                      });
                                      await _bridge.browserDockDestroy(delId);
                                      if (ctx.mounted) Navigator.pop(ctx);
                                      _showSnack(tr('Panel eliminado'));
                                    },
                              icon: Icon(
                                Icons.delete_outline_rounded,
                                size: 17,
                                color: _tc.liveRed,
                              ),
                              label: Text(
                                tr('Eliminar'),
                                style: TextStyle(color: _tc.liveRed),
                              ),
                            ),
                          IconButton(
                            onPressed: () => Navigator.pop(ctx),
                            icon: const Icon(Icons.close_rounded),
                          ),
                        ],
                      ),
                      const SizedBox(height: 10),
                      TextField(
                        controller: titleCtrl,
                        decoration: InputDecoration(
                          labelText: tr(
                            'Nombre del panel (ej. YouTube, Chat, Facebook)',
                          ),
                        ),
                      ),
                      const SizedBox(height: 10),
                      TextField(
                        controller: urlCtrl,
                        keyboardType: TextInputType.url,
                        decoration: InputDecoration(
                          labelText: tr('URL (ej. https://studio.youtube.com)'),
                        ),
                      ),
                      const SizedBox(height: 8),
                      SwitchListTile(
                        dense: true,
                        contentPadding: EdgeInsets.zero,
                        title: Text(tr('Modo Escritorio (PC)')),
                        subtitle: Text(
                          tr('Recomendado para YouTube Studio y paneles web'),
                        ),
                        value: desktop,
                        onChanged: (v) => setSheet(() => desktop = v),
                      ),
                      if (saveError != null)
                        Text(saveError!, style: TextStyle(color: _tc.liveRed)),
                      const SizedBox(height: 10),
                      SizedBox(
                        width: double.infinity,
                        child: FilledButton.icon(
                          onPressed: saving
                              ? null
                              : () async {
                                  final t = titleCtrl.text.trim();
                                  final u = urlCtrl.text.trim();
                                  if (t.isEmpty || u.isEmpty) {
                                    _showSnack(
                                      tr('Completa nombre y URL'),
                                      isError: true,
                                    );
                                    return;
                                  }
                                  final dock = ObsBrowserDock(
                                    uuid:
                                        existing?.uuid ??
                                        '${DateTime.now().microsecondsSinceEpoch.toRadixString(16)}dock',
                                    title: t,
                                    url: u,
                                    desktop: desktop,
                                    qtPlaced: existing?.qtPlaced ?? false,
                                  );
                                  final next = [..._browserDocks];
                                  if (existing == null) {
                                    next.add(dock);
                                  } else {
                                    next[editIndex!] = dock;
                                  }
                                  setSheet(() => saving = true);
                                  final ok = await _bridge.saveBrowserDocks(
                                    next,
                                  );
                                  if (!mounted) return;
                                  if (!ok) {
                                    if (ctx.mounted) {
                                      setSheet(() {
                                        saving = false;
                                        saveError = tr(
                                          'No se pudo guardar el panel.',
                                        );
                                      });
                                    }
                                    return;
                                  }
                                  setState(() {
                                    _browserDocks = next;
                                    _selectedDockIndex = next.indexOf(dock);
                                  });
                                  if (existing != null) {
                                    await _bridge.browserDockUpsert(
                                      dock.nativeId,
                                      dock.url,
                                      dock.desktop,
                                    );
                                  }
                                  if (ctx.mounted) Navigator.pop(ctx);
                                  _showSnack(
                                    tr('Panel guardado para Flutter y Qt'),
                                  );
                                },
                          icon: const Icon(Icons.check_rounded),
                          label: Text(tr('Guardar panel')),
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
      Future<void>.delayed(const Duration(milliseconds: 600), () {
        titleCtrl.dispose();
        urlCtrl.dispose();
      });
    });
  }

  // ===========================================================================
  // PREVIEW SURFACES & TRANSFORM BAR
  // ===========================================================================

  ObsSourceItem? get _selectedSource {
    if (_selectedSourceId == null) return null;
    for (final s in _state.sources) {
      if (s.id == _selectedSourceId) return s;
    }
    return null;
  }

  Widget _buildPreviewVisual({
    required int? textureId,
    required ValueNotifier<ui.Image?> remoteNotifier,
  }) {
    if (_state.pcRemoteMode) {
      return RepaintBoundary(
        child: ValueListenableBuilder<ui.Image?>(
          valueListenable: remoteNotifier,
          builder: (_, img, _) {
            if (img == null) {
              return TcProgramLoadingSkeleton(
                message: tr('Recibiendo vista previa HD de OBS PC...'),
              );
            }
            return RawImage(
              image: img,
              fit: BoxFit.contain,
              filterQuality: FilterQuality.low,
            );
          },
        ),
      );
    }
    if (textureId != null) {
      return RepaintBoundary(
        child: Texture(textureId: textureId, filterQuality: FilterQuality.low),
      );
    }
    return TcProgramLoadingSkeleton(
      message: _state.connected
          ? tr('Conectando vista previa GPU...')
          : tr('Cargando motor libobs directo...'),
    );
  }

  Widget _buildCanvasOverlay() => CanvasTransformOverlay(
    sources: _state.sources,
    baseW: _state.baseW,
    baseH: _state.baseH,
    selectedId: _selectedSourceId,
    onSelect: (id) => setState(() => _selectedSourceId = id),
    onTransformDelta: (id, dx, dy, sf, save) async {
      await _bridge.sceneSourceAction({
        'action': 'transform_delta',
        'id': id,
        'dx': dx,
        'dy': dy,
        'scaleFactor': sf,
        'save': save,
      });
      if (save) await _refreshState();
    },
    onCameraZoom: (id, zoom, save) async {
      await _bridge.sceneSourceAction({
        'action': 'camera_zoom',
        'id': id,
        'zoom': zoom,
        'save': save,
      });
      if (save) await _refreshState();
    },
    onCameraFocus: (id, nx, ny) => _bridge.focusCamera(nx, ny),
    showInternalZoomBadge: false,
    onZoomBadgeChanged: (val) => _livePinchZoom.value = val,
  );

  Widget? _buildSelectedTransformBar() {
    final sel = _selectedSource;
    if (sel == null) return null;
    return CanvasTransformToolbar(
      source: sel,
      palette: _p,
      onToggleLock: () async {
        await _bridge.sceneSourceAction({
          'action': 'set_source_locked',
          'id': sel.id,
          'locked': !sel.locked,
        });
        await _refreshState();
      },
      onPreset: (preset) async {
        await _bridge.sceneSourceAction({
          'action': 'transform_preset',
          'id': sel.id,
          'preset': preset,
        });
        await _refreshState();
      },
      onFineTune: () => _openSourceTransformEditor(sel),
      onUndo: !_state.canUndo
          ? null
          : () async {
              await _bridge.sceneSourceAction({'action': 'undo_transform'});
              await _refreshState();
            },
      onRedo: !_state.canRedo
          ? null
          : () async {
              await _bridge.sceneSourceAction({'action': 'redo_transform'});
              await _refreshState();
            },
      onClose: () => setState(() => _selectedSourceId = null),
    );
  }

  // ===========================================================================
  // TC STUDIO CONTROL RAIL (RIGHT IN LANDSCAPE / BOTTOM IN PORTRAIT)
  // ===========================================================================

  Widget _buildControlRail({required bool horizontal}) {
    final totalLive = (_state.streaming ? 1 : 0) + _extraActiveStreams;
    final anyLive = totalLive > 0;
    final isVerticalCanvas = _state.baseH > _state.baseW;
    final buttons = <Widget>[
      TcToolButton(
        key: const ValueKey('rail-studio-mode'),
        tooltip: tr('Modo Estudio (Previa / Programa)'),
        icon: Icons.view_week_outlined,
        label: tr('STUDIO'),
        selected: _state.studioMode,
        tone: _tc.accent,
        onPressed: _state.connected
            ? () async {
                await _bridge.executeAction({'action': 'toggle_studio'});
                await _refreshState();
              }
            : null,
      ),
      TcToolButton(
        key: const ValueKey('rail-audio-mixer'),
        tooltip: tr('Mezclador de audio'),
        icon: Icons.tune_rounded,
        label: tr('AUDIO'),
        selected:
            _leftPanelOpen && _productionTab == TcProductionPanel.tabAudio,
        tone: _tc.accent,
        onPressed: () => _openProductionTab(TcProductionPanel.tabAudio),
      ),
      TcToolButton(
        key: const ValueKey('rail-record'),
        tooltip: _state.recording
            ? tr('Detener grabación')
            : tr('Iniciar grabación'),
        icon: _state.recording
            ? Icons.stop_circle_rounded
            : Icons.fiber_manual_record,
        selected: _state.recording,
        tone: _tc.recordRed,
        onPressed: _state.connected ? _toggleRecord : null,
      ),
      if (_state.recording && _state.canPauseRecording)
        TcToolButton(
          key: const ValueKey('rail-pause-record'),
          tooltip: _state.recordingPaused
              ? tr('Reanudar grabación')
              : tr('Pausar grabación'),
          icon: _state.recordingPaused
              ? Icons.play_arrow_rounded
              : Icons.pause_rounded,
          label: _state.recordingPaused ? tr('SEG') : tr('PAUSA'),
          selected: _state.recordingPaused,
          tone: _tc.statusWarn,
          onPressed: _togglePauseRecord,
        ),
      if (!_state.pcRemoteMode)
        TcToolButton(
          key: const ValueKey('rail-multiview'),
          tooltip: tr('Multiview en vivo (mosaico GPU de escenas)'),
          icon: Icons.grid_view_rounded,
          label: tr('MULTI'),
          selected: _multiviewOpen,
          tone: _tc.accent,
          onPressed: _state.connected ? _openMultiview : null,
        ),
      TcToolButton(
        key: const ValueKey('rail-replay'),
        tooltip: _state.replayActive
            ? tr('Detener Búfer Repetición (30s)')
            : tr('Iniciar Búfer Repetición (30s)'),
        icon: Icons.replay_30_rounded,
        selected: _state.replayActive,
        tone: _tc.statusReady,
        onPressed: _state.connected ? _toggleReplay : null,
      ),
      if (_state.replayActive)
        TcToolButton(
          key: const ValueKey('rail-save-replay'),
          tooltip: tr('Guardar clip instantáneo (MP4)'),
          icon: Icons.save_alt_rounded,
          selected: true,
          tone: _tc.accent,
          onPressed: _saveReplay,
        ),
      TcToolButton(
        key: const ValueKey('rail-go-live'),
        tooltip: anyLive
            ? tr('Gestionar transmisión en vivo / Multistream')
            : tr('Iniciar emisión / Multistream'),
        icon: anyLive ? Icons.stop_rounded : Icons.live_tv_rounded,
        selected: anyLive || _state.reconnecting,
        tone: anyLive ? _tc.liveRed : _tc.statusReady,
        badge: totalLive > 1 ? '$totalLive' : null,
        onPressed: _state.connected ? _handleLiveButtonTap : null,
      ),
      TcToolButton(
        key: const ValueKey('rail-outputs'),
        tooltip: tr('Salidas de estudio (SRT, NDI, HDMI, ISO, PTZ)'),
        icon: Icons.hub_rounded,
        label: tr('OUT'),
        tone: _tc.statusWarn,
        onPressed: () => _openProductionTools(initialTab: 2),
      ),
      TcToolButton(
        key: const ValueKey('rail-orientation'),
        tooltip: isVerticalCanvas
            ? tr('Cambiar lienzo a Horizontal 16:9')
            : tr('Cambiar lienzo a Vertical 9:16'),
        icon: Icons.screen_rotation_rounded,
        selected: isVerticalCanvas,
        tone: _tc.accent,
        onPressed: (!_state.connected || _state.streaming || _state.recording)
            ? null
            : _toggleCanvasOrientation,
      ),
      TcToolButton(
        key: const ValueKey('rail-remote'),
        tooltip: tr('Control Remoto, OBS PC, Director y PiP'),
        icon: Icons.cell_tower_rounded,
        selected: _state.pcRemoteMode,
        tone: _state.pcRemoteMode
            ? _tc.statusReady
            : const Color(0xFF38BDF8),
        onPressed: _openRemoteAndToolsMenu,
      ),
      TcToolButton(
        key: const ValueKey('rail-safe-lock'),
        tooltip: tr('Modo Directo Seguro (Bloquear pantalla OLED)'),
        icon: Icons.lock_outline_rounded,
        tone: _tc.statusWarn,
        onPressed: _enterSafeLock,
      ),
      TcToolButton(
        key: const ValueKey('open-general-settings'),
        tooltip: tr('Ajustes generales (incluye cambio a Qt)'),
        icon: Icons.settings_outlined,
        selected: _settingsScreenOpen,
        onPressed: _openGeneralSettings,
      ),
    ];

    return RepaintBoundary(
      child: Container(
        key: const ValueKey('mobile-bottom-controls'),
        decoration: BoxDecoration(
          color: _tc.panelBlack.withValues(alpha: 0.96),
          borderRadius: BorderRadius.circular(TcUi.panelRadius),
          border: Border.all(color: _tc.borderGray),
          boxShadow: [
            BoxShadow(
              color: _tc.softShadow,
              blurRadius: 8,
              offset: const Offset(0, 4),
            ),
          ],
        ),
        child: ClipRRect(
          borderRadius: BorderRadius.circular(TcUi.panelRadius),
          child: horizontal
              ? SingleChildScrollView(
                  physics: const BouncingScrollPhysics(),
                  scrollDirection: Axis.horizontal,
                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 5),
                  child: Row(mainAxisSize: MainAxisSize.min, children: buttons),
                )
              : SingleChildScrollView(
                  physics: const BouncingScrollPhysics(),
                  scrollDirection: Axis.vertical,
                  padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 6),
                  child: Column(mainAxisSize: MainAxisSize.min, children: buttons),
                ),
        ),
      ),
    );
  }

  void _scheduleScreenAuthAutoHide() {
    _screenAuthHideTimer?.cancel();
    _screenAuthHideTimer = Timer(const Duration(seconds: 8), () {
      if (!mounted) return;
      if (!_screenAuthDismissed) {
        setState(() => _screenAuthDismissed = true);
      }
    });
  }

  void _schedulePlaybackSilenceAutoHide() {
    _playbackSilenceHideTimer?.cancel();
    _playbackSilenceHideTimer = Timer(const Duration(seconds: 12), () {
      if (!mounted) return;
      if (!_playbackSilenceDismissed) {
        setState(() => _playbackSilenceDismissed = true);
      }
    });
  }

  Widget _buildScreenCaptureChip() {
    final requesting = _state.screenCaptureStatus == 'requesting';
    return Material(
      key: const ValueKey('screen-auth-compact-chip'),
      color: _tc.panelBlack.withValues(alpha: 0.88),
      shape: StadiumBorder(
        side: BorderSide(color: _tc.statusWarn.withValues(alpha: 0.85)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          InkWell(
            borderRadius: const BorderRadius.horizontal(
              left: Radius.circular(999),
            ),
            onTap: requesting ? null : _bridge.requestScreenCapture,
            child: Padding(
              padding: const EdgeInsets.fromLTRB(9, 4, 6, 4),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Icon(
                    Icons.screen_share_rounded,
                    size: 13,
                    color: _tc.statusWarn,
                  ),
                  const SizedBox(width: 5),
                  Text(
                    requesting ? tr('Pantalla…') : tr('Pantalla · Activar'),
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.w700,
                      color: _tc.textPrimary,
                    ),
                  ),
                ],
              ),
            ),
          ),
          InkWell(
            key: const ValueKey('screen-auth-dismiss'),
            borderRadius: const BorderRadius.horizontal(
              right: Radius.circular(999),
            ),
            onTap: () {
              _screenAuthHideTimer?.cancel();
              setState(() => _screenAuthDismissed = true);
            },
            child: Padding(
              padding: const EdgeInsets.fromLTRB(4, 4, 8, 4),
              child: Icon(
                Icons.close_rounded,
                size: 13,
                color: _tc.textSecondary,
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildPlaybackSilencedChip() {
    final src = _state.playbackBlockedSource.trim();
    final shortText = src.isNotEmpty
        ? tr('Audio interno bloqueado ({source})', {'source': src})
        : tr('Audio interno bloqueado por la app abierta');
    return Material(
      key: const ValueKey('playback-silenced-chip'),
      color: _tc.panelBlack.withValues(alpha: 0.9),
      shape: StadiumBorder(
        side: BorderSide(color: _tc.statusWarn.withValues(alpha: 0.9)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          InkWell(
            borderRadius: const BorderRadius.horizontal(
              left: Radius.circular(999),
            ),
            onTap: () {
              _showSnack(
                src.isNotEmpty
                    ? tr(
                        'Android bloquea el audio interno de {source} por política DRM/privacidad. Usa el micrófono o una app que permita captura interna.',
                        {'source': src},
                      )
                    : tr(
                        'Android bloquea el audio interno de la app abierta por política DRM/privacidad. Usa el micrófono o una app que permita captura interna.',
                      ),
                isError: true,
              );
            },
            child: Padding(
              padding: const EdgeInsets.fromLTRB(9, 4, 6, 4),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Icon(
                    Icons.volume_off_rounded,
                    size: 13,
                    color: _tc.statusWarn,
                  ),
                  const SizedBox(width: 5),
                  ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 250),
                    child: Text(
                      shortText,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 11,
                        fontWeight: FontWeight.w700,
                        color: _tc.textPrimary,
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
          InkWell(
            key: const ValueKey('playback-silenced-dismiss'),
            borderRadius: const BorderRadius.horizontal(
              right: Radius.circular(999),
            ),
            onTap: () {
              _playbackSilenceHideTimer?.cancel();
              setState(() => _playbackSilenceDismissed = true);
            },
            child: Padding(
              padding: const EdgeInsets.fromLTRB(4, 4, 8, 4),
              child: Icon(
                Icons.close_rounded,
                size: 13,
                color: _tc.textSecondary,
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildNetworkHealthChip() {
    final critical =
        _state.streamHealth >= 2 || _state.streamCongestion >= 0.70;
    final tone = critical ? _tc.liveRed : _tc.statusWarn;
    final kbps = _state.streamBitrateKbps.round();
    final metric = _state.droppedFrames > 0
        ? tr('{count} drop', {'count': _state.droppedFrames})
        : (kbps > 0
              ? '$kbps kbps'
              : '${(_state.streamCongestion * 100).round()}%');
    final label = critical
        ? tr('Red crítica · {metric}', {'metric': metric})
        : tr('Red inestable · {metric}', {'metric': metric});
    return Material(
      key: const ValueKey('network-health-warning-chip'),
      color: _tc.panelBlack.withValues(alpha: 0.92),
      shape: StadiumBorder(side: BorderSide(color: tone.withValues(alpha: 0.9))),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          InkWell(
            borderRadius: const BorderRadius.horizontal(
              left: Radius.circular(999),
            ),
            onTap: () => _withDockSuspended(() async {
              await showStatsSheet(
                context: context,
                palette: _p,
                stateProvider: () => _state,
                bridge: _bridge,
                onSnack: _showSnack,
              );
            }),
            child: Padding(
              padding: const EdgeInsets.fromLTRB(9, 4, 6, 4),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Icon(
                    critical
                        ? Icons.wifi_tethering_error_rounded
                        : Icons.network_check_rounded,
                    size: 13,
                    color: tone,
                  ),
                  const SizedBox(width: 5),
                  Text(
                    label,
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.w800,
                      color: tone,
                    ),
                  ),
                ],
              ),
            ),
          ),
          InkWell(
            key: const ValueKey('network-health-warning-dismiss'),
            borderRadius: const BorderRadius.horizontal(
              right: Radius.circular(999),
            ),
            onTap: () => setState(() => _netAlertDismissed = true),
            child: Padding(
              padding: const EdgeInsets.fromLTRB(4, 4, 8, 4),
              child: Icon(
                Icons.close_rounded,
                size: 13,
                color: _tc.textSecondary,
              ),
            ),
          ),
        ],
      ),
    );
  }

  // ===========================================================================
  // MAIN BUILD — TC STUDIO FULLSCREEN PRODUCTION CONSOLE
  // ===========================================================================

  @override
  Widget build(BuildContext context) {
    if (_canShowBrowserDock) {
      _scheduleBrowserDockSync();
    }
    final viewPadding = MediaQuery.viewPaddingOf(context);
    final selectedBar = _buildSelectedTransformBar();

    return PopScope(
      canPop:
          !_safeLockActive &&
          !_multiviewOpen &&
          !_settingsScreenOpen &&
          !_dockExpanded &&
          !_leftPanelOpen,
      onPopInvokedWithResult: (didPop, _) {
        if (didPop) return;
        if (_multiviewOpen) {
          _closeMultiview();
        } else if (_settingsScreenOpen) {
          _closeGeneralSettings();
        } else if (_dockExpanded) {
          _setDockExpanded(false);
        } else if (_leftPanelOpen) {
          _toggleProductionDrawer();
        }
      },
      child: Scaffold(
        resizeToAvoidBottomInset: false,
        body: Stack(
          children: [
            if (_dockExpanded)
              SafeArea(child: _buildBrowserDocksView())
            else
              LayoutBuilder(
                builder: (context, screenConstraints) {
                  final screenAspectRatio =
                      (_state.baseW > 0 && _state.baseH > 0)
                      ? (_state.baseW / _state.baseH)
                      : (16 / 9);
                  final safeWidth = math.max(
                    0.0,
                    screenConstraints.maxWidth - viewPadding.horizontal,
                  );
                  final safeHeight = math.max(
                    0.0,
                    screenConstraints.maxHeight - viewPadding.vertical,
                  );
                  final isPortrait = safeHeight > safeWidth;
                  const reservedLeftBand = 46.0;
                  const reservedPortraitTopBand = 48.0;
                  const reservedPortraitBottomBand = 68.0;
                  const reservedLandscapeRightBand = 52.0;

                  final minProgramLeft = (!_state.studioMode && !isPortrait)
                      ? viewPadding.left + reservedLeftBand
                      : viewPadding.left;
                  final maxProgramRight = (!_state.studioMode && !isPortrait)
                      ? screenConstraints.maxWidth -
                            viewPadding.right -
                            reservedLandscapeRightBand
                      : screenConstraints.maxWidth - viewPadding.right;
                  final minProgramTop = (!_state.studioMode && isPortrait)
                      ? viewPadding.top + reservedPortraitTopBand
                      : viewPadding.top;
                  final maxProgramBottom = (!_state.studioMode && isPortrait)
                      ? screenConstraints.maxHeight -
                            viewPadding.bottom -
                            reservedPortraitBottomBand
                      : screenConstraints.maxHeight - viewPadding.bottom;

                  final availableProgramHeight = math.max(
                    0.0,
                    maxProgramBottom - minProgramTop,
                  );
                  final rawAvailableWidth = math.max(
                    0.0,
                    maxProgramRight - minProgramLeft,
                  );
                  final double availableProgramWidth;
                  if (!_state.studioMode && !isPortrait) {
                    // Center symmetrically inside the usable safe area (not skewed by camera cutout)
                    // while maximizing Program size cleanly between the left menu/VU and right rail.
                    final safeCenterX = viewPadding.left + safeWidth / 2;
                    final centeredHalfWidth = math.min(
                      safeCenterX - minProgramLeft,
                      maxProgramRight - safeCenterX,
                    );
                    final maxCenteredWidth = math.max(
                      0.0,
                      centeredHalfWidth * 2,
                    );
                    availableProgramWidth = maxCenteredWidth >= 240.0
                        ? maxCenteredWidth
                        : rawAvailableWidth;
                  } else {
                    availableProgramWidth = rawAvailableWidth;
                  }

                  final screenProgramWidth = math.min(
                    availableProgramWidth,
                    availableProgramHeight * screenAspectRatio,
                  );
                  final screenProgramHeight =
                      screenProgramWidth / screenAspectRatio;
                  final idealLeft =
                      minProgramLeft +
                      (rawAvailableWidth - screenProgramWidth) / 2;
                  final idealTop =
                      minProgramTop +
                      (availableProgramHeight - screenProgramHeight) / 2;
                  final maxProgramLeft = math.max(
                    minProgramLeft,
                    maxProgramRight - screenProgramWidth,
                  );
                  final maxProgramTop = math.max(
                    minProgramTop,
                    maxProgramBottom - screenProgramHeight,
                  );
                  final screenProgramFrame = Rect.fromLTWH(
                    idealLeft.clamp(minProgramLeft, maxProgramLeft),
                    idealTop.clamp(minProgramTop, maxProgramTop),
                    screenProgramWidth,
                    screenProgramHeight,
                  );

                  final leftProgramMatte = math.max(
                    0.0,
                    screenProgramFrame.left - viewPadding.left,
                  );
                  final bottomProgramMatte = math.max(
                    0.0,
                    screenConstraints.maxHeight -
                        viewPadding.bottom -
                        screenProgramFrame.bottom,
                  );
                  final controlsHaveLeftRail =
                      leftProgramMatte >= reservedLeftBand - 0.5;
                  final menuPhysicalLeft = controlsHaveLeftRail
                      ? viewPadding.left + (leftProgramMatte - 40) / 2
                      : viewPadding.left + 8.0;
                  final meterPhysicalLeft = controlsHaveLeftRail
                      ? viewPadding.left + (leftProgramMatte - 32) / 2
                      : viewPadding.left + 8.0;
                  final menuPhysicalTop = viewPadding.top + 8.0;
                  final meterPhysicalBottom = bottomProgramMatte >= 188
                      ? viewPadding.bottom + (bottomProgramMatte - 148) / 2
                      : viewPadding.bottom + 8.0;

                  return Stack(
                    clipBehavior: Clip.none,
                    children: [
                      if (!_state.studioMode)
                        Positioned.fill(
                          child: CustomPaint(
                            key: const ValueKey(
                              'production-console-color-matte',
                            ),
                            painter: ProductionConsoleMattePainter(
                              programFrame: screenProgramFrame,
                              color: _tc.matteBlack,
                            ),
                          ),
                        ),
                      Padding(
                        padding: EdgeInsets.only(
                          left: viewPadding.left,
                          top: viewPadding.top,
                          right: viewPadding.right,
                          bottom: viewPadding.bottom,
                        ),
                        child: LayoutBuilder(
                          builder: (context, constraints) {
                            final compact = constraints.maxWidth < 760;
                            final portrait =
                                constraints.maxHeight > constraints.maxWidth;
                            final productionMenuLeft =
                                menuPhysicalLeft - viewPadding.left;
                            final productionMeterLeft =
                                meterPhysicalLeft - viewPadding.left;
                            final productionMenuTop =
                                menuPhysicalTop - viewPadding.top;
                            final productionMeterBottom =
                                meterPhysicalBottom - viewPadding.bottom;
                            final programLocalRect = screenProgramFrame
                                .translate(-viewPadding.left, -viewPadding.top);
                            final panelsRaisedActive =
                                _leftPanelOpen &&
                                _productionTab == TcProductionPanel.tabPanels &&
                                _panelsRaised;
                            final drawerTop = panelsRaisedActive
                                ? (portrait ? 50.0 : 8.0)
                                : (compact ? 52.0 : 58.0);
                            final drawerBottom = panelsRaisedActive
                                ? (portrait ? 10.0 : 8.0)
                                : (compact ? (portrait ? 78.0 : 14.0) : 18.0);
                            final drawerLeft = (panelsRaisedActive && !portrait)
                                ? 56.0
                                : (compact ? 8.0 : 14.0);
                            final panelWidth = (panelsRaisedActive && !portrait)
                                ? (constraints.maxWidth * 0.56)
                                      .clamp(
                                        320.0,
                                        math.max(
                                          320.0,
                                          constraints.maxWidth - 122,
                                        ),
                                      )
                                      .toDouble()
                                : (constraints.maxWidth *
                                          (compact ? 0.86 : 0.40))
                                      .clamp(300.0, 460.0)
                                      .toDouble();

                            return Stack(
                              clipBehavior: Clip.none,
                              children: [
                                // 1. PROGRAM OR STUDIO MODE CANVAS
                                if (_state.studioMode)
                                  Positioned.fill(
                                    child: ObsStudioWorkspace(
                                      state: _state,
                                      audioLevels: _audioLevels,
                                      operatorDockEnabled: _operatorDockEnabled,
                                      previewVisual: _buildPreviewVisual(
                                        textureId:
                                            _studioPreviewTextureId ??
                                            _previewTextureId,
                                        remoteNotifier: _pcPreviewShot,
                                      ),
                                      programVisual: _buildPreviewVisual(
                                        textureId: _previewTextureId,
                                        remoteNotifier: _pcProgramShot,
                                      ),
                                      previewEditor: _buildCanvasOverlay(),
                                      selectedSourceId: _selectedSourceId,
                                      onSelectSource: (id) => setState(
                                        () => _selectedSourceId = id,
                                      ),
                                      selectedTransformBar: selectedBar,
                                      onTake: _performTake,
                                      onCut: _performCut,
                                      onOpenTransitions: _openTransitionsSheet,
                                      onToggleAllMute: _toggleAllAudioMute,
                                      onOpenMixer: () => _openProductionTab(
                                        TcProductionPanel.tabAudio,
                                      ),
                                      onSceneTap: (name) async {
                                        await _bridge.executeAction({
                                          'action': 'switch_scene',
                                          'scene': name,
                                        });
                                        await _refreshState();
                                      },
                                      onOperate: _openDirectorDeck,
                                      onAddScene: _promptCreateScene,
                                    ),
                                  )
                                else
                                  Positioned.fromRect(
                                    key: const ValueKey(
                                      'program-fullscreen-canvas',
                                    ),
                                    rect: programLocalRect,
                                    child: Container(
                                      decoration: BoxDecoration(
                                        color: Colors.black,
                                        border: _state.streaming
                                            ? Border.all(
                                                color: _tc.liveRed,
                                                width: 1.8,
                                              )
                                            : null,
                                      ),
                                      child: Stack(
                                        fit: StackFit.expand,
                                        children: [
                                          _buildPreviewVisual(
                                            textureId: _previewTextureId,
                                            remoteNotifier: _pcProgramShot,
                                          ),
                                          RepaintBoundary(
                                            child: _buildCanvasOverlay(),
                                          ),
                                        ],
                                      ),
                                    ),
                                  ),

                                // 2. FLOATING BROADCAST STATUS PILL + CAMERA ZOOM INDICATOR (TOP CENTER)
                                ValueListenableBuilder<ObsStudioState>(
                                  valueListenable: _statusBarState,
                                  builder: (_, st, _) => ValueListenableBuilder<
                                    double?
                                  >(
                                    valueListenable: _livePinchZoom,
                                    builder: (_, pinchZoom, _) {
                                      final showCameraControls =
                                          !_state.studioMode && !st.studioMode;
                                      final activeCam = showCameraControls
                                          ? _activeCameraSource
                                          : null;
                                      final shownZoom = showCameraControls
                                          ? (pinchZoom ?? activeCam?.cameraZoom)
                                          : null;
                                      return TcStreamStatusOverlay(
                                        state: st,
                                        extraActiveStreams: _extraActiveStreams,
                                        cameraZoom: shownZoom,
                                        zoomAdjusting:
                                            showCameraControls &&
                                            pinchZoom != null,
                                        onTapZoom: activeCam != null
                                            ? _cycleActiveCameraZoom
                                            : null,
                                        activeCamera: activeCam,
                                        cameraProBarOpen:
                                            showCameraControls &&
                                            _cameraProBarOpen,
                                        onToggleCameraProBar: activeCam != null
                                            ? () => setState(
                                                () => _cameraProBarOpen =
                                                    !_cameraProBarOpen,
                                              )
                                            : null,
                                        onCameraQuickControl: (patch) =>
                                            unawaited(
                                              _applyCameraQuickControl(patch),
                                            ),
                                        onResetAutoFocus: () => unawaited(
                                          _bridge.focusCamera(-1, -1),
                                        ),
                                        onTapStats: () =>
                                            _withDockSuspended(() async {
                                              await showStatsSheet(
                                                context: context,
                                                palette: _p,
                                                stateProvider: () => _state,
                                                bridge: _bridge,
                                                onSnack: _showSnack,
                                              );
                                            }),
                                      );
                                    },
                                  ),
                                ),

                                // 3. COMPACT STATUS-BAR CHIPS (SCREEN AUTH, SILENT AUDIO & PREVENTIVE NETWORK HEALTH)
                                if ((!const [
                                      'stopped',
                                      'active',
                                    ].contains(_state.screenCaptureStatus) &&
                                        !_screenAuthDismissed) ||
                                    (_state.playbackSilenced &&
                                        !_playbackSilenceDismissed) ||
                                    (_state.streaming &&
                                        !_state.reconnecting &&
                                        (_state.streamHealth >= 1 ||
                                            _state.streamCongestion >= 0.45) &&
                                        !_netAlertDismissed))
                                  Positioned(
                                    left: portrait ? 10 : 62,
                                    top: portrait
                                        ? productionMenuTop + 44
                                        : 6,
                                    child: Wrap(
                                      spacing: 6,
                                      runSpacing: 4,
                                      children: [
                                        if (!const [
                                              'stopped',
                                              'active',
                                            ].contains(
                                              _state.screenCaptureStatus,
                                            ) &&
                                            !_screenAuthDismissed)
                                          _buildScreenCaptureChip(),
                                        if (_state.playbackSilenced &&
                                            !_playbackSilenceDismissed)
                                          _buildPlaybackSilencedChip(),
                                        if (_state.streaming &&
                                            !_state.reconnecting &&
                                            (_state.streamHealth >= 1 ||
                                                _state.streamCongestion >=
                                                    0.45) &&
                                            !_netAlertDismissed)
                                          _buildNetworkHealthChip(),
                                      ],
                                    ),
                                  ),

                                // 3B. STREAM ERROR / RECONNECTING BANNER
                                if (_activeStreamError.isNotEmpty ||
                                    _state.reconnecting)
                                  Positioned(
                                    left: portrait ? 12 : 60,
                                    right: portrait ? 12 : 60,
                                    top: portrait
                                        ? productionMenuTop +
                                              (!_state.studioMode &&
                                                      _activeCameraSource !=
                                                          null
                                                  ? 74
                                                  : 50)
                                        : (!_state.studioMode &&
                                                  _activeCameraSource != null
                                              ? 66
                                              : 40),
                                    child: Center(
                                      child: _buildStreamAlertBanner(),
                                    ),
                                  ),

                                // 4. FLOATING MENU BUTTON (TOP LEFT)
                                Positioned(
                                  left: productionMenuLeft,
                                  top: productionMenuTop,
                                  child: TcFloatingCircleButton(
                                    key: const ValueKey(
                                      'production-menu-button',
                                    ),
                                    tooltip: _leftPanelOpen
                                        ? tr('Cerrar Producción')
                                        : tr(
                                            'Abrir Producción (Escenas, Fuentes, Paneles)',
                                          ),
                                    icon: _leftPanelOpen
                                        ? Icons.close_rounded
                                        : Icons.menu_rounded,
                                    active: _leftPanelOpen,
                                    onPressed: _toggleProductionDrawer,
                                  ),
                                ),

                                // 5. FLOATING STEREO VU METER
                                if (!_state.studioMode)
                                  Positioned(
                                    left: portrait ? 0 : productionMeterLeft,
                                    right: portrait ? 0 : null,
                                    bottom: portrait
                                        ? (_operatorDockEnabled ? 114 : 78)
                                        : productionMeterBottom,
                                    child: Align(
                                      alignment: portrait
                                          ? Alignment.center
                                          : Alignment.bottomLeft,
                                      child: ValueListenableBuilder<
                                        Map<String, ObsAudioLevel>
                                      >(
                                        valueListenable: _audioLevels,
                                        builder: (_, levels, _) {
                                          final summary = obsMasterAudioSummary(
                                            _state.audio,
                                            levels,
                                          );
                                          return TcAudioLevelIndicator(
                                            level: math.max(
                                              summary.left,
                                              summary.right,
                                            ),
                                            levelL: summary.left,
                                            levelR: summary.right,
                                            isClipping: summary.clipping,
                                            isLiveOrRecording:
                                                _state.streaming ||
                                                _state.recording,
                                            hasInput: summary.hasInput,
                                            muted: summary.allMuted,
                                            vertical: !portrait,
                                            onTapMute: _toggleAllAudioMute,
                                            onTapMixer: () => _openProductionTab(
                                              TcProductionPanel.tabAudio,
                                            ),
                                          );
                                        },
                                      ),
                                    ),
                                  ),

                                // 6. SELECTED SOURCE TRANSFORM TOOLBAR (PROGRAM MODE)
                                if (!_state.studioMode &&
                                    selectedBar != null &&
                                    !_leftPanelOpen)
                                  Positioned(
                                    left: portrait ? 10 : 62,
                                    right: portrait ? 10 : 64,
                                    bottom: portrait
                                        ? (_operatorDockEnabled ? 118 : 80)
                                        : (_operatorDockEnabled ? 46 : 10),
                                    child: Center(
                                      child: ConstrainedBox(
                                        constraints: const BoxConstraints(
                                          maxWidth: 520,
                                        ),
                                        child: selectedBar,
                                      ),
                                    ),
                                  ),

                                // 7. BOTTOM QUICK SCENE STRIP ("DOCK DE OPERAR")
                                if (!_state.studioMode && _operatorDockEnabled)
                                  Positioned(
                                    left: portrait ? 8 : 58,
                                    right: portrait ? 8 : 60,
                                    bottom: portrait ? 78 : 8,
                                    child: Center(
                                      child: ConstrainedBox(
                                        constraints: const BoxConstraints(
                                          maxWidth: 460,
                                        ),
                                        child: ObsQuickSceneStrip(
                                          state: _state,
                                          onScene: (name) async {
                                            await _bridge.executeAction({
                                              'action': 'switch_scene',
                                              'scene': name,
                                            });
                                            await _refreshState();
                                          },
                                          onOperate: _openDirectorDeck,
                                          onAddScene: _state.connected
                                              ? _promptCreateScene
                                              : null,
                                        ),
                                      ),
                                    ),
                                  ),

                                // 8. CONTROL RAIL (BOTTOM IN PORTRAIT / RIGHT IN LANDSCAPE)
                                if (portrait)
                                  Positioned(
                                    left: 0,
                                    right: 0,
                                    bottom: 14,
                                    child: Center(
                                      child: ConstrainedBox(
                                        constraints: BoxConstraints(
                                          maxWidth:
                                              constraints.maxWidth - 16,
                                        ),
                                        child: _buildControlRail(
                                          horizontal: true,
                                        ),
                                      ),
                                    ),
                                  )
                                else
                                  Positioned(
                                    right: compact ? 6 : 10,
                                    top: 0,
                                    bottom: 0,
                                    child: Center(
                                      child: ConstrainedBox(
                                        constraints: BoxConstraints(
                                          maxHeight:
                                              constraints.maxHeight - 20,
                                        ),
                                        child: _buildControlRail(
                                          horizontal: false,
                                        ),
                                      ),
                                    ),
                                  ),

                                // 9. LEFT TABBED "PRODUCCIÓN" DRAWER (WITH PANELES PERSONALIZADOS!)
                                if (_leftPanelOpen)
                                  Positioned(
                                    key: const ValueKey(
                                      'left-production-tab-panel',
                                    ),
                                    left: drawerLeft,
                                    top: drawerTop,
                                    bottom: drawerBottom,
                                    width: math.min(
                                      panelWidth,
                                      constraints.maxWidth - drawerLeft - 8,
                                    ),
                                    child: TcProductionPanel(
                                      initialTab: _productionTab,
                                      state: _state,
                                      bridge: _bridge,
                                      obsPalette: _p,
                                      audioLevels: _audioLevels,
                                      draggingVolumes: _draggingVolumes,
                                      selectedSourceId: _selectedSourceId,
                                      browserDocksPanel:
                                          _buildBrowserDocksView(),
                                      panelsRaised: _panelsRaised,
                                      onTogglePanelsRaised: () =>
                                          _setPanelsRaised(!_panelsRaised),
                                      verticalRevision: _verticalRevision,
                                      activeVtuberGesture: _activeVtuberGesture,
                                      vtuberExpressions: _vtuberExpr,
                                      onTabChanged: (idx) {
                                        if (_productionTab != idx) {
                                          final compactH =
                                              MediaQuery.sizeOf(
                                                context,
                                              ).height <
                                              480;
                                          setState(() {
                                            _productionTab = idx;
                                            if (idx ==
                                                    TcProductionPanel
                                                        .tabPanels &&
                                                compactH) {
                                              _panelsRaised = true;
                                            } else if (idx !=
                                                TcProductionPanel.tabPanels) {
                                              _panelsRaised = false;
                                            }
                                          });
                                        }
                                        _scheduleBrowserDockSync();
                                      },
                                      onClose: _toggleProductionDrawer,
                                      onSelectScene: (name) async {
                                        await _bridge.executeAction({
                                          'action': 'switch_scene',
                                          'scene': name,
                                        });
                                        await _refreshState();
                                      },
                                      onCreateScene: _promptCreateScene,
                                      onRenameScene: _promptRenameScene,
                                      onDeleteScene: _confirmDeleteScene,
                                      onConfigureSceneTransition:
                                          _openSceneTransitionDialog,
                                      onOpenMultiview: _openMultiview,
                                      onOpenCollections: () =>
                                          _withDockSuspended(() async {
                                            await showCollectionsSheet(
                                              context: context,
                                              bridge: _bridge,
                                              palette: _p,
                                              onSwitched: _refreshState,
                                              onSnack: _showSnack,
                                            );
                                          }),
                                      onSelectSource: (id) => setState(
                                        () => _selectedSourceId = id,
                                      ),
                                      onAddSource: _openAddSource,
                                      onCreateGroup: _openCreateGroupDialog,
                                      onToggleGroupCollapsed: (grp) async {
                                        await _bridge.sceneSourceAction({
                                          'action': 'toggle_group_collapsed',
                                          'id': grp.id,
                                          'collapsed': !grp.groupCollapsed,
                                        });
                                        await _refreshState();
                                      },
                                      onUngroupSource: (grp) async {
                                        final res = await _bridge
                                            .sceneSourceAction({
                                              'action': 'ungroup_source',
                                              'id': grp.id,
                                            });
                                        if (res['ok'] == true) {
                                          await _refreshState();
                                          _showSnack(
                                            tr('Grupo "{name}" desagrupado', {
                                              'name': grp.name,
                                            }),
                                          );
                                        }
                                      },
                                      onGroupSingleSource: (src) =>
                                          _openCreateGroupDialog(
                                            initialSource: src,
                                          ),
                                      onAddSourceToGroup:
                                          _openAddSourceToGroupDialog,
                                      onMoveSourceToGroup:
                                          _openMoveSourceToGroupDialog,
                                      onRemoveFromGroup: (src) async {
                                        final res = await _bridge
                                            .sceneSourceAction({
                                              'action': 'remove_from_group',
                                              'id': src.id,
                                              'groupId': src.parentGroupId,
                                            });
                                        if (res['ok'] == true) {
                                          await _refreshState();
                                          _showSnack(
                                            tr('"{name}" sacada del grupo', {
                                              'name': src.name,
                                            }),
                                          );
                                        }
                                      },
                                      onRenameSource: _openRenameSourceDialog,
                                      onToggleSourceVisible: (src) async {
                                        await _bridge.executeAction({
                                          'action': 'set_source_visible',
                                          'id': src.id,
                                          if (src.parentGroupId > 0)
                                            'groupId': src.parentGroupId,
                                          'visible': !src.visible,
                                        });
                                        await _refreshState();
                                      },
                                      onToggleSourceLock: (src) async {
                                        await _bridge.sceneSourceAction({
                                          'action': 'set_source_locked',
                                          'id': src.id,
                                          if (src.parentGroupId > 0)
                                            'groupId': src.parentGroupId,
                                          'locked': !src.locked,
                                        });
                                        await _refreshState();
                                      },
                                      onOpenSourceProperties: (src) =>
                                          _withDockSuspended(() async {
                                            await showDynamicPropertiesSheet(
                                              context: context,
                                              bridge: _bridge,
                                              palette: _p,
                                              sourceName: src.name,
                                            );
                                            await _refreshState();
                                          }),
                                      onOpenSourceFilters: (src) =>
                                          _withDockSuspended(() async {
                                            await showSourceFiltersSheet(
                                              context: context,
                                              bridge: _bridge,
                                              palette: _p,
                                              sourceName: src.name,
                                            );
                                            await _refreshState();
                                          }),
                                      onOpenSourceTransform:
                                          _openSourceTransformEditor,
                                      onMoveSourceOrder: (src, dir) async {
                                        await _bridge.sceneSourceAction({
                                          'action': 'move_source_order',
                                          'id': src.id,
                                          if (src.parentGroupId > 0)
                                            'groupId': src.parentGroupId,
                                          'direction': dir,
                                        });
                                        await _refreshState();
                                      },
                                      onFitSource: (src) async {
                                        await _bridge.sceneSourceAction({
                                          'action': 'fit_source',
                                          'id': src.id,
                                          if (src.parentGroupId > 0)
                                            'groupId': src.parentGroupId,
                                        });
                                        await _refreshState();
                                      },
                                      onRemoveSource: (src) async {
                                        await _bridge.sceneSourceAction({
                                          'action': 'remove_source',
                                          'id': src.id,
                                          if (src.parentGroupId > 0)
                                            'groupId': src.parentGroupId,
                                        });
                                        await _refreshState();
                                      },
                                      onVolumeChanged: (name, v) {
                                        _draggingVolumes[name] = v;
                                        _pendingVolumes[name] = v;
                                        unawaited(_drainPendingVolumes());
                                      },
                                      onVolumeChangeEnd: (name, v) async {
                                        _pendingVolumes.remove(name);
                                        _draggingVolumes.remove(name);
                                        await _bridge.executeAction({
                                          'action': 'set_volume',
                                          'source': name,
                                          'volume': v,
                                        });
                                        await _refreshState();
                                      },
                                      onToggleMute: (name, muted) async {
                                        await _bridge.executeAction({
                                          'action': 'set_mute',
                                          'source': name,
                                          'muted': muted,
                                        });
                                        await _refreshState();
                                      },
                                      onToggleVocalPro: (name, enabled) async {
                                        await _bridge.executeAction({
                                          'action': 'toggle_vocal_pro',
                                          'source': name,
                                          'enabled': enabled,
                                        });
                                        await _refreshState();
                                        _showSnack(
                                          enabled
                                              ? tr(
                                                  'Voz Pro activada en {name} (HPF + puerta + compresor)',
                                                  {'name': name},
                                                )
                                              : tr(
                                                  'Voz Pro desactivada en {name}',
                                                  {'name': name},
                                                ),
                                        );
                                      },
                                      onToggleDucking: _toggleAudioDucking,
                                      onConfigureDucking:
                                          _openAudioDuckingDialog,
                                      onOpenAdvancedAudio: (ch) =>
                                          _withDockSuspended(() async {
                                            await showAdvancedAudioSheet(
                                              context: context,
                                              bridge: _bridge,
                                              palette: _p,
                                              channel: ch,
                                              onUpdated: _refreshState,
                                            );
                                          }),
                                      onOpenAudioFilters: (ch) =>
                                          _withDockSuspended(() async {
                                            await showSourceFiltersSheet(
                                              context: context,
                                              bridge: _bridge,
                                              palette: _p,
                                              sourceName: ch.name,
                                              audioOnly: true,
                                            );
                                          }),
                                      onOpenVerticalEditor: _openVerticalEditor,
                                      onToggleBug: (slot) async {
                                        final res = await _bridge.executeAction(
                                          {
                                            'action': 'toggle_bug',
                                            'index': slot.index,
                                          },
                                        );
                                        await _refreshState();
                                        if (!res.ok && res.error.isNotEmpty) {
                                          _showSnack(
                                            trDynamic(res.error),
                                            isError: true,
                                          );
                                        }
                                      },
                                      onConfigureBug: _openBugConfigSheet,
                                      onOpenTransitions: _openTransitionsSheet,
                                      onTriggerVtuberGesture: (id) async {
                                        setState(
                                          () => _activeVtuberGesture = id,
                                        );
                                        await _bridge.triggerVtuberGesture(
                                          id,
                                          durationMs: 4500,
                                        );
                                      },
                                      onSetVtuberExpression: (k, v) async {
                                        setState(() => _vtuberExpr[k] = v);
                                        await _bridge.setVtuberExpression(k, v);
                                      },
                                      onResetVtuber: () async {
                                        setState(() {
                                          _activeVtuberGesture = '';
                                          for (final k in _vtuberExpr.keys) {
                                            _vtuberExpr[k] = false;
                                          }
                                        });
                                        await _bridge.triggerVtuberGesture(
                                          'reset',
                                          durationMs: 500,
                                        );
                                      },
                                      onSetVtuberFraming: (framing) async {
                                        await _bridge.setVtuberFraming(framing);
                                        _showSnack(
                                          tr('Encuadre VTuber aplicado'),
                                        );
                                      },
                                      onPickCubismCore: _bridge.pickCubismCore,
                                      onOpenPerformance: _openMobilePerformance,
                                      onOpenWebRemoteQr:
                                          _bridge.openWebRemoteQr,
                                    ),
                                  ),
                              ],
                            );
                          },
                        ),
                      ),
                    ],
                  );
                },
              ),

            // 9B. LIVE GPU MULTIVIEW GRID OVERLAY
            if (_multiviewOpen)
              Positioned.fill(
                child: MultiviewLiveOverlay(
                  bridge: _bridge,
                  state: _state,
                  extraActiveStreams: _extraActiveStreams,
                  onSelectScene: _switchSceneQuick,
                  onCutScene: (scene) async {
                    await _bridge.executeAction({
                      'action': 'set_program_scene',
                      'scene': scene,
                      'forceCut': true,
                    });
                    await _refreshState();
                  },
                  onTake: _performTake,
                  onToggleStudioMode: () async {
                    await _bridge.executeAction({'action': 'toggle_studio'});
                    await _refreshState();
                  },
                  onClose: _closeMultiview,
                ),
              ),

            // 10. FULLSCREEN GENERAL SETTINGS (TC STUDIO STYLE + QT SWITCH!)
            if (_settingsScreenOpen)
              Positioned.fill(
                child: TcGeneralSettingsScreen(
                  bridge: _bridge,
                  initialSettings: _loadedSettings ?? ObsDirectSettings(),
                  initialUiMode: _defaultUiMode,
                  state: _state,
                  hasDesktopFallback: _hasDesktopFallback,
                  operatorDockEnabled: _operatorDockEnabled,
                  oneHandEnabled: _oneHand,
                  previewMaxEdge: _previewMaxEdge,
                  hotkeysEnabled: _hotkeysEnabled,
                  onClose: _closeGeneralSettings,
                  onSettingsSaved: _refreshState,
                  onUiModeChanged: (m) => setState(() => _defaultUiMode = m),
                  onOperatorDockChanged: (enabled) {
                    setState(() => _operatorDockEnabled = enabled);
                    unawaited(_bridge.uiPrefs(operatorDock: enabled));
                  },
                  onOneHandChanged: (enabled) async {
                    final next = await _bridge.oneHand(enabled);
                    if (mounted) setState(() => _oneHand = next);
                  },
                  onPreviewMaxEdgeChanged: _setPreviewMaxEdge,
                  onHotkeysEnabledChanged: (enabled) {
                    setState(() => _hotkeysEnabled = enabled);
                    unawaited(_bridge.uiPrefs(hotkeysEnabled: enabled));
                  },
                  onSwitchToQt: _confirmAndSwitchToDesktop,
                  onOpenMultistream: _handleLiveButtonTap,
                  onOpenSafeLock: _enterSafeLock,
                  onOpenPcRemote: _openPcRemoteStudio,
                  onOpenPerformance: _openMobilePerformance,
                  onOpenStats: () => _withDockSuspended(() async {
                    await showStatsSheet(
                      context: context,
                      palette: _p,
                      stateProvider: () => _state,
                      bridge: _bridge,
                      onSnack: _showSnack,
                    );
                  }),
                  onSnack: _showSnack,
                ),
              ),

            // 11. SAFE LIVE LOCK OLED OVERLAY
            if (_safeLockActive)
              Positioned.fill(
                child: _SafeLiveLockOverlay(
                  stateListenable: _statusBarState,
                  extraLiveCount: _extraActiveStreams,
                  pausePreview: _safeLockPausePreview,
                  dimScreen: _safeLockDimScreen,
                  onPausePreviewChanged: (v) =>
                      _updateSafeLockOptions(pausePreview: v),
                  onDimScreenChanged: (v) =>
                      _updateSafeLockOptions(dimScreen: v),
                  onUnlock: _exitSafeLock,
                ),
              ),
          ],
        ),
      ),
    );
  }

  Future<void> _drainPendingVolumes() async {
    if (_sendingVolumes) return;
    _sendingVolumes = true;
    try {
      while (_pendingVolumes.isNotEmpty && mounted) {
        final now = _pollClock.elapsedMilliseconds;
        final waitMs = 40 - (now - _lastVolumeSentMs);
        if (waitMs > 0) {
          await Future<void>.delayed(Duration(milliseconds: waitMs));
        }
        if (_pendingVolumes.isEmpty || !mounted) break;
        final batch = Map<String, double>.from(_pendingVolumes);
        _pendingVolumes.clear();
        _lastVolumeSentMs = _pollClock.elapsedMilliseconds;
        for (final entry in batch.entries) {
          await _bridge.executeAction({
            'action': 'set_volume',
            'source': entry.key,
            'volume': entry.value,
          });
        }
      }
    } finally {
      _sendingVolumes = false;
    }
  }
}

/// Full-screen OLED Safe Live Lock overlay for long events.
class _SafeLiveLockOverlay extends StatefulWidget {
  final ValueListenable<ObsStudioState> stateListenable;
  final int extraLiveCount;
  final bool pausePreview;
  final bool dimScreen;
  final ValueChanged<bool> onPausePreviewChanged;
  final ValueChanged<bool> onDimScreenChanged;
  final VoidCallback onUnlock;

  const _SafeLiveLockOverlay({
    required this.stateListenable,
    required this.extraLiveCount,
    required this.pausePreview,
    required this.dimScreen,
    required this.onPausePreviewChanged,
    required this.onDimScreenChanged,
    required this.onUnlock,
  });

  @override
  State<_SafeLiveLockOverlay> createState() => _SafeLiveLockOverlayState();
}

class _SafeLiveLockOverlayState extends State<_SafeLiveLockOverlay> {
  static const _driftOffsets = <Offset>[
    Offset(0, 0),
    Offset(6, -4),
    Offset(-6, 4),
    Offset(4, 6),
    Offset(-4, -6),
    Offset(8, 2),
    Offset(-8, -2),
    Offset(0, 5),
  ];

  Timer? _clockTimer;
  Timer? _holdTimer;
  String _clockText = '';
  bool _blackout = false;
  int _elapsedMins = 0;
  bool _holding = false;
  double _holdProgress = 0.0;

  @override
  void initState() {
    super.initState();
    _clockText = _formatNow();
    _startClock();
  }

  void _startClock() {
    _clockTimer?.cancel();
    _clockTimer = Timer.periodic(const Duration(seconds: 30), (_) {
      if (!mounted) return;
      final next = _formatNow();
      setState(() {
        _clockText = next;
        _elapsedMins++;
      });
    });
  }

  @override
  void dispose() {
    _clockTimer?.cancel();
    _holdTimer?.cancel();
    super.dispose();
  }

  static String _formatNow() {
    final now = DateTime.now();
    String p2(int v) => v < 10 ? '0$v' : '$v';
    return '${p2(now.hour)}:${p2(now.minute)}';
  }

  void _startHold() {
    _holdTimer?.cancel();
    setState(() {
      _holding = true;
      _holdProgress = 0.0;
    });
    const totalSteps = 60;
    int step = 0;
    _holdTimer = Timer.periodic(const Duration(milliseconds: 20), (t) {
      step++;
      if (!mounted || !_holding) {
        t.cancel();
        return;
      }
      if (step >= totalSteps) {
        t.cancel();
        setState(() {
          _holding = false;
          _holdProgress = 1.0;
        });
        widget.onUnlock();
      } else {
        setState(() => _holdProgress = step / totalSteps);
      }
    });
  }

  void _cancelHold() {
    _holdTimer?.cancel();
    if (_holding || _holdProgress > 0.0) {
      setState(() {
        _holding = false;
        _holdProgress = 0.0;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    if (_blackout) {
      return Semantics(
        label: tr('Toca para mostrar los controles de bloqueo'),
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: () {
            setState(() => _blackout = false);
            _startClock();
          },
          child: const ColoredBox(color: Colors.black, child: SizedBox.expand()),
        ),
      );
    }
    return ValueListenableBuilder<ObsStudioState>(
      valueListenable: widget.stateListenable,
      builder: (context, st, _) => _buildVisibleOverlay(context, st),
    );
  }

  Widget _buildVisibleOverlay(BuildContext context, ObsStudioState st) {
    final totalLive = (st.streaming ? 1 : 0) + widget.extraLiveCount;
    final anyLive = totalLive > 0;
    final rec = st.recording;

    final String badgeText;
    final Color badgeColor;
    if (anyLive && rec) {
      badgeText = totalLive > 1
          ? tr('● EN VIVO ×{count}  ·  ● GRABANDO  ·  PANTALLA BLOQUEADA', {
              'count': totalLive,
            })
          : tr('● EN VIVO  ·  ● GRABANDO  ·  PANTALLA BLOQUEADA');
      badgeColor = const Color(0xFFF87171);
    } else if (anyLive) {
      badgeText = totalLive > 1
          ? tr('● EN VIVO ×{count}  ·  PANTALLA BLOQUEADA', {
              'count': totalLive,
            })
          : tr('● EN VIVO  ·  PANTALLA BLOQUEADA');
      badgeColor = const Color(0xFFF87171);
    } else if (rec) {
      badgeText = tr('● GRABANDO  ·  PANTALLA BLOQUEADA');
      badgeColor = const Color(0xFFFBBF24);
    } else {
      badgeText = tr('MODO DIRECTO SEGURO  ·  TOQUES BLOQUEADOS');
      badgeColor = const Color(0xFF60A5FA);
    }

    final dim = widget.dimScreen;
    final textAlpha = dim ? 0.78 : 1.0;
    final drift = _driftOffsets[_elapsedMins % _driftOffsets.length];

    final healthParts = <String>[if (st.appVersion.isNotEmpty) st.appVersion];
    if (st.battery >= 0) {
      healthParts.add(
        tr('Batería: {level}%{charging}', {
          'level': st.battery,
          'charging': st.charging ? '+' : '',
        }),
      );
    }
    if (st.tempC > 0) {
      healthParts.add(
        tr('Temp: {temp} °C', {'temp': st.tempC.toStringAsFixed(1)}),
      );
    }
    if (st.fps > 0) {
      healthParts.add('${st.fps.round()} FPS');
    }
    if (st.streaming && st.streamBitrateKbps > 0) {
      healthParts.add('${st.streamBitrateKbps.round()} kbps');
    }

    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: () {},
      child: Material(
        color: dim ? Colors.black : const Color(0xFF020617),
        child: SafeArea(
          child: Center(
            child: SingleChildScrollView(
              padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 20),
              child: Transform.translate(
                offset: drift,
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 460),
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 14,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: badgeColor.withValues(alpha: 0.16),
                          borderRadius: BorderRadius.circular(999),
                          border: Border.all(
                            color: badgeColor.withValues(alpha: 0.7),
                          ),
                        ),
                        child: Text(
                          badgeText,
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            color: badgeColor.withValues(alpha: textAlpha),
                            fontWeight: FontWeight.w700,
                            fontSize: 12,
                          ),
                        ),
                      ),
                      const SizedBox(height: 14),
                      Text(
                        _clockText,
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          color: const Color(
                            0xFFF8FAFC,
                          ).withValues(alpha: textAlpha),
                          fontSize: 44,
                          fontWeight: FontWeight.w700,
                          fontFeatures: const [FontFeature.tabularFigures()],
                        ),
                      ),
                      if (st.streaming || st.recording) ...[
                        const SizedBox(height: 10),
                        Wrap(
                          spacing: 10,
                          runSpacing: 6,
                          alignment: WrapAlignment.center,
                          children: [
                            if (st.streaming)
                              _lockTimerChip(
                                tr('EN VIVO {duration}', {
                                  'duration': formatDurationHms(st.streamSec),
                                }),
                                const Color(0xFFF87171),
                                textAlpha,
                              ),
                            if (st.recording)
                              _lockTimerChip(
                                tr('REC {duration}', {
                                  'duration': formatDurationHms(st.recSec),
                                }),
                                const Color(0xFFFBBF24),
                                textAlpha,
                              ),
                          ],
                        ),
                      ],
                      if (st.activeScene.isNotEmpty) ...[
                        const SizedBox(height: 12),
                        Text(
                          tr('Escena activa: {scene}', {
                            'scene': st.activeScene,
                          }),
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            color: const Color(
                              0xFF94A3B8,
                            ).withValues(alpha: textAlpha),
                            fontSize: 15,
                            fontWeight: FontWeight.w500,
                          ),
                        ),
                      ],
                      if (healthParts.isNotEmpty) ...[
                        const SizedBox(height: 8),
                        Text(
                          healthParts.join('  ·  '),
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            color: const Color(
                              0xFFCBD5E1,
                            ).withValues(alpha: textAlpha),
                            fontSize: 13,
                          ),
                        ),
                      ],
                      const SizedBox(height: 18),
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: const Color(
                            0xFF0F172A,
                          ).withValues(alpha: dim ? 0.55 : 0.85),
                          borderRadius: BorderRadius.circular(14),
                          border: Border.all(
                            color: const Color(
                              0xFF334155,
                            ).withValues(alpha: 0.6),
                          ),
                        ),
                        child: Column(
                          children: [
                            CheckboxListTile(
                              dense: true,
                              contentPadding: const EdgeInsets.symmetric(
                                horizontal: 4,
                              ),
                              controlAffinity: ListTileControlAffinity.leading,
                              value: widget.pausePreview,
                              onChanged: (v) =>
                                  widget.onPausePreviewChanged(v ?? true),
                              title: Text(
                                tr('Pausar vista previa principal'),
                                style: TextStyle(
                                  color: const Color(
                                    0xFFE2E8F0,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 13,
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                              subtitle: Text(
                                tr(
                                  'Ahorra GPU, batería y calor (emisión y grabación siguen activas)',
                                ),
                                style: TextStyle(
                                  color: const Color(
                                    0xFF94A3B8,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 11,
                                ),
                              ),
                            ),
                            TextButton.icon(
                              onPressed: () {
                                if (!widget.dimScreen) {
                                  widget.onDimScreenChanged(true);
                                }
                                if (!widget.pausePreview) {
                                  widget.onPausePreviewChanged(true);
                                }
                                _clockTimer?.cancel();
                                setState(() => _blackout = true);
                              },
                              icon: const Icon(Icons.brightness_1),
                              label: Text(
                                tr('Pantalla negra · toca para volver'),
                              ),
                            ),
                            CheckboxListTile(
                              dense: true,
                              contentPadding: const EdgeInsets.symmetric(
                                horizontal: 4,
                              ),
                              controlAffinity: ListTileControlAffinity.leading,
                              value: widget.dimScreen,
                              onChanged: (v) =>
                                  widget.onDimScreenChanged(v ?? true),
                              title: Text(
                                tr('Atenuar brillo al mínimo (OLED negro)'),
                                style: TextStyle(
                                  color: const Color(
                                    0xFFE2E8F0,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 13,
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                              subtitle: Text(
                                tr(
                                  'Ideal para eventos largos en trípode o bolsillo',
                                ),
                                style: TextStyle(
                                  color: const Color(
                                    0xFF94A3B8,
                                  ).withValues(alpha: textAlpha),
                                  fontSize: 11,
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(height: 20),
                      Listener(
                        onPointerDown: (_) => _startHold(),
                        onPointerUp: (_) => _cancelHold(),
                        onPointerCancel: (_) => _cancelHold(),
                        child: ClipRRect(
                          borderRadius: BorderRadius.circular(28),
                          child: Container(
                            width: double.infinity,
                            height: 56,
                            decoration: BoxDecoration(
                              color: const Color(
                                0xFF1E293B,
                              ).withValues(alpha: 0.9),
                              borderRadius: BorderRadius.circular(28),
                              border: Border.all(
                                width: 1.2,
                                color: _holding
                                    ? const Color(0xFF60A5FA)
                                    : const Color(
                                        0xFF94A3B8,
                                      ).withValues(alpha: 0.5),
                              ),
                            ),
                            child: Stack(
                              alignment: Alignment.center,
                              children: [
                                if (_holdProgress > 0.0)
                                  Align(
                                    alignment: Alignment.centerLeft,
                                    child: FractionallySizedBox(
                                      widthFactor: _holdProgress.clamp(
                                        0.0,
                                        1.0,
                                      ),
                                      heightFactor: 1.0,
                                      child: Container(
                                        color: const Color(
                                          0xFF1D4ED8,
                                        ).withValues(alpha: 0.85),
                                      ),
                                    ),
                                  ),
                                Padding(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 18,
                                  ),
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      Icon(
                                        _holding
                                            ? Icons.lock_open_rounded
                                            : Icons.lock_outline_rounded,
                                        size: 18,
                                        color: Colors.white.withValues(
                                          alpha: textAlpha,
                                        ),
                                      ),
                                      const SizedBox(width: 8),
                                      Flexible(
                                        child: Text(
                                          _holding
                                              ? tr(
                                                  'Manteniendo... suelta para cancelar',
                                                )
                                              : tr(
                                                  'Mantener pulsado 1.2 s para desbloquear',
                                                ),
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: TextStyle(
                                            color: Colors.white.withValues(
                                              alpha: textAlpha,
                                            ),
                                            fontSize: 14,
                                            fontWeight: FontWeight.w700,
                                          ),
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _lockTimerChip(String label, Color color, double alpha) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 3),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.18),
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: color.withValues(alpha: 0.75)),
      ),
      child: Text(
        label,
        style: TextStyle(
          color: color.withValues(alpha: alpha),
          fontSize: 11.5,
          fontWeight: FontWeight.w700,
        ),
      ),
    );
  }
}

class _CreateGroupDialog extends StatefulWidget {
  final String initialName;
  final Set<int> initialSelectedIds;
  final List<ObsSourceItem> candidates;
  final Color secondaryTextColor;

  const _CreateGroupDialog({
    required this.initialName,
    required this.initialSelectedIds,
    required this.candidates,
    required this.secondaryTextColor,
  });

  @override
  State<_CreateGroupDialog> createState() => _CreateGroupDialogState();
}

class _CreateGroupDialogState extends State<_CreateGroupDialog> {
  late final TextEditingController _nameCtrl;
  late final Set<int> _selectedIds;

  @override
  void initState() {
    super.initState();
    _nameCtrl = TextEditingController(text: widget.initialName);
    _selectedIds = {...widget.initialSelectedIds};
  }

  @override
  void dispose() {
    _nameCtrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(tr('Crear grupo de fuentes')),
      content: SizedBox(
        width: 340,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              TextField(
                key: const ValueKey('group-name-field'),
                controller: _nameCtrl,
                autofocus: true,
                decoration: InputDecoration(
                  labelText: tr('Nombre del grupo'),
                  isDense: true,
                ),
              ),
              if (widget.candidates.isNotEmpty) ...[
                const SizedBox(height: 12),
                Text(
                  tr('Fuentes a incluir (opcional):'),
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w700,
                    color: widget.secondaryTextColor,
                  ),
                ),
                const SizedBox(height: 4),
                for (final src in widget.candidates.reversed)
                  CheckboxListTile(
                    dense: true,
                    contentPadding: EdgeInsets.zero,
                    value: _selectedIds.contains(src.id),
                    title: Text(
                      src.name,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 13),
                    ),
                    onChanged: (v) => setState(() {
                      if (v == true) {
                        _selectedIds.add(src.id);
                      } else {
                        _selectedIds.remove(src.id);
                      }
                    }),
                  ),
              ],
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: Text(tr('Cancelar')),
        ),
        FilledButton(
          key: const ValueKey('group-confirm-create'),
          onPressed: () => Navigator.of(context).pop((
            name: _nameCtrl.text,
            itemIds: _selectedIds.toList(),
          )),
          child: Text(
            _selectedIds.isEmpty
                ? tr('Crear vacío')
                : tr('Agrupar ({count})', {'count': _selectedIds.length}),
          ),
        ),
      ],
    );
  }
}
