// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';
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
    this.onConfigureSceneTransition,
    this.onOpenMultiview,
    required this.onOpenCollections,
    required this.onSelectSource,
    required this.onAddSource,
    this.onCreateGroup,
    this.onToggleGroupCollapsed,
    this.onUngroupSource,
    this.onGroupSingleSource,
    this.onAddSourceToGroup,
    this.onMoveSourceToGroup,
    this.onRemoveFromGroup,
    this.onRenameSource,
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
    this.onToggleVocalPro,
    this.onToggleDucking,
    this.onConfigureDucking,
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
    required this.onOpenPerformance,
    required this.onOpenWebRemoteQr,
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
  static const int tabPlugins = 12;
  static const int tabTools = 13;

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
    'Plugins',
    'Herramientas',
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
  final ValueChanged<String>? onConfigureSceneTransition;
  final VoidCallback? onOpenMultiview;
  final VoidCallback onOpenCollections;
  final ValueChanged<int?> onSelectSource;
  final VoidCallback onAddSource;
  final VoidCallback? onCreateGroup;
  final ValueChanged<ObsSourceItem>? onToggleGroupCollapsed;
  final ValueChanged<ObsSourceItem>? onUngroupSource;
  final ValueChanged<ObsSourceItem>? onGroupSingleSource;
  final ValueChanged<ObsSourceItem>? onAddSourceToGroup;
  final ValueChanged<ObsSourceItem>? onMoveSourceToGroup;
  final ValueChanged<ObsSourceItem>? onRemoveFromGroup;
  final ValueChanged<ObsSourceItem>? onRenameSource;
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
  final void Function(String sourceName, bool enabled)? onToggleVocalPro;
  final void Function(ObsAudioChannel channel, bool enabled)? onToggleDucking;
  final ValueChanged<ObsAudioChannel>? onConfigureDucking;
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
  final VoidCallback onOpenPerformance;
  final VoidCallback onOpenWebRemoteQr;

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
                          tr('Producción'),
                          style: TextStyle(
                            fontSize: 16,
                            fontWeight: FontWeight.w700,
                            color: palette.textPrimary,
                          ),
                        ),
                        Text(
                          tr('Escenas, fuentes, paneles y mezcla'),
                          style: TextStyle(
                            color: palette.textSecondary,
                            fontSize: 12,
                          ),
                        ),
                      ],
                    ),
                  ),
                  IconButton(
                    tooltip: tr('Cerrar'),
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
                        ? tr('Destino: Preview · aplica con TAKE')
                        : tr('Destino: Program ({scene})', {
                            'scene': widget.state.activeScene.isEmpty
                                ? 'OBS'
                                : widget.state.activeScene,
                          }),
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
                                'paneles',
                                tr('Paneles'),
                                Icons.language_rounded,
                                TcProductionPanel.tabPanels,
                              ),
                              _quickTab(
                                'vertical',
                                tr('Vertical'),
                                Icons.stay_current_portrait_rounded,
                                TcProductionPanel.tabVertical,
                              ),
                              _quickTab(
                                'moscas',
                                tr('Moscas'),
                                Icons.layers_rounded,
                                TcProductionPanel.tabBugs,
                              ),
                              _quickTab(
                                'biblia',
                                tr('Biblia'),
                                Icons.menu_book_rounded,
                                TcProductionPanel.tabBible,
                              ),
                              _quickTab(
                                'títulos',
                                tr('Títulos'),
                                Icons.auto_awesome_rounded,
                                TcProductionPanel.tabTitles,
                              ),
                              _quickTab(
                                'plugins',
                                tr('Plugins'),
                                Icons.extension_outlined,
                                TcProductionPanel.tabPlugins,
                              ),
                            ],
                          ),
                        ),
                      ),
                      if (compact)
                        IconButton(
                          tooltip: tr('Cerrar'),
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
                  for (final label in [
                    tr('Escenas'),
                    tr('Fuentes'),
                    tr('Audio'),
                    tr('Paneles'),
                    tr('Vertical'),
                    tr('Moscas'),
                    tr('VTuber'),
                    tr('Biblia'),
                    tr('Marcador'),
                    tr('Cronómetro'),
                    tr('Lower Third'),
                    tr('Títulos'),
                    tr('Plugins'),
                    tr('Herramientas'),
                  ])
                    Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 10,
                        vertical: 6,
                      ),
                      child: Text(label),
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
      TcProductionPanel.tabPlugins => MobilePluginsPanel(
        scenes: widget.state.scenes,
        audio: widget.state.audio.map((a) => a.name).toList(),
      ),
      _ => _buildToolsTab(palette),
    };
  }

  Widget _quickTab(String keyId, String label, IconData icon, int index) =>
      TextButton.icon(
        key: ValueKey('production-quick-$keyId'),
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
              Flexible(
                child: Text(
                  tr('Escenas ({count})', {'count': allScenes.length}),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w800,
                    color: palette.textPrimary,
                  ),
                ),
              ),
              const Spacer(),
              if (widget.onOpenMultiview != null &&
                  !widget.state.pcRemoteMode) ...[
                InkWell(
                  key: const ValueKey('scenes-open-multiview'),
                  borderRadius: BorderRadius.circular(8),
                  onTap: widget.state.connected ? widget.onOpenMultiview : null,
                  child: Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 6,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      color: palette.accent.withValues(alpha: 0.14),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(
                        color: palette.accent.withValues(alpha: 0.45),
                      ),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(
                          Icons.grid_view_rounded,
                          size: 13,
                          color: palette.accent,
                        ),
                        const SizedBox(width: 4),
                        Text(
                          tr('Multiview'),
                          style: TextStyle(
                            fontSize: 10.5,
                            fontWeight: FontWeight.w800,
                            color: palette.accent,
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
                const SizedBox(width: 4),
              ],
              IconButton(
                tooltip: _searchScenes
                    ? tr('Cerrar búsqueda')
                    : tr('Buscar escenas'),
                visualDensity: VisualDensity.compact,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints.tightFor(width: 30, height: 30),
                icon: Icon(
                  _searchScenes ? Icons.search_off_rounded : Icons.search_rounded,
                  size: 18,
                ),
                onPressed: () => setState(() {
                  _searchScenes = !_searchScenes;
                  if (!_searchScenes) {
                    _sceneQuery = '';
                    _sceneSearchCtrl.clear();
                  }
                }),
              ),
              const SizedBox(width: 4),
              Tooltip(
                message: tr('Nueva escena o plantilla'),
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
                      size: 18,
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
                hintText: tr('Buscar escena por nombre'),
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
                        ? tr('Cargando colección de escenas...')
                        : tr('No hay escenas con ese nombre'),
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
                      transitionOverride: widget.state.sceneTransitions[name],
                      onTap: () => widget.onSelectScene(name),
                      onRename: () => widget.onRenameScene(name),
                      onConfigureTransition:
                          widget.onConfigureSceneTransition != null &&
                              !widget.state.pcRemoteMode
                          ? () => widget.onConfigureSceneTransition!(name)
                          : null,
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
                      ? tr('Colección: {name}', {
                          'name': widget.state.sceneCollection,
                        })
                      : tr('Colecciones y plantillas'),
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
  // TAB 1: FUENTES (TC Studio style rows + OBS Groups, properties, filters & crop)
  // ---------------------------------------------------------------------------
  Widget _buildSourcesTab(TcPalette palette) {
    final sources = widget.state.sources;
    final hasAnyGroup = sources.any((s) => s.isGroup);
    final totalCount = sources.fold<int>(
      0,
      (sum, s) => sum + 1 + (s.isGroup ? s.children.length : 0),
    );
    final visibleRows = <ObsSourceItem>[];
    for (int i = sources.length - 1; i >= 0; i--) {
      final top = sources[i];
      visibleRows.add(top);
      if (top.isGroup && !top.groupCollapsed) {
        for (int c = top.children.length - 1; c >= 0; c--) {
          visibleRows.add(top.children[c]);
        }
      }
    }
    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(12, 6, 12, 4),
          child: Row(
            children: [
              Expanded(
                child: Text(
                  tr('Fuentes ({count})', {'count': totalCount}),
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w800,
                    color: palette.textPrimary,
                  ),
                ),
              ),
              if (widget.onCreateGroup != null && !widget.state.pcRemoteMode)
                Padding(
                  padding: const EdgeInsets.only(right: 6),
                  child: Tooltip(
                    message: tr('Crear grupo de fuentes'),
                    child: InkWell(
                      key: const ValueKey('btn-create-source-group'),
                      onTap: widget.state.connected
                          ? widget.onCreateGroup
                          : null,
                      borderRadius: BorderRadius.circular(99),
                      child: Container(
                        decoration: BoxDecoration(
                          shape: BoxShape.circle,
                          color: palette.panelRaised,
                          border: Border.all(
                            color: palette.borderGray,
                          ),
                        ),
                        padding: const EdgeInsets.all(4),
                        child: Icon(
                          Icons.create_new_folder_rounded,
                          size: 18,
                          color: palette.accent,
                        ),
                      ),
                    ),
                  ),
                ),
              Tooltip(
                message: tr('Agregar fuente a la escena'),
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
          child: visibleRows.isEmpty
              ? Center(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        tr('No hay fuentes en esta escena'),
                        style: TextStyle(color: palette.textSecondary),
                      ),
                      const SizedBox(height: 10),
                      TcDarkButton(
                        label: tr('Agregar fuente'),
                        icon: Icons.add_rounded,
                        onPressed:
                            widget.state.connected ? widget.onAddSource : null,
                      ),
                    ],
                  ),
                )
              : ListView.builder(
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  itemCount: visibleRows.length,
                  itemBuilder: (context, i) {
                    final src = visibleRows[i];
                    final isChild = src.parentGroupId > 0;
                    final selected = !isChild && src.id == widget.selectedSourceId;
                    return _ObsSourceRow(
                      source: src,
                      selected: selected,
                      hasAnyGroup: hasAnyGroup,
                      canManageGroups: !widget.state.pcRemoteMode,
                      onTap: () => isChild
                          ? widget.onOpenSourceProperties(src)
                          : widget.onSelectSource(selected ? null : src.id),
                      onToggleGroupCollapsed: src.isGroup &&
                              widget.onToggleGroupCollapsed != null
                          ? () => widget.onToggleGroupCollapsed!(src)
                          : null,
                      onUngroup: src.isGroup && widget.onUngroupSource != null
                          ? () => widget.onUngroupSource!(src)
                          : null,
                      onAddToThisGroup: src.isGroup &&
                              widget.onAddSourceToGroup != null
                          ? () => widget.onAddSourceToGroup!(src)
                          : null,
                      onGroupSingle: !src.isGroup &&
                              !isChild &&
                              widget.onGroupSingleSource != null
                          ? () => widget.onGroupSingleSource!(src)
                          : null,
                      onMoveToGroup: !src.isGroup &&
                              hasAnyGroup &&
                              widget.onMoveSourceToGroup != null
                          ? () => widget.onMoveSourceToGroup!(src)
                          : null,
                      onRemoveFromGroup: isChild &&
                              widget.onRemoveFromGroup != null
                          ? () => widget.onRemoveFromGroup!(src)
                          : null,
                      onRename: widget.onRenameSource != null
                          ? () => widget.onRenameSource!(src)
                          : null,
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
                      tr('Mezcla principal'),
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
              RepaintBoundary(
                child: ValueListenableBuilder<Map<String, ObsAudioLevel>>(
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
                tr('No hay pistas de audio activas'),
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
    return StatefulBuilder(
      builder: (context, setCardState) {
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
                    const SizedBox(height: 3),
                    Wrap(
                      spacing: 5,
                      runSpacing: 4,
                      children: [
                        if (widget.onToggleVocalPro != null)
                          InkWell(
                            key: ValueKey('audio-vocal-pro-${ch.name}'),
                            borderRadius: BorderRadius.circular(6),
                            onTap: () => widget.onToggleVocalPro!(
                              ch.name,
                              !ch.vocalPro,
                            ),
                            child: Container(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 6,
                                vertical: 2,
                              ),
                              decoration: BoxDecoration(
                                color: ch.vocalPro
                                    ? palette.accent.withValues(alpha: 0.22)
                                    : palette.panelBlack,
                                borderRadius: BorderRadius.circular(6),
                                border: Border.all(
                                  color: ch.vocalPro
                                      ? palette.accent
                                      : palette.borderGray,
                                ),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Icon(
                                    Icons.graphic_eq_rounded,
                                    size: 11,
                                    color: ch.vocalPro
                                        ? palette.accent
                                        : palette.textSecondary,
                                  ),
                                  const SizedBox(width: 3),
                                  Text(
                                    tr('VOZ PRO'),
                                    style: TextStyle(
                                      fontSize: 9,
                                      fontWeight: FontWeight.w900,
                                      color: ch.vocalPro
                                          ? palette.accent
                                          : palette.textSecondary,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        if (widget.onToggleDucking != null &&
                            !widget.state.pcRemoteMode)
                          InkWell(
                            key: ValueKey('audio-ducking-${ch.name}'),
                            borderRadius: BorderRadius.circular(6),
                            onTap: () =>
                                widget.onToggleDucking!(ch, !ch.ducking),
                            onLongPress: widget.onConfigureDucking != null
                                ? () => widget.onConfigureDucking!(ch)
                                : null,
                            child: Container(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 6,
                                vertical: 2,
                              ),
                              decoration: BoxDecoration(
                                color: ch.ducking
                                    ? palette.statusReady.withValues(
                                        alpha: 0.22,
                                      )
                                    : palette.panelBlack,
                                borderRadius: BorderRadius.circular(6),
                                border: Border.all(
                                  color: ch.ducking
                                      ? palette.statusReady
                                      : palette.borderGray,
                                ),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Icon(
                                    Icons.record_voice_over_rounded,
                                    size: 11,
                                    color: ch.ducking
                                        ? palette.statusReady
                                        : palette.textSecondary,
                                  ),
                                  const SizedBox(width: 3),
                                  Text(
                                    ch.ducking && ch.duckingSource.isNotEmpty
                                        ? tr('DUCKING · {source}', {
                                            'source': ch.duckingSource,
                                          })
                                        : tr('DUCKING'),
                                    style: TextStyle(
                                      fontSize: 9,
                                      fontWeight: FontWeight.w900,
                                      color: ch.ducking
                                          ? palette.statusReady
                                          : palette.textSecondary,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        InkWell(
                          borderRadius: BorderRadius.circular(6),
                          onTap: () => widget.onOpenAdvancedAudio(ch),
                          child: Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 6,
                              vertical: 2,
                            ),
                            decoration: BoxDecoration(
                              color: ch.syncOffsetMs != 0
                                  ? palette.statusWarn.withValues(alpha: 0.18)
                                  : palette.panelBlack,
                              borderRadius: BorderRadius.circular(6),
                              border: Border.all(
                                color: ch.syncOffsetMs != 0
                                    ? palette.statusWarn
                                    : palette.borderGray,
                              ),
                            ),
                            child: Text(
                              ch.syncOffsetMs == 0
                                  ? tr('Sync 0ms')
                                  : tr('Sync {offset}ms', {
                                      'offset':
                                          '${ch.syncOffsetMs > 0 ? '+' : ''}${ch.syncOffsetMs}',
                                    }),
                              style: TextStyle(
                                fontSize: 9,
                                fontWeight: FontWeight.w800,
                                color: ch.syncOffsetMs != 0
                                    ? palette.statusWarn
                                    : palette.textSecondary,
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                tooltip: tr(
                  'Audio avanzado (Monitor / Sync / Balance / Pistas)',
                ),
                onPressed: () => widget.onOpenAdvancedAudio(ch),
                icon: Icon(
                  Icons.tune_rounded,
                  size: 17,
                  color: palette.textSecondary,
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                tooltip: tr('Filtros de audio'),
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
                        ch.muted ? tr('MUTE') : '${(vol * 100).round()}%',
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
            onChanged: (v) {
              widget.draggingVolumes[ch.name] = v;
              setCardState(() {});
              widget.onVolumeChanged(ch.name, v);
            },
            onChangeEnd: (v) {
              widget.draggingVolumes.remove(ch.name);
              setCardState(() {});
              widget.onVolumeChangeEnd(ch.name, v);
            },
          ),
        ],
      ),
    );
      },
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
              label: tr('Sin asignar'),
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
          title: tr('Moscas globales (Downstream Keyer)'),
          children: [
            Text(
              tr(
                'Se muestran siempre encima de cualquier escena y se sincronizan con Escritorio.',
              ),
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
                            slot.assigned
                                ? slot.label
                                : tr('Mosca {index} · Vacía', {
                                    'index': slot.index + 1,
                                  }),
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
                                ? (slot.visible
                                      ? tr('En Programa')
                                      : tr('Oculta'))
                                : tr(
                                    'Toca Configurar para asignar imagen, video o fuente',
                                  ),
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
                      tooltip: tr('Configurar Mosca {index}', {
                        'index': slot.index + 1,
                      }),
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
          title: tr('Transición de escena activa'),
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
                        ? tr(widget.state.transitionName)
                        : tr('{name} · {duration} ms', {
                            'name': tr(widget.state.transitionName),
                            'duration': widget.state.transitionDuration,
                          }),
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
              label: tr('Cambiar transición (Fundido, Move, Stinger...)'),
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
    final gestures = [
      ('wave', tr('Saludar'), Icons.waving_hand_rounded),
      ('happy', tr('Feliz'), Icons.sentiment_very_satisfied_rounded),
      ('peace', tr('Victoria'), Icons.emoji_emotions_rounded),
      ('clap', tr('Aplaudir'), Icons.celebration_rounded),
      ('think', tr('Pensar'), Icons.psychology_rounded),
      ('dance', tr('Bailar'), Icons.music_note_rounded),
    ];
    final exprs = [
      ('happy', tr('Brillos')),
      ('star', tr('Estrellas')),
      ('gloom', tr('Gloom')),
      ('cry', tr('Lágrimas')),
      ('coat', tr('Capa')),
    ];
    final framings = [
      ('full', tr('Completo')),
      ('bust', tr('Busto')),
      ('closeup', tr('Primer Plano')),
    ];

    return ListView(
      padding: const EdgeInsets.all(10),
      children: [
        TcSettingsSection(
          title: tr('Gestos rápidos (1 toque)'),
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
          title: tr('Expresiones Live2D (Toggle)'),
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
                  label: Text(tr('Neutral')),
                  onPressed: widget.onResetVtuber,
                ),
              ],
            ),
          ],
        ),
        TcSettingsSection(
          title: tr('Encuadre de cámara VTuber'),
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
              label: tr('Importar Live2D Cubism Core (.js)'),
              icon: Icons.upload_file_rounded,
              onPressed: widget.onPickCubismCore,
            ),
          ],
        ),
      ],
    );
  }

  // ---------------------------------------------------------------------------
  // TAB 13: HERRAMIENTAS DE PRODUCCIÓN (Diagnóstico, Replay/ISO, SRT/NDI/HDMI, PTZ)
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
                  label: tr('Rendimiento y perfilador'),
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
}

class _ObsSceneCard extends StatelessWidget {
  const _ObsSceneCard({
    required this.name,
    required this.number,
    required this.isProgram,
    required this.isPreview,
    required this.canDelete,
    this.transitionOverride,
    required this.onTap,
    required this.onRename,
    this.onConfigureTransition,
    required this.onDelete,
  });

  final String name;
  final int number;
  final bool isProgram;
  final bool isPreview;
  final bool canDelete;
  final ObsSceneTransitionOverride? transitionOverride;
  final VoidCallback onTap;
  final VoidCallback onRename;
  final VoidCallback? onConfigureTransition;
  final VoidCallback onDelete;

  static String _shortTransitionLabel(ObsSceneTransitionOverride ov) {
    final label = switch (ov.id) {
      'cut_transition' => tr('Corte'),
      'fade_transition' => tr('Fundido'),
      'android_move_transition' => tr('Move'),
      'obs_stinger_transition' => tr('Stinger'),
      'swipe_transition' => tr('Deslizar'),
      'slide_transition' => tr('Diapositiva'),
      'fade_to_color_transition' => tr('Color'),
      'wipe_transition' => tr('Wipe'),
      _ => ov.id,
    };
    return ov.id == 'cut_transition' ? label : '$label ${ov.duration}ms';
  }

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
                      Wrap(
                        spacing: 6,
                        runSpacing: 2,
                        crossAxisAlignment: WrapCrossAlignment.center,
                        children: [
                          if (isPreview)
                            Text(
                              tr('PREVIEW'),
                              style: TextStyle(
                                fontSize: 9,
                                fontWeight: FontWeight.w800,
                                color: palette.statusReady,
                              ),
                            ),
                          if (isProgram)
                            Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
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
                                  tr('PROGRAM'),
                                  style: TextStyle(
                                    fontSize: 9,
                                    fontWeight: FontWeight.w800,
                                    color: palette.liveRed,
                                  ),
                                ),
                              ],
                            ),
                          if (transitionOverride != null)
                            Container(
                              key: ValueKey('scene-transition-badge-$name'),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 5,
                                vertical: 1,
                              ),
                              decoration: BoxDecoration(
                                color: palette.accent.withValues(alpha: 0.16),
                                borderRadius: BorderRadius.circular(4),
                                border: Border.all(
                                  color: palette.accent.withValues(alpha: 0.5),
                                ),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Icon(
                                    Icons.auto_awesome_motion_rounded,
                                    size: 10,
                                    color: palette.accent,
                                  ),
                                  const SizedBox(width: 3),
                                  Text(
                                    _shortTransitionLabel(transitionOverride!),
                                    style: TextStyle(
                                      fontSize: 8.5,
                                      fontWeight: FontWeight.w800,
                                      color: palette.accent,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          if (!isProgram &&
                              !isPreview &&
                              transitionOverride == null)
                            Text(
                              tr('Toca para activar'),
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
                  key: ValueKey('scene-menu-$name'),
                  tooltip: tr('Opciones de escena'),
                  icon: const Icon(Icons.more_vert_rounded, size: 18),
                  onSelected: (cmd) {
                    if (cmd == 'transition') onConfigureTransition?.call();
                    if (cmd == 'rename') onRename();
                    if (cmd == 'delete') onDelete();
                  },
                  itemBuilder: (_) => [
                    if (onConfigureTransition != null)
                      PopupMenuItem(
                        value: 'transition',
                        child: Row(
                          children: [
                            Icon(
                              Icons.auto_awesome_motion_rounded,
                              size: 16,
                              color: palette.accent,
                            ),
                            const SizedBox(width: 8),
                            Text(tr('Transición de esta escena')),
                          ],
                        ),
                      ),
                    PopupMenuItem(
                      value: 'rename',
                      child: Text(tr('Renombrar')),
                    ),
                    if (canDelete)
                      PopupMenuItem(
                        value: 'delete',
                        child: Text(
                          tr('Eliminar'),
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
    required this.hasAnyGroup,
    required this.canManageGroups,
    required this.onTap,
    this.onToggleGroupCollapsed,
    this.onUngroup,
    this.onAddToThisGroup,
    this.onGroupSingle,
    this.onMoveToGroup,
    this.onRemoveFromGroup,
    this.onRename,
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
  final bool hasAnyGroup;
  final bool canManageGroups;
  final VoidCallback onTap;
  final VoidCallback? onToggleGroupCollapsed;
  final VoidCallback? onUngroup;
  final VoidCallback? onAddToThisGroup;
  final VoidCallback? onGroupSingle;
  final VoidCallback? onMoveToGroup;
  final VoidCallback? onRemoveFromGroup;
  final VoidCallback? onRename;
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
    final isChild = source.parentGroupId > 0;
    final isGroup = source.isGroup;
    return Padding(
      padding: EdgeInsets.only(left: isChild ? 16 : 0, bottom: 4),
      child: DecoratedBox(
        decoration: BoxDecoration(
          gradient: LinearGradient(
            colors: selected
                ? [
                    palette.accent.withValues(alpha: 0.22),
                    palette.accent.withValues(alpha: 0.08),
                  ]
                : isGroup
                ? [
                    palette.accent.withValues(alpha: 0.12),
                    palette.panelRaised.withValues(alpha: 0.96),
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
                : isChild
                ? palette.accent.withValues(alpha: 0.35)
                : isGroup
                ? palette.accent.withValues(alpha: 0.45)
                : palette.borderGray,
          ),
        ),
        child: Material(
          color: Colors.transparent,
          borderRadius: BorderRadius.circular(10),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 5),
            child: Row(
              children: [
                if (isGroup)
                  InkResponse(
                    key: ValueKey('group-toggle-${source.id}'),
                    onTap: onToggleGroupCollapsed,
                    radius: 18,
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 3,
                        vertical: 4,
                      ),
                      child: Icon(
                        source.groupCollapsed
                            ? Icons.chevron_right_rounded
                            : Icons.expand_more_rounded,
                        size: 18,
                        color: palette.textPrimary,
                      ),
                    ),
                  ),
                Expanded(
                  child: InkWell(
                    onTap: onTap,
                    onDoubleTap: isGroup ? onToggleGroupCollapsed : onProperties,
                    borderRadius: BorderRadius.circular(6),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 2,
                        vertical: 2,
                      ),
                      child: Row(
                        children: [
                          if (isGroup)
                            Padding(
                              padding: const EdgeInsets.only(right: 6),
                              child: Icon(
                                source.groupCollapsed
                                    ? Icons.folder_rounded
                                    : Icons.folder_open_rounded,
                                size: 17,
                                color: palette.accent,
                              ),
                            )
                          else if (isChild)
                            Padding(
                              padding: const EdgeInsets.only(right: 5),
                              child: Icon(
                                Icons.subdirectory_arrow_right_rounded,
                                size: 14,
                                color: palette.accent.withValues(alpha: 0.8),
                              ),
                            ),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  isGroup
                                      ? '${source.name} (${source.children.length})'
                                      : source.name,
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
                                if (isGroup)
                                  Text(
                                    source.groupCollapsed
                                        ? tr('Grupo · contraído')
                                        : tr('Grupo'),
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                    style: TextStyle(
                                      fontSize: 9,
                                      color: palette.accent.withValues(
                                        alpha: 0.9,
                                      ),
                                    ),
                                  )
                                else if (source.kind.isNotEmpty)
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
                        ],
                      ),
                    ),
                  ),
                ),
                if (!isGroup)
                  _miniIcon(
                    tooltip: tr('Propiedades'),
                    icon: Icons.tune_rounded,
                    color: palette.accent,
                    onTap: onProperties,
                  ),
                _miniIcon(
                  tooltip: tr('Filtros'),
                  icon: Icons.auto_fix_high_rounded,
                  color: palette.accent,
                  onTap: onFilters,
                ),
                _miniIcon(
                  tooltip: source.visible ? tr('Ocultar') : tr('Mostrar'),
                  icon: source.visible
                      ? Icons.visibility_rounded
                      : Icons.visibility_off_rounded,
                  color: source.visible
                      ? palette.statusReady
                      : palette.textSecondary,
                  onTap: onToggleVisible,
                ),
                PopupMenuButton<String>(
                    tooltip: tr('Más acciones'),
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
                        case 'add_to_this_group':
                          onAddToThisGroup?.call();
                        case 'group_single':
                          onGroupSingle?.call();
                        case 'move_to_group':
                          onMoveToGroup?.call();
                        case 'remove_from_group':
                          onRemoveFromGroup?.call();
                        case 'ungroup':
                          onUngroup?.call();
                        case 'rename':
                          onRename?.call();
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
                      if (canManageGroups && isGroup && onAddToThisGroup != null)
                        PopupMenuItem(
                          value: 'add_to_this_group',
                          child: Text(tr('Meter fuentes en este grupo…')),
                        ),
                      if (canManageGroups && !isGroup && !isChild && onGroupSingle != null)
                        PopupMenuItem(
                          value: 'group_single',
                          child: Text(tr('Agrupar en nuevo grupo…')),
                        ),
                      if (canManageGroups && !isGroup && hasAnyGroup && onMoveToGroup != null)
                        PopupMenuItem(
                          value: 'move_to_group',
                          child: Text(tr('Mover a grupo…')),
                        ),
                      if (canManageGroups && isChild && onRemoveFromGroup != null)
                        PopupMenuItem(
                          value: 'remove_from_group',
                          child: Text(tr('Sacar del grupo')),
                        ),
                      if (canManageGroups && isGroup && onUngroup != null)
                        PopupMenuItem(
                          value: 'ungroup',
                          child: Text(
                            tr('Desagrupar'),
                            style: TextStyle(color: palette.accent),
                          ),
                        ),
                      if (canManageGroups && onRename != null)
                        PopupMenuItem(
                          value: 'rename',
                          child: Text(
                            isGroup ? tr('Renombrar grupo') : tr('Renombrar'),
                          ),
                        ),
                      PopupMenuItem(
                        value: 'transform',
                        child: Text(tr('Transformar / Recortar')),
                      ),
                      PopupMenuItem(
                        value: 'lock',
                        child: Text(
                          source.locked
                              ? tr('Desbloquear')
                              : tr('Bloquear posición'),
                        ),
                      ),
                      PopupMenuItem(
                        value: 'up',
                        child: Text(tr('Subir capa')),
                      ),
                      PopupMenuItem(
                        value: 'down',
                        child: Text(tr('Bajar capa')),
                      ),
                      PopupMenuItem(
                        value: 'fit',
                        child: Text(tr('Ajustar a la pantalla')),
                      ),
                      PopupMenuItem(
                        value: 'remove',
                        child: Text(
                          isGroup
                              ? tr('Eliminar grupo')
                              : tr('Quitar de la escena'),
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
