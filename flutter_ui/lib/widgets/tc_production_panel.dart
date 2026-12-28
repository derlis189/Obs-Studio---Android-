// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../services/obs_bridge.dart';
import '../theme/obs_theme.dart';
import '../theme/tc_theme.dart';
import 'live_graphics_panel.dart';
import 'mobile_plugins.dart';
import 'production_tools_sheet.dart';
import 'studio_pro_widgets.dart';
import 'tc_controls.dart';
import 'vertical_studio.dart';

/// TC Studio-styled left tabbed "Producción" drawer wired to all OBS Studio
/// features, including Custom Browser Panels (GeckoView), Vertical 9:16,
/// Moscas (DSK), VTuber, Live Graphics, Mobile Plugins, Production Tools, and
/// Live Operator Deck.
class TcProductionPanel extends StatefulWidget {
  const TcProductionPanel({
    super.key,
    required this.initialTab,
    required this.state,
    required this.bridge,
    required this.obsPalette,
    required this.audioLevels,
    required this.draggingVolumes,
    required this.selectedSourceId,
    required this.browserDocksPanel,
    this.panelsRaised = false,
    this.onTogglePanelsRaised,
    required this.verticalRevision,
    required this.activeVtuberGesture,
    required this.vtuberExpressions,
    required this.onTabChanged,
    required this.onClose,
    required this.onSelectScene,
    required this.onCreateScene,
    required this.onRenameScene,
    required this.onDeleteScene,
    required this.onOpenCollections,
    required this.onSelectSource,
    required this.onAddSource,
    required this.onToggleSourceVisible,
    required this.onToggleSourceLock,
    required this.onOpenSourceProperties,
    required this.onOpenSourceFilters,
    required this.onOpenSourceTransform,
    required this.onMoveSourceOrder,
    required this.onFitSource,
    required this.onRemoveSource,
    required this.onVolumeChanged,
    required this.onVolumeChangeEnd,
    required this.onToggleMute,
    required this.onOpenAdvancedAudio,
    required this.onOpenAudioFilters,
    required this.onOpenVerticalEditor,
    required this.onToggleBug,
    required this.onConfigureBug,
    required this.onOpenTransitions,
    required this.onTriggerVtuberGesture,
    required this.onSetVtuberExpression,
    required this.onResetVtuber,
    required this.onSetVtuberFraming,
    required this.onPickCubismCore,
    required this.onAddDateTimeWeatherSource,
    required this.onOpenPerformance,
    required this.onToggleLive,
    required this.onToggleRecord,
    required this.onToggleReplay,
    required this.onSaveReplay,
    required this.onToggleStudioMode,
    required this.onCut,
    required this.onTake,
    required this.onOpenWebRemoteQr,
    required this.onEnterSafeLock,
    required this.onOpenFloatingChat,
    required this.onToggleFloatingOverlay,
  });

  static const int tabScenes = 0;
  static const int tabSources = 1;
  static const int tabAudio = 2;
  static const int tabPanels = 3;
  static const int tabVertical = 4;
  static const int tabBugs = 5;
  static const int tabVtuber = 6;
  static const int tabBible = 7;
  static const int tabScoreboard = 8;
  static const int tabTimer = 9;
  static const int tabLowerThird = 10;
  static const int tabTitles = 11;
  static const int tabDateTime = 12;
  static const int tabPlugins = 13;
  static const int tabTools = 14;
  static const int tabOperate = 15;

  static const List<String> tabLabels = [
    'Escenas',
    'Fuentes',
    'Audio',
    'Paneles',
    'Vertical',
    'Moscas',
    'VTuber',
    'Biblia',
    'Marcador',
    'Cronómetro',
    'Lower Third',
    'Títulos',
    'Hora y clima',
    'Plugins',
    'Herramientas',
    'Operar',
  ];

  final int initialTab;
  final ObsStudioState state;
  final ObsBridge bridge;
  final ObsThemePalette obsPalette;
  final ValueListenable<Map<String, ObsAudioLevel>> audioLevels;
  final Map<String, double> draggingVolumes;
  final int? selectedSourceId;
  final Widget browserDocksPanel;
  final bool panelsRaised;
  final VoidCallback? onTogglePanelsRaised;
  final int verticalRevision;
  final String activeVtuberGesture;
  final Map<String, bool> vtuberExpressions;
  final ValueChanged<int> onTabChanged;
  final VoidCallback onClose;
  final ValueChanged<String> onSelectScene;
  final VoidCallback onCreateScene;
  final ValueChanged<String> onRenameScene;
  final ValueChanged<String> onDeleteScene;
  final VoidCallback onOpenCollections;
  final ValueChanged<int?> onSelectSource;
  final VoidCallback onAddSource;
  final ValueChanged<ObsSourceItem> onToggleSourceVisible;
  final ValueChanged<ObsSourceItem> onToggleSourceLock;
  final ValueChanged<ObsSourceItem> onOpenSourceProperties;
  final ValueChanged<ObsSourceItem> onOpenSourceFilters;
  final ValueChanged<ObsSourceItem> onOpenSourceTransform;
  final void Function(ObsSourceItem source, String direction) onMoveSourceOrder;
  final ValueChanged<ObsSourceItem> onFitSource;
  final ValueChanged<ObsSourceItem> onRemoveSource;
  final void Function(String sourceName, double value) onVolumeChanged;
  final void Function(String sourceName, double value) onVolumeChangeEnd;
  final void Function(String sourceName, bool muted) onToggleMute;
  final ValueChanged<ObsAudioChannel> onOpenAdvancedAudio;
  final ValueChanged<ObsAudioChannel> onOpenAudioFilters;
  final Future<void> Function(String scene) onOpenVerticalEditor;
  final ValueChanged<ObsBugSlot> onToggleBug;
  final ValueChanged<ObsBugSlot> onConfigureBug;
  final VoidCallback onOpenTransitions;
  final ValueChanged<String> onTriggerVtuberGesture;
  final void Function(String key, bool value) onSetVtuberExpression;
  final VoidCallback onResetVtuber;
  final ValueChanged<String> onSetVtuberFraming;
  final VoidCallback onPickCubismCore;
  final VoidCallback onAddDateTimeWeatherSource;
  final VoidCallback onOpenPerformance;
  final VoidCallback onToggleLive;
  final VoidCallback onToggleRecord;
  final VoidCallback onToggleReplay;
  final VoidCallback onSaveReplay;
  final VoidCallback onToggleStudioMode;
  final VoidCallback onCut;
  final VoidCallback onTake;
  final VoidCallback onOpenWebRemoteQr;
  final VoidCallback onEnterSafeLock;
  final VoidCallback onOpenFloatingChat;
  final VoidCallback onToggleFloatingOverlay;

