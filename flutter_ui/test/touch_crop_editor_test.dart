import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:obs_flutter_ui/services/obs_bridge.dart';
import 'package:obs_flutter_ui/theme/obs_theme.dart';
import 'package:obs_flutter_ui/widgets/touch_crop_editor.dart';

class CropBridge extends ObsBridge {
  final calls = <Map<String, dynamic>>[];
  Completer<void>? hold;
  int active = 0;
  int maxActive = 0;
  bool ok = true;

  @override
  Future<Map<String, dynamic>> sceneSourceAction(
    Map<String, dynamic> payload,
  ) async {
    calls.add(Map.of(payload));
    active++;
    if (active > maxActive) maxActive = active;
    final wait = hold;
    hold = null;
    if (wait != null) await wait.future;
    active--;
    return {'ok': ok};
  }
}

const source = ObsSourceItem(
  id: 7,
  name: 'Cámara',
  visible: true,
  srcW: 1920,
  srcH: 1080,
  cropLeft: 1200,
  cropRight: 200,
  cropTop: 50,
  cropBottom: 30,
  rot: 37,
  posX: 80,
  posY: 90,
  scaleX: 0.5,
);

Future<void> open(
  WidgetTester tester,
  CropBridge bridge, {
  ObsSourceItem item = source,
  double textScale = 1,
}) async {
  await tester.pumpWidget(
    MaterialApp(
      theme: kObsThemes.first.toMaterialTheme(),
      builder: (context, child) => MediaQuery(
        data: MediaQuery.of(
          context,
        ).copyWith(textScaler: TextScaler.linear(textScale)),
        child: child!,
      ),
      home: Scaffold(
        body: Builder(
          builder: (context) => TextButton(
            onPressed: () => showTouchCropEditor(
              context: context,
              bridge: bridge,
              palette: kObsThemes.first,
              source: item,
              scene: 'Vista previa',
              onUpdated: () async {},
            ),
            child: const Text('Abrir'),
          ),
        ),
      ),
    ),
  );
  await tester.tap(find.text('Abrir'));
  await tester.pumpAndSettle();
}

void main() {
  testWidgets(
    'large existing crops survive opening; both edges leave one pixel',
    (tester) async {
      final bridge = CropBridge();
      await open(tester, bridge);
      expect(find.text('Izquierda: 1200 px'), findsOneWidget);
      expect(tester.widget<Slider>(find.byType(Slider).first).max, 1719);
      await tester.tap(find.byType(DropdownButtonFormField<int>));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Derecha').last);
      await tester.pumpAndSettle();
      expect(tester.widget<Slider>(find.byType(Slider).first).max, 719);
      await tester.tap(find.text('Listo'));
      await tester.pumpAndSettle();
      expect(bridge.calls.last['cropLeft'], 1200);
      expect(bridge.calls.last['cropRight'], 200);
      expect(bridge.calls.last['scene'], 'Vista previa');
      expect(bridge.calls.last['save'], true);
    },
  );

  testWidgets('touch buttons adjust one or ten pixels', (tester) async {
    final bridge = CropBridge();
    await open(tester, bridge);
    await tester.tap(find.byTooltip('Aumentar Izquierda'));
    await tester.pump();
    expect(bridge.calls.last['cropLeft'], 1201);
    await tester.tap(find.text('Paso: 1 px'));
    await tester.pump();
    await tester.tap(find.byTooltip('Aumentar Izquierda'));
    await tester.pump();
    expect(bridge.calls.last['cropLeft'], 1211);
    expect(bridge.calls.last.containsKey('posX'), false);
    expect(bridge.calls.last.containsKey('scaleX'), false);
  });

  testWidgets('fast slider updates and Back commit latest crop in order', (
    tester,
  ) async {
    final bridge = CropBridge();
    await open(tester, bridge);
    final gate = Completer<void>();
    bridge.hold = gate;
    final slider = tester.widget<Slider>(find.byType(Slider).first);
    slider.onChanged!(1300);
    slider.onChanged!(1400);
    slider.onChangeEnd!(1400);
    await tester.pump();
    await tester.binding.handlePopRoute();
    await tester.pump();
    expect(bridge.calls.length, 1);
    gate.complete();
    await tester.pumpAndSettle();
    expect(bridge.maxActive, 1);
    expect(bridge.calls.last['cropLeft'], 1400);
    expect(bridge.calls.last['save'], true);
    expect(find.text('Recortar · Cámara'), findsNothing);
  });

  testWidgets('remove crop keeps rotation; revert restores opening values', (
    tester,
  ) async {
    final bridge = CropBridge();
    await open(tester, bridge);
    await tester.tap(find.text('Quitar recorte'));
    await tester.pump();
    expect(bridge.calls.last['cropLeft'], 0);
    expect(bridge.calls.last['cropBottom'], 0);
    expect(bridge.calls.last.containsKey('rot'), false);
    await tester.tap(find.text('Volver al inicial'));
    await tester.pump();
    expect(bridge.calls.last['cropLeft'], 1200);
    expect(bridge.calls.last['cropBottom'], 30);
  });

  testWidgets('locked and dimensionless sources are never edited', (
    tester,
  ) async {
    final bridge = CropBridge();
    await open(
      tester,
      bridge,
      item: const ObsSourceItem(
        id: 1,
        name: 'Bloqueada',
        visible: true,
        locked: true,
        srcW: 100,
        srcH: 100,
      ),
    );
    expect(find.byType(Slider), findsNothing);
    await tester.tap(find.text('Listo'));
    await tester.pumpAndSettle();
    expect(bridge.calls, isEmpty);
    await open(
      tester,
      bridge,
      item: const ObsSourceItem(id: 2, name: 'Audio', visible: true),
    );
    expect(find.byType(Slider), findsNothing);
    await tester.tap(find.text('Listo'));
    await tester.pumpAndSettle();
    expect(bridge.calls, isEmpty);
  });

  for (final scale in [1.0, 1.3]) {
    for (final size in [const Size(320, 640), const Size(780, 360)]) {
      testWidgets('touch layout fits $size at $scale', (tester) async {
        tester.view.physicalSize = size;
        tester.view.devicePixelRatio = 1;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);
        await open(tester, CropBridge(), textScale: scale);
        expect(tester.takeException(), isNull);
        expect(find.text('Listo').hitTestable(), findsOneWidget);
        final preview = tester.getRect(find.byKey(const Key('cropPreview')));
        final controls = tester.getRect(find.byKey(const Key('cropControls')));
        expect(preview.width, greaterThan(0));
        expect(preview.height, greaterThan(0));
        expect(preview.overlaps(controls), false);
        expect(find.text('Quitar recorte').hitTestable(), findsOneWidget);
        expect(find.text('Paso: 1 px').hitTestable(), findsOneWidget);
        expect(
          find.byTooltip('Aumentar Izquierda').hitTestable(),
          findsOneWidget,
        );
        expect(find.text('Volver al inicial').hitTestable(), findsOneWidget);
      });
    }
  }
}
