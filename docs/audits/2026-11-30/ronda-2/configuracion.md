# Ronda 2 EGM — verificación de las correcciones

- Fecha: 30 de noviembre de 2026, America/Asuncion.
- Autorización: el usuario pidió repetir la revisión tras aplicar las ocho correcciones de ronda 1.
- TargetFile: `docs/audits/2026-11-30/remediacion.md`, full file.
- SemanticTarget: `full file`; el número de líneas se registra en `fuentes-inicio.json`.
- Revisores nuevos: `codebase_details`, `design_critic`, `zoom_out`, direct dispatch con `fork_turns: "none"`.
- Paquete EGM: `out/audit-egm-tool-2026-11-30`, revisión `46933754e63c0424daa9c270d7e0734245d79560`.
- Standards: `docs/audits/2026-11-30/criterios.md` para todos; `resources/document_standards/zoom-out-standard.md` del paquete para Zoom Out.

## GoldfishContext

Se autoriza leer README, Arquitectura, Dependencias, Plataformas Móviles, locks y manifiestos, `android/app/src/`, `flutter_ui/lib/`, pubspec/lock, `scripts/`, `patches/obs-studio/`, el árbol derivado `out/src/obs-studio/` y la evidencia explícitamente enlazada por `remediacion.md` dentro de `docs/audits/2026-11-30/`. Seguir referencias a fuentes del proyecto y a `upstream/obs-studio/` está permitido. Las fuentes actuales deben prevalecer sobre informes anteriores.

No se transmiten turnos ni razonamientos del padre; no consultar memoria, rollouts o chats. Cada revisor debe confirmar lectura de persona, target y estándares, y describir fuentes inspeccionadas y límites. La exclusión de instrucciones del anfitrión no se da por demostrada.

Revisores solo de lectura: no compilar, escribir ni corregir. El orquestador repetirá por separado la reproducción de parches y la regresión en una aplicación Android aislada. Se conservarán los resultados de ambas rondas.

## Criterio de evaluación

Comprobar la garantía causal de cada corrección, su integración con los llamadores reales y sus rutas de error. Si reaparece un hallazgo corregido, se reabre. No aceptar un PASS de fixture como prueba de todas las rutas de producto. Distinguir defecto confirmado, riesgo sin reproducir y límite ya declarado; no convertir cada límite explícito en un fallo nuevo por sí solo.

No se ejecutan rondas sucesivas automáticamente. La ronda solo cuenta como limpia si todos los revisores completan y no quedan Blocker/Major sin resolver según el resultado de revisión previo a cambios de esta ronda. Dos rondas consecutivas limpias son necesarias para convergencia EGM.
