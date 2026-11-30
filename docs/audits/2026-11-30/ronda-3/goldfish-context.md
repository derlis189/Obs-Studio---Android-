# GoldfishContext — ronda 3

Leer los archivos enumerados, además del target congelado, persona y estándar asignados a cada revisor. Usar rutas actuales como fuente de verdad.

## Objetivo y contrato documentado

- `README.md`
- `docs/ARQUITECTURA.md`
- `docs/DEPENDENCIAS.md`
- `docs/PLATAFORMAS-MOVILES.md`
- `docs/audits/2026-11-30/criterios.md`
- `docs/audits/2026-11-30/remediacion.md` (snapshot entregado por separado)

## Implementación y regresión actuales

- `android/app/src/main/cpp/obs-flutter-engine.cpp`
- `android/app/src/main/cpp/obs-flutter-studio-ops.cpp`
- `android/app/src/debug/cpp/egm-regression.cpp`
- `android/app/src/debug/java/org/obsandroid/port/EgmRegressionActivity.java`
- `scripts/test-egm-device.ps1`
- `scripts/build-apk.ps1`

## Contrato Qt/libobs y RTMP

- `out/src/obs-studio/frontend/widgets/OBSBasic_SceneCollections.cpp`
- `out/src/obs-studio/libobs/obs-scene.c`
- `out/src/obs-studio/libobs/obs-output.c`
- `out/src/obs-studio/libobs/callback/signal.c`
- `out/src/obs-studio/plugins/obs-outputs/rtmp-stream.c`
- `out/src/obs-studio/plugins/obs-outputs/rtmp-stream.h`
- `patches/obs-studio/0015-android-egm-ui-switch-drain.patch`

## Evidencia e historial

- `docs/audits/2026-11-30/ronda-2/goldfish_review_report.md`
- `docs/audits/2026-11-30/ronda-2/device-regression-fixed.json`
- `docs/audits/2026-11-30/ronda-2/group-contract.c`
- `docs/audits/2026-11-30/ronda-2/group-contract.log`
- `docs/audits/2026-11-30/session-gate-original-result.log`
- `docs/audits/2026-11-30/ronda-2/session-gate-result.log`
- `docs/audits/2026-11-30/artefacto.json`
- `docs/audits/2026-11-30/ronda-2/final-gradle-build.log`