  @override
  State<TcProductionPanel> createState() => _TcProductionPanelState();
}

class _TcProductionPanelState extends State<TcProductionPanel>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;
  final _sceneSearchCtrl = TextEditingController();
  String _sceneQuery = '';
  bool _searchScenes = false;

  @override
  void initState() {
    super.initState();
    _tabController = TabController(
      length: TcProductionPanel.tabLabels.length,
      vsync: this,
      initialIndex: widget.initialTab.clamp(
        0,
        TcProductionPanel.tabLabels.length - 1,
      ),
    );
    _tabController.addListener(_handleTabChange);
  }

  void _handleTabChange() {
    if (!mounted) return;
    setState(() {});
    widget.onTabChanged(_tabController.index);
  }

  @override
  void didUpdateWidget(covariant TcProductionPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    final clamped = widget.initialTab.clamp(
      0,
      TcProductionPanel.tabLabels.length - 1,
    );
    if (oldWidget.initialTab != widget.initialTab &&
        _tabController.index != clamped) {
      _tabController.index = clamped;
    }
  }

  @override
  void dispose() {
    _tabController.removeListener(_handleTabChange);
    _tabController.dispose();
    _sceneSearchCtrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    final compact = MediaQuery.sizeOf(context).height < 480;
    final hideChromeForPanels =
        widget.panelsRaised &&
        _tabController.index == TcProductionPanel.tabPanels;

    return Material(
      color: palette.dockSurface,
      elevation: 10,
      shadowColor: palette.softShadow,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(TcUi.panelRadius),
        side: BorderSide(color: palette.borderGray),
      ),
      clipBehavior: Clip.antiAlias,
      child: Column(
        children: [
          if (!hideChromeForPanels && !compact)
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 12, 10, 4),
              child: Row(
                children: [
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          'Producción',
                          style: TextStyle(
                            fontSize: 16,
                            fontWeight: FontWeight.w700,
                            color: palette.textPrimary,
                          ),
                        ),
                        Text(
                          'Escenas, fuentes, paneles y mezcla',
                          style: TextStyle(
                            color: palette.textSecondary,
                            fontSize: 12,
                          ),
                        ),
                      ],
                    ),
                  ),
                  IconButton(
                    tooltip: 'Cerrar',
                    onPressed: widget.onClose,
                    icon: const Icon(Icons.close_rounded),
                  ),
                ],
              ),
            ),
          if (!hideChromeForPanels) ...[
            Padding(
              key: const ValueKey('production-quick-actions'),
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 3),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    widget.state.studioMode
                        ? 'Destino: Preview · aplica con TAKE'
                        : 'Destino: Program (${widget.state.activeScene.isEmpty ? "OBS" : widget.state.activeScene})',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      fontSize: 11,
                      color: palette.textSecondary,
                    ),
                  ),
                  Row(
                    children: [
                      Expanded(
                        child: SingleChildScrollView(
                          scrollDirection: Axis.horizontal,
                          child: Row(
                            children: [
                              _quickTab(
                                'Paneles',
                                Icons.language_rounded,
                                TcProductionPanel.tabPanels,
                              ),
                              _quickTab(
                                'Vertical',
                                Icons.stay_current_portrait_rounded,
                                TcProductionPanel.tabVertical,
                              ),
                              _quickTab(
                                'Moscas',
                                Icons.layers_rounded,
                                TcProductionPanel.tabBugs,
                              ),
                              _quickTab(
                                'Biblia',
                                Icons.menu_book_rounded,
                                TcProductionPanel.tabBible,
                              ),
                              _quickTab(
                                'Títulos',
                                Icons.auto_awesome_rounded,
                                TcProductionPanel.tabTitles,
                              ),
                              _quickTab(
                                'Plugins',
                                Icons.extension_outlined,
                                TcProductionPanel.tabPlugins,
                              ),
                            ],
                          ),
                        ),
                      ),
                      if (compact)
                        IconButton(
                          tooltip: 'Cerrar',
                          onPressed: widget.onClose,
                          icon: const Icon(Icons.close_rounded, size: 20),
                        ),
                    ],
                  ),
                ],
              ),
            ),
            Container(
              margin: const EdgeInsets.symmetric(horizontal: 10),
              decoration: BoxDecoration(
                color: palette.dockTabSurface,
                borderRadius: BorderRadius.circular(12),
              ),
              child: TabBar(
                controller: _tabController,
                isScrollable: true,
                tabAlignment: TabAlignment.start,
                indicator: BoxDecoration(
                  color: palette.accent.withValues(alpha: 0.16),
                  borderRadius: BorderRadius.circular(10),
                ),
                indicatorSize: TabBarIndicatorSize.tab,
                dividerColor: Colors.transparent,
                labelColor: palette.accent,
                unselectedLabelColor: palette.textSecondary,
                labelStyle: const TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w800,
                ),
                unselectedLabelStyle: const TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.w600,
                ),
                tabs: [
                  for (final tab in TcProductionPanel.tabLabels)
                    Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 10,
                        vertical: 6,
                      ),
                      child: Text(tab),
                    ),
                ],
              ),
            ),
            const SizedBox(height: 6),
          ],
          Expanded(child: _buildActiveTab(palette)),
        ],
      ),
    );
  }

  Widget _buildActiveTab(TcPalette palette) {
    return switch (_tabController.index) {
      TcProductionPanel.tabScenes => _buildScenesTab(palette),
      TcProductionPanel.tabSources => _buildSourcesTab(palette),
      TcProductionPanel.tabAudio => _buildAudioTab(palette),
      TcProductionPanel.tabPanels => _buildCustomPanelsTab(palette),
      TcProductionPanel.tabVertical => VerticalOutputPanel(
        bridge: widget.bridge,
        palette: widget.obsPalette,
        openEditor: widget.onOpenVerticalEditor,
        program: widget.state.activeScene,
        scenes: widget.state.scenes,
        revision: widget.verticalRevision,
      ),
      TcProductionPanel.tabBugs => _buildMoscasAndTransitionsTab(palette),
      TcProductionPanel.tabVtuber => _buildVtuberTab(palette),
      TcProductionPanel.tabBible => LiveGraphicsPanel(
        palette: widget.obsPalette,
        singleSectionIndex: 3,
      ),
      TcProductionPanel.tabScoreboard => LiveGraphicsPanel(
        palette: widget.obsPalette,
        singleSectionIndex: 0,
      ),
      TcProductionPanel.tabTimer => LiveGraphicsPanel(
        palette: widget.obsPalette,
        singleSectionIndex: 2,
      ),
      TcProductionPanel.tabLowerThird => LiveGraphicsPanel(
        palette: widget.obsPalette,
        singleSectionIndex: 1,
      ),
      TcProductionPanel.tabTitles => LiveGraphicsPanel(
        palette: widget.obsPalette,
        singleSectionIndex: 4,
      ),
      TcProductionPanel.tabDateTime => _buildDateTimeWeatherTab(palette),
      TcProductionPanel.tabPlugins => MobilePluginsPanel(
        scenes: widget.state.scenes,
        audio: widget.state.audio.map((a) => a.name).toList(),
      ),
      TcProductionPanel.tabTools => _buildToolsTab(palette),
      _ => _buildOperateTab(palette),
    };
  }

  Widget _quickTab(String label, IconData icon, int index) => TextButton.icon(
    key: ValueKey('production-quick-${label.toLowerCase()}'),
    style: TextButton.styleFrom(
      visualDensity: VisualDensity.compact,
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 4),
      minimumSize: const Size(0, 30),
    ),
    icon: Icon(icon, size: 15),
    label: Text(label, style: const TextStyle(fontSize: 11.5)),
    onPressed: () => _tabController.animateTo(index),
  );

  // ---------------------------------------------------------------------------
  // TAB 0: ESCENAS (TC Studio style cards + OBS Scene Collections & Templates)
  // ---------------------------------------------------------------------------
  Widget _buildScenesTab(TcPalette palette) {
    final allScenes = widget.state.scenes;
    final query = _sceneQuery.trim().toLowerCase();
    final scenes = allScenes
        .where((s) => s.toLowerCase().contains(query))
        .toList();

    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
          child: Row(
            children: [
              Text(
                'Escenas',
                style: TextStyle(
                  fontSize: 13,
                  fontWeight: FontWeight.w800,
                  color: palette.textPrimary,
                ),
              ),
              const SizedBox(width: 6),
              Text(
                '${allScenes.length}',
                style: TextStyle(color: palette.textSecondary, fontSize: 12),
              ),
              const Spacer(),
              IconButton(
                tooltip: _searchScenes ? 'Cerrar búsqueda' : 'Buscar escenas',
                visualDensity: VisualDensity.compact,
                icon: Icon(
                  _searchScenes ? Icons.search_off_rounded : Icons.search_rounded,
                  size: 19,
                ),
                onPressed: () => setState(() {
                  _searchScenes = !_searchScenes;
                  if (!_searchScenes) {
                    _sceneQuery = '';
                    _sceneSearchCtrl.clear();
                  }
                }),
              ),
              Tooltip(
                message: 'Nueva escena o plantilla',
                child: InkWell(
                  onTap: widget.state.connected ? widget.onCreateScene : null,
                  borderRadius: BorderRadius.circular(99),
                  child: Container(
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      color: palette.accent.withValues(alpha: 0.2),
                      border: Border.all(
                        color: palette.accent.withValues(alpha: 0.5),
                      ),
                    ),
                    padding: const EdgeInsets.all(4),
                    child: Icon(
                      Icons.add_rounded,
                      size: 19,
                      color: palette.textPrimary,
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),
        if (_searchScenes)
          Padding(
            padding: const EdgeInsets.fromLTRB(12, 0, 12, 8),
            child: TextField(
              key: const ValueKey('scene-search'),
              controller: _sceneSearchCtrl,
              onChanged: (value) => setState(() => _sceneQuery = value),
              style: TextStyle(fontSize: 12, color: palette.textPrimary),
              decoration: InputDecoration(
                hintText: 'Buscar escena por nombre',
                isDense: true,
                prefixIcon: const Icon(Icons.search_rounded, size: 18),
                suffixIcon: query.isEmpty
                    ? null
                    : IconButton(
                        icon: const Icon(Icons.close_rounded, size: 17),
                        onPressed: () => setState(() {
                          _sceneQuery = '';
                          _sceneSearchCtrl.clear();
                        }),
                      ),
              ),
            ),
          ),
        Expanded(
          child: scenes.isEmpty
              ? Center(
                  child: Text(
                    allScenes.isEmpty
                        ? 'Cargando colección de escenas...'
                        : 'No hay escenas con ese nombre',
                    style: TextStyle(color: palette.textSecondary),
                  ),
                )
              : ListView.builder(
                  padding: const EdgeInsets.symmetric(horizontal: 10),
                  itemCount: scenes.length,
                  itemBuilder: (context, index) {
                    final name = scenes[index];
                    final number = allScenes.indexOf(name) + 1;
                    final isProgram = name == widget.state.activeScene;
                    final isPreview =
                        widget.state.studioMode &&
                        name == widget.state.previewScene;
                    return _ObsSceneCard(
                      name: name,
                      number: number,
                      isProgram: isProgram,
                      isPreview: isPreview,
                      canDelete: allScenes.length > 1,
                      onTap: () => widget.onSelectScene(name),
                      onRename: () => widget.onRenameScene(name),
                      onDelete: () => widget.onDeleteScene(name),
                    );
                  },
                ),
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(10, 6, 10, 10),
          child: Row(
            children: [
              Expanded(
                child: TcDarkButton(
                  label: widget.state.sceneCollection.isNotEmpty
                      ? 'Colección: ${widget.state.sceneCollection}'
                      : 'Colecciones y plantillas',
                  icon: Icons.folder_special_rounded,
                  onPressed: widget.state.connected
                      ? widget.onOpenCollections
                      : null,
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 1: FUENTES (TC Studio style rows + OBS properties, filters & crop)
  // ---------------------------------------------------------------------------
  Widget _buildSourcesTab(TcPalette palette) {
    final sources = widget.state.sources;
    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(12, 6, 12, 4),
          child: Row(
            children: [
              Expanded(
                child: Text(
                  'Fuentes (${sources.length})',
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w800,
                    color: palette.textPrimary,
                  ),
                ),
              ),
              Tooltip(
                message: 'Agregar fuente a la escena',
                child: InkWell(
                  onTap: widget.state.connected ? widget.onAddSource : null,
                  borderRadius: BorderRadius.circular(99),
                  child: Container(
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      color: palette.accent.withValues(alpha: 0.2),
                      border: Border.all(
                        color: palette.accent.withValues(alpha: 0.5),
                      ),
                    ),
                    padding: const EdgeInsets.all(4),
                    child: Icon(
                      Icons.add_rounded,
                      size: 19,
                      color: palette.textPrimary,
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),
        Expanded(
          child: sources.isEmpty
              ? Center(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        'No hay fuentes en esta escena',
                        style: TextStyle(color: palette.textSecondary),
                      ),
                      const SizedBox(height: 10),
                      TcDarkButton(
                        label: 'Agregar fuente',
                        icon: Icons.add_rounded,
                        onPressed:
                            widget.state.connected ? widget.onAddSource : null,
                      ),
                    ],
                  ),
                )
              : ListView.builder(
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  itemCount: sources.length,
                  itemBuilder: (context, i) {
                    final src = sources[sources.length - 1 - i];
                    final selected = src.id == widget.selectedSourceId;
                    return _ObsSourceRow(
                      source: src,
                      selected: selected,
                      onTap: () =>
                          widget.onSelectSource(selected ? null : src.id),
                      onToggleVisible: () => widget.onToggleSourceVisible(src),
                      onToggleLock: () => widget.onToggleSourceLock(src),
                      onProperties: () => widget.onOpenSourceProperties(src),
                      onFilters: () => widget.onOpenSourceFilters(src),
                      onTransform: () => widget.onOpenSourceTransform(src),
                      onMoveUp: () => widget.onMoveSourceOrder(src, 'up'),
                      onMoveDown: () => widget.onMoveSourceOrder(src, 'down'),
                      onFit: () => widget.onFitSource(src),
                      onRemove: () => widget.onRemoveSource(src),
                    );
                  },
                ),
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 2: AUDIO (TC Studio broadcast mixer + OBS advanced audio & filters)
  // ---------------------------------------------------------------------------
  Widget _buildAudioTab(TcPalette palette) {
    final channels = widget.state.audio;
    return ListView(
      padding: const EdgeInsets.all(10),
      children: [
        Container(
          padding: const EdgeInsets.all(10),
          decoration: BoxDecoration(
            color: palette.panelRaised.withValues(alpha: 0.9),
            borderRadius: BorderRadius.circular(14),
            border: Border.all(color: palette.borderGray),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Icon(Icons.graphic_eq_rounded, size: 17, color: palette.accent),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      'Mezcla principal',
                      style: TextStyle(
                        fontSize: 13,
                        fontWeight: FontWeight.w800,
                        color: palette.textPrimary,
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              ValueListenableBuilder<Map<String, ObsAudioLevel>>(
                valueListenable: widget.audioLevels,
                builder: (_, levels, _) {
                  final summary = obsMasterAudioSummary(channels, levels);
                  return TcStudioStereoVuMeter(
                    levelL: summary.left,
                    levelR: summary.right,
                    clipping: summary.clipping,
                    muted: summary.allMuted,
                    outputActive:
                        widget.state.streaming || widget.state.recording,
                  );
                },
              ),
            ],
          ),
        ),
        const SizedBox(height: 10),
        if (channels.isEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 20),
            child: Center(
              child: Text(
                'No hay pistas de audio activas',
                style: TextStyle(color: palette.textSecondary),
              ),
            ),
          )
        else
          for (final ch in channels) _buildAudioChannelCard(ch, palette),
      ],
    );
  }

  Widget _buildAudioChannelCard(ObsAudioChannel ch, TcPalette palette) {
    final vol = widget.draggingVolumes[ch.name] ?? ch.volume;
    return Container(
      margin: const EdgeInsets.only(bottom: 8),
      padding: const EdgeInsets.fromLTRB(10, 8, 8, 4),
      decoration: BoxDecoration(
        color: palette.panelRaised,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
          color: ch.muted ? palette.liveRed : palette.borderGray,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      ch.name,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w800,
                        color: palette.textPrimary,
                      ),
                    ),
                    if (ch.syncOffsetMs != 0)
                      Text(
                        'Sync ${ch.syncOffsetMs} ms',
                        style: TextStyle(
                          fontSize: 10,
                          color: palette.textSecondary,
                        ),
                      ),
                  ],
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                tooltip: 'Audio avanzado (Monitor / Sync / Balance / Pistas)',
                onPressed: () => widget.onOpenAdvancedAudio(ch),
                icon: Icon(
                  Icons.tune_rounded,
                  size: 17,
                  color: palette.textSecondary,
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                tooltip: 'Filtros de audio',
                onPressed: () => widget.onOpenAudioFilters(ch),
                icon: Icon(
                  Icons.auto_fix_high_rounded,
                  size: 17,
                  color: palette.accent,
                ),
              ),
              InkWell(
                borderRadius: BorderRadius.circular(8),
                onTap: () => widget.onToggleMute(ch.name, !ch.muted),
                child: Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 4,
                  ),
                  decoration: BoxDecoration(
                    color: ch.muted
                        ? palette.liveRed.withValues(alpha: 0.22)
                        : palette.panelBlack,
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(
                      color: ch.muted ? palette.liveRed : palette.borderGray,
                    ),
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(
                        ch.muted
                            ? Icons.volume_off_rounded
                            : Icons.volume_up_rounded,
                        size: 15,
                        color: ch.muted ? palette.liveRed : palette.statusReady,
                      ),
                      const SizedBox(width: 3),
                      Text(
                        ch.muted ? 'MUTE' : '${(vol * 100).round()}%',
                        style: TextStyle(
                          fontSize: 10,
                          fontWeight: FontWeight.w900,
                          color: ch.muted
                              ? palette.liveRed
                              : palette.textPrimary,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 5),
          RepaintBoundary(
            child: ValueListenableBuilder<Map<String, ObsAudioLevel>>(
              valueListenable: widget.audioLevels,
              builder: (_, levels, _) => ObsVuMeterBar(
                level: levels[ch.name] ?? const ObsAudioLevel(),
                muted: ch.muted,
                height: 10,
              ),
            ),
          ),
          Slider(
            value: vol.clamp(0.0, 1.0),
            onChanged: (v) => widget.onVolumeChanged(ch.name, v),
            onChangeEnd: (v) => widget.onVolumeChangeEnd(ch.name, v),
          ),
        ],
      ),
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 3: PANELES PERSONALIZADOS (GeckoView Docks)
  // ---------------------------------------------------------------------------
  Widget _buildCustomPanelsTab(TcPalette palette) {
    return widget.browserDocksPanel;
  }

  // ---------------------------------------------------------------------------
  // TAB 5: MOSCAS (DSK) & TRANSICIONES
  // ---------------------------------------------------------------------------
  Widget _buildMoscasAndTransitionsTab(TcPalette palette) {
    final slots = widget.state.bugs.length == 4
        ? widget.state.bugs
        : List<ObsBugSlot>.generate(
            4,
            (i) => ObsBugSlot(
              index: i,
              assigned: false,
              visible: false,
              label: 'Sin asignar',
              uuid: '',
              sourceName: '',
              filePath: '',
              isVideo: false,
              x: 86,
              y: 12,
              width: 20,
              height: 20,
            ),
          );
    return ListView(
      padding: const EdgeInsets.all(10),
      children: [
        TcSettingsSection(
          title: 'Moscas globales (Downstream Keyer)',
          children: [
            Text(
              'Se muestran siempre encima de cualquier escena y se sincronizan con Escritorio (Qt).',
              style: TextStyle(fontSize: 11.5, color: palette.textSecondary),
            ),
            const SizedBox(height: 10),
            for (final slot in slots)
              Container(
                margin: const EdgeInsets.only(bottom: 7),
                padding: const EdgeInsets.symmetric(
                  horizontal: 10,
                  vertical: 8,
                ),
                decoration: BoxDecoration(
                  color: slot.visible
                      ? palette.statusReady.withValues(alpha: 0.14)
                      : palette.panelRaised,
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(
                    color: slot.visible
                        ? palette.statusReady
                        : palette.borderGray,
                  ),
                ),
                child: Row(
                  children: [
                    Container(
                      width: 28,
                      height: 28,
                      decoration: BoxDecoration(
                        color: slot.visible
                            ? palette.statusReady
                            : palette.panelBlack,
                        borderRadius: BorderRadius.circular(7),
                        border: Border.all(color: palette.borderGray),
                      ),
                      alignment: Alignment.center,
                      child: Text(
                        '${slot.index + 1}',
                        style: TextStyle(
                          fontWeight: FontWeight.w800,
                          fontSize: 12,
                          color: slot.visible
                              ? foregroundOn(palette.statusReady)
                              : palette.textPrimary,
                        ),
                      ),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            slot.assigned ? slot.label : 'Mosca ${slot.index + 1} · Vacía',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              fontSize: 12.5,
                              fontWeight: FontWeight.w700,
                              color: palette.textPrimary,
                            ),
                          ),
                          Text(
                            slot.assigned
                                ? (slot.visible ? 'En Programa' : 'Oculta')
                                : 'Toca Configurar para asignar imagen, video o fuente',
                            style: TextStyle(
                              fontSize: 10.5,
                              color: slot.visible
                                  ? palette.statusReady
                                  : palette.textSecondary,
                            ),
                          ),
                        ],
                      ),
                    ),
                    if (slot.assigned)
                      Switch(
                        value: slot.visible,
                        onChanged: widget.state.connected
                            ? (_) => widget.onToggleBug(slot)
                            : null,
                      ),
                    IconButton(
                      tooltip: 'Configurar Mosca ${slot.index + 1}',
                      onPressed: widget.state.connected
                          ? () => widget.onConfigureBug(slot)
                          : null,
                      icon: const Icon(Icons.tune_rounded, size: 18),
                    ),
                  ],
                ),
              ),
          ],
        ),
        TcSettingsSection(
          title: 'Transición de escena activa',
          children: [
            Row(
              children: [
                Icon(
                  Icons.auto_awesome_motion_rounded,
                  size: 18,
                  color: palette.accent,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    widget.state.transitionId == 'cut_transition'
                        ? widget.state.transitionName
                        : '${widget.state.transitionName} · ${widget.state.transitionDuration} ms',
                    style: TextStyle(
                      fontWeight: FontWeight.w700,
                      color: palette.textPrimary,
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            TcDarkButton(
              label: 'Cambiar transición (Fundido, Move, Stinger...)',
              icon: Icons.swap_horiz_rounded,
              onPressed: widget.state.connected
                  ? widget.onOpenTransitions
                  : null,
            ),
          ],
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 6: VTUBER PRO v2
  // ---------------------------------------------------------------------------
  Widget _buildVtuberTab(TcPalette palette) {
    const gestures = [
      ('wave', 'Saludar', Icons.waving_hand_rounded),
      ('happy', 'Feliz', Icons.sentiment_very_satisfied_rounded),
      ('peace', 'Victoria', Icons.emoji_emotions_rounded),
      ('clap', 'Aplaudir', Icons.celebration_rounded),
      ('think', 'Pensar', Icons.psychology_rounded),
      ('dance', 'Bailar', Icons.music_note_rounded),
    ];
    const exprs = [
      ('happy', 'Brillos'),
      ('star', 'Estrellas'),
      ('gloom', 'Gloom'),
      ('cry', 'Lágrimas'),
      ('coat', 'Capa'),
    ];
    const framings = [
      ('full', 'Completo'),
      ('bust', 'Busto'),
      ('closeup', 'Primer Plano'),
    ];

    return ListView(
      padding: const EdgeInsets.all(10),
      children: [
        TcSettingsSection(
          title: 'Gestos rápidos (1 toque)',
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                for (final g in gestures)
                  ChoiceChip(
                    avatar: Icon(
                      g.$3,
                      size: 16,
                      color: widget.activeVtuberGesture == g.$1
                          ? palette.accent
                          : palette.textSecondary,
                    ),
                    label: Text(g.$2),
                    selected: widget.activeVtuberGesture == g.$1,
                    onSelected: (_) => widget.onTriggerVtuberGesture(g.$1),
                  ),
              ],
            ),
          ],
        ),
        TcSettingsSection(
          title: 'Expresiones Live2D (Toggle)',
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                for (final e in exprs)
                  FilterChip(
                    label: Text(e.$2),
                    selected: widget.vtuberExpressions[e.$1] ?? false,
                    onSelected: (v) => widget.onSetVtuberExpression(e.$1, v),
                  ),
                ActionChip(
                  avatar: const Icon(Icons.refresh_rounded, size: 15),
                  label: const Text('Neutral'),
                  onPressed: widget.onResetVtuber,
                ),
              ],
            ),
          ],
        ),
        TcSettingsSection(
          title: 'Encuadre de cámara VTuber',
          children: [
            Row(
              children: [
                for (final f in framings)
                  Expanded(
                    child: Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 3),
                      child: OutlinedButton(
                        onPressed: () => widget.onSetVtuberFraming(f.$1),
                        child: Text(
                          f.$2,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(fontSize: 11),
                        ),
                      ),
                    ),
                  ),
              ],
            ),
            const SizedBox(height: 10),
            TcDarkButton(
              label: 'Importar Live2D Cubism Core (.js)',
              icon: Icons.upload_file_rounded,
              onPressed: widget.onPickCubismCore,
            ),
          ],
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 12: HORA Y CLIMA (OBS native datetime_weather source)
  // ---------------------------------------------------------------------------
  Widget _buildDateTimeWeatherTab(TcPalette palette) {
    final matching = widget.state.sources
        .where(
          (s) =>
              s.kind.toLowerCase().contains('datetime') ||
              s.kind.toLowerCase().contains('weather') ||
              s.name.toLowerCase().contains('clima') ||
              s.name.toLowerCase().contains('hora'),
        )
        .toList();
    return ListView(
      padding: const EdgeInsets.all(10),
      children: [
        TcSettingsSection(
          title: 'Fecha, Hora y Clima (Open-Meteo)',
          children: [
            Text(
              'Fuente gráfica GPU con 6 diseños, reloj en vivo, fecha y clima automático por ciudad.',
              style: TextStyle(fontSize: 12, color: palette.textSecondary),
            ),
            const SizedBox(height: 10),
            TcDarkButton(
              label: 'Agregar fuente Fecha, Hora y Clima',
              icon: Icons.wb_sunny_outlined,
              onPressed: widget.state.connected
                  ? widget.onAddDateTimeWeatherSource
                  : null,
            ),
            if (matching.isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                'Fuentes en la escena actual:',
                style: TextStyle(
                  fontSize: 11.5,
                  fontWeight: FontWeight.w700,
                  color: palette.textSecondary,
                ),
              ),
              const SizedBox(height: 6),
              for (final src in matching)
                Container(
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.symmetric(
                    horizontal: 10,
                    vertical: 6,
                  ),
                  decoration: BoxDecoration(
                    color: palette.panelRaised,
                    borderRadius: BorderRadius.circular(10),
                    border: Border.all(color: palette.borderGray),
                  ),
                  child: Row(
                    children: [
                      Expanded(
                        child: Text(
                          src.name,
                          style: TextStyle(
                            fontWeight: FontWeight.w700,
                            color: palette.textPrimary,
                          ),
                        ),
                      ),
                      IconButton(
                        tooltip: src.visible ? 'Ocultar' : 'Mostrar',
                        onPressed: () => widget.onToggleSourceVisible(src),
                        icon: Icon(
                          src.visible
                              ? Icons.visibility_rounded
                              : Icons.visibility_off_rounded,
                          size: 18,
                          color: src.visible
                              ? palette.statusReady
                              : palette.textSecondary,
                        ),
                      ),
                      IconButton(
                        tooltip: 'Configurar ciudad, formato y diseño',
                        onPressed: () => widget.onOpenSourceProperties(src),
                        icon: Icon(
                          Icons.tune_rounded,
                          size: 18,
                          color: palette.accent,
                        ),
                      ),
                    ],
                  ),
                ),
            ],
          ],
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 14: HERRAMIENTAS DE PRODUCCIÓN (Diagnóstico, Replay/ISO, SRT/NDI/HDMI, PTZ)
  // ---------------------------------------------------------------------------
  Widget _buildToolsTab(TcPalette palette) {
    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(10, 2, 10, 6),
          child: Row(
            children: [
              Expanded(
                child: TcDarkButton(
                  label: 'Rendimiento y perfilador',
                  icon: Icons.speed_rounded,
                  onPressed: widget.onOpenPerformance,
                ),
              ),
            ],
          ),
        ),
        Expanded(
          child: ProductionToolsPanel(
            bridge: widget.bridge,
            palette: widget.obsPalette,
            sceneSources: widget.state.sources.map((s) => s.name).toList(),
            onOpenWebRemoteQr: widget.onOpenWebRemoteQr,
            embedded: true,
          ),
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 15: OPERAR (TC Studio Live Command Deck + OBS Director Deck)
  // ---------------------------------------------------------------------------
  Widget _buildOperateTab(TcPalette palette) {
    final st = widget.state;
    return ListView(
      key: const ValueKey('production-live-deck'),
      padding: const EdgeInsets.all(10),
      children: [
        TcSettingsSection(
          title: 'Control en vivo',
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                TcDarkButton(
                  label: st.streaming ? 'Detener vivo' : 'Transmitir',
                  icon: Icons.sensors_rounded,
                  active: st.streaming,
                  activeColor: palette.liveRed,
                  onPressed: st.connected ? widget.onToggleLive : null,
                ),
                TcDarkButton(
                  label: st.recording ? 'Detener Rec' : 'Grabar',
                  icon: st.recording
                      ? Icons.stop_rounded
                      : Icons.fiber_manual_record_rounded,
                  active: st.recording,
                  activeColor: palette.recordRed,
                  onPressed: st.connected ? widget.onToggleRecord : null,
                ),
                TcDarkButton(
                  label: st.replayActive ? 'Replay ON' : 'Replay 30s',
                  icon: Icons.replay_30_rounded,
                  active: st.replayActive,
                  activeColor: palette.statusReady,
                  onPressed: st.connected ? widget.onToggleReplay : null,
                ),
                if (st.replayActive)
                  TcDarkButton(
                    label: 'Guardar clip',
                    icon: Icons.save_alt_rounded,
                    active: true,
                    activeColor: palette.accent,
                    onPressed: widget.onSaveReplay,
                  ),
                TcDarkButton(
                  label: st.studioMode ? 'Estudio ON' : 'Estudio',
                  icon: Icons.view_week_outlined,
                  active: st.studioMode,
                  onPressed: st.connected ? widget.onToggleStudioMode : null,
                ),
                if (st.studioMode) ...[
                  TcDarkButton(
                    label: 'CUT',
                    icon: Icons.content_cut_rounded,
                    onPressed: widget.onCut,
                  ),
                  TcDarkButton(
                    label: 'TAKE',
                    icon: Icons.swap_horiz_rounded,
                    active: true,
                    activeColor: palette.statusReady,
                    onPressed: widget.onTake,
                  ),
                ],
              ],
            ),
          ],
        ),
        TcSettingsSection(
          title: 'Escenas rápidas',
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                for (final scene in st.scenes)
                  ChoiceChip(
                    label: Text(scene),
                    selected:
                        scene == st.activeScene ||
                        (st.studioMode && scene == st.previewScene),
                    onSelected: (_) => widget.onSelectScene(scene),
                  ),
              ],
            ),
          ],
        ),
        if (st.bugs.isNotEmpty)
          TcSettingsSection(
            title: 'Moscas rápidas',
            children: [
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (final slot in st.bugs)
                    FilterChip(
                      label: Text(
                        slot.assigned
                            ? '${slot.index + 1} · ${slot.label}'
                            : 'Mosca ${slot.index + 1}',
                      ),
                      selected: slot.visible,
                      onSelected: (_) {
                        if (slot.assigned) {
                          widget.onToggleBug(slot);
                        } else {
                          widget.onConfigureBug(slot);
                        }
                      },
                    ),
                ],
              ),
            ],
          ),
        if (st.sources.isNotEmpty)
          TcSettingsSection(
            title: 'Fuentes de la escena',
            children: [
              for (final src in st.sources.reversed)
                SwitchListTile(
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                  title: Text(
                    src.name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                  subtitle: Text(src.visible ? 'Visible' : 'Oculta'),
                  value: src.visible,
                  onChanged: (_) => widget.onToggleSourceVisible(src),
                ),
            ],
          ),
        if (st.audio.isNotEmpty)
          TcSettingsSection(
            title: 'Audio rápido',
            children: [
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (final ch in st.audio)
                    ActionChip(
                      avatar: Icon(
                        ch.muted
                            ? Icons.volume_off_rounded
                            : Icons.volume_up_rounded,
                        size: 16,
                        color: ch.muted ? palette.liveRed : palette.statusReady,
                      ),
                      label: Text('${ch.name}${ch.muted ? " (MUTE)" : ""}'),
                      onPressed: () => widget.onToggleMute(ch.name, !ch.muted),
                    ),
                ],
              ),
            ],
          ),
        TcSettingsSection(
          title: 'Accesos de operador',
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                TcDarkButton(
                  label: 'Control Remoto QR :4455',
                  icon: Icons.qr_code_2_rounded,
                  onPressed: widget.onOpenWebRemoteQr,
                ),
                TcDarkButton(
                  label: 'Bloquear pantalla (OLED)',
                  icon: Icons.lock_outline_rounded,
                  onPressed: widget.onEnterSafeLock,
                ),
              ],
            ),
          ],
        ),
      ],
    );
  }
}

class _ObsSceneCard extends StatelessWidget {
  const _ObsSceneCard({
    required this.name,
    required this.number,
    required this.isProgram,
    required this.isPreview,
    required this.canDelete,
    required this.onTap,
    required this.onRename,
    required this.onDelete,
  });

  final String name;
  final int number;
  final bool isProgram;
  final bool isPreview;
  final bool canDelete;
  final VoidCallback onTap;
  final VoidCallback onRename;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Material(
        color: Colors.transparent,
        borderRadius: BorderRadius.circular(12),
        child: InkWell(
          onTap: onTap,
          borderRadius: BorderRadius.circular(12),
          child: Container(
            decoration: BoxDecoration(
              color: isProgram
                  ? palette.liveRed.withValues(alpha: 0.12)
                  : palette.panelRaised.withValues(alpha: 0.88),
              borderRadius: BorderRadius.circular(12),
              border: Border.all(
                color: isPreview
                    ? palette.statusReady
                    : isProgram
                    ? palette.liveRed.withValues(alpha: 0.72)
                    : palette.borderGray,
                width: isProgram || isPreview ? 1.5 : 1,
              ),
            ),
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
            child: Row(
              children: [
                Container(
                  width: 38,
                  height: 30,
                  decoration: BoxDecoration(
                    color: palette.matteBlack,
                    borderRadius: BorderRadius.circular(7),
                    border: Border.all(color: palette.borderGray),
                  ),
                  alignment: Alignment.center,
                  child: Text(
                    '$number',
                    style: TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w800,
                      color: isPreview
                          ? palette.statusReady
                          : isProgram
                          ? palette.liveRed
                          : palette.textSecondary,
                    ),
                  ),
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        name,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          fontSize: 12.5,
                          fontWeight: FontWeight.w800,
                          color: palette.textPrimary,
                        ),
                      ),
                      const SizedBox(height: 2),
                      Row(
                        children: [
                          if (isPreview) ...[
                            Text(
                              'PREVIEW',
                              style: TextStyle(
                                fontSize: 9,
                                fontWeight: FontWeight.w800,
                                color: palette.statusReady,
                              ),
                            ),
                            const SizedBox(width: 6),
                          ],
                          if (isProgram) ...[
                            Container(
                              width: 6,
                              height: 6,
                              decoration: BoxDecoration(
                                shape: BoxShape.circle,
                                color: palette.liveRed,
                              ),
                            ),
                            const SizedBox(width: 4),
                            Text(
                              'PROGRAM',
                              style: TextStyle(
                                fontSize: 9,
                                fontWeight: FontWeight.w800,
                                color: palette.liveRed,
                              ),
                            ),
                          ],
                          if (!isProgram && !isPreview)
                            Text(
                              'Toca para activar',
                              style: TextStyle(
                                fontSize: 10,
                                color: palette.textSecondary,
                              ),
                            ),
                        ],
                      ),
                    ],
                  ),
                ),
                PopupMenuButton<String>(
                  tooltip: 'Opciones de escena',
                  icon: const Icon(Icons.more_vert_rounded, size: 18),
                  onSelected: (cmd) {
                    if (cmd == 'rename') onRename();
                    if (cmd == 'delete') onDelete();
                  },
                  itemBuilder: (_) => [
                    const PopupMenuItem(
                      value: 'rename',
                      child: Text('Renombrar'),
                    ),
                    if (canDelete)
                      PopupMenuItem(
                        value: 'delete',
                        child: Text(
                          'Eliminar',
                          style: TextStyle(color: palette.liveRed),
                        ),
                      ),
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _ObsSourceRow extends StatelessWidget {
  const _ObsSourceRow({
    required this.source,
    required this.selected,
    required this.onTap,
    required this.onToggleVisible,
    required this.onToggleLock,
    required this.onProperties,
    required this.onFilters,
    required this.onTransform,
    required this.onMoveUp,
    required this.onMoveDown,
    required this.onFit,
    required this.onRemove,
  });

  final ObsSourceItem source;
  final bool selected;
  final VoidCallback onTap;
  final VoidCallback onToggleVisible;
  final VoidCallback onToggleLock;
  final VoidCallback onProperties;
  final VoidCallback onFilters;
  final VoidCallback onTransform;
  final VoidCallback onMoveUp;
  final VoidCallback onMoveDown;
  final VoidCallback onFit;
  final VoidCallback onRemove;

  @override
  Widget build(BuildContext context) {
    final palette = TcThemeController.instance.palette;
    return Padding(
      padding: const EdgeInsets.only(bottom: 4),
      child: DecoratedBox(
        decoration: BoxDecoration(
          gradient: LinearGradient(
            colors: selected
                ? [
                    palette.accent.withValues(alpha: 0.22),
                    palette.accent.withValues(alpha: 0.08),
                  ]
                : [
                    palette.panelRaised.withValues(alpha: 0.96),
                    palette.panelBlack.withValues(alpha: 0.96),
                  ],
          ),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(
            color: selected
                ? palette.accent.withValues(alpha: 0.65)
                : palette.borderGray,
          ),
        ),
        child: Material(
          color: Colors.transparent,
          borderRadius: BorderRadius.circular(10),
          child: InkWell(
            onTap: onTap,
            onDoubleTap: onProperties,
            borderRadius: BorderRadius.circular(10),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 5),
              child: Row(
                children: [
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          source.name,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 11.5,
                            fontWeight: FontWeight.w800,
                            color: source.visible
                                ? palette.textPrimary
                                : palette.textSecondary,
                          ),
                        ),
                        if (source.kind.isNotEmpty)
                          Text(
                            source.kind,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              fontSize: 9,
                              color: palette.textSecondary,
                            ),
                          ),
                      ],
                    ),
                  ),
                  _miniIcon(
                    tooltip: 'Propiedades',
                    icon: Icons.tune_rounded,
                    color: palette.accent,
                    onTap: onProperties,
                  ),
                  _miniIcon(
                    tooltip: 'Filtros',
                    icon: Icons.auto_fix_high_rounded,
                    color: palette.accent,
                    onTap: onFilters,
                  ),
                  _miniIcon(
                    tooltip: source.visible ? 'Ocultar' : 'Mostrar',
                    icon: source.visible
                        ? Icons.visibility_rounded
                        : Icons.visibility_off_rounded,
                    color: source.visible
                        ? palette.statusReady
                        : palette.textSecondary,
                    onTap: onToggleVisible,
                  ),
                  PopupMenuButton<String>(
                    tooltip: 'Más acciones',
                    padding: EdgeInsets.zero,
                    icon: Icon(
                      source.locked
                          ? Icons.lock_rounded
                          : Icons.more_vert_rounded,
                      size: 19,
                      color: source.locked
                          ? palette.statusWarn
                          : palette.textSecondary,
                    ),
                    onSelected: (cmd) {
                      switch (cmd) {
                        case 'transform':
                          onTransform();
                        case 'lock':
                          onToggleLock();
                        case 'up':
                          onMoveUp();
                        case 'down':
                          onMoveDown();
                        case 'fit':
                          onFit();
                        case 'remove':
                          onRemove();
                      }
                    },
                    itemBuilder: (_) => [
                      const PopupMenuItem(
                        value: 'transform',
                        child: Text('Transformar / Recortar'),
                      ),
                      PopupMenuItem(
                        value: 'lock',
                        child: Text(
                          source.locked ? 'Desbloquear' : 'Bloquear posición',
                        ),
                      ),
                      const PopupMenuItem(
                        value: 'up',
                        child: Text('Subir capa'),
                      ),
                      const PopupMenuItem(
                        value: 'down',
                        child: Text('Bajar capa'),
                      ),
                      const PopupMenuItem(
                        value: 'fit',
                        child: Text('Ajustar a la pantalla'),
                      ),
                      PopupMenuItem(
                        value: 'remove',
                        child: Text(
                          'Quitar de la escena',
                          style: TextStyle(color: palette.liveRed),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _miniIcon({
    required String tooltip,
    required IconData icon,
    required Color color,
    required VoidCallback onTap,
  }) {
    return Padding(
      padding: const EdgeInsets.only(left: 4),
      child: Tooltip(
        message: tooltip,
        child: InkResponse(
          onTap: onTap,
          radius: 18,
          child: Container(
            padding: const EdgeInsets.all(4),
            decoration: BoxDecoration(
              color: color.withValues(alpha: 0.14),
              borderRadius: BorderRadius.circular(7),
            ),
            child: Icon(icon, size: 17, color: color),
          ),
        ),
      ),
    );
  }
}
