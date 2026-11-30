# Dictámenes Goldfish — ronda final (3)

Los tres revisores se lanzaron en contextos nuevos con `fork_turns: "none"`. Revisaron en modo lectura. Confirmaron lectura de sus personas, del snapshot completo de 84 líneas y de todos los estándares asignados. No compilaron ni ejecutaron pruebas. La revisión del código cubrió funciones y recorridos relevantes; no pretende lectura línea por línea de cada fuente extensa.

## codebase_details — completed

**Resultado:** sin hallazgos accionables.

Confirmó que el loader y el saver Flutter tratan `sources` y `groups` según el contrato Qt y contrastó el fixture/evidencia. Confirmó mutex de error RTMP, ruta del callback, conteos efectivos de ambos logs de barrera, y revisó rutas pertinentes de Preview/reconfiguración, ISO/replay, cambio de modo, servicio y fingerprint.

**Límites:** no revisó todas las líneas de los archivos C++ extensos; examinó símbolos y rangos relevantes. Sin servidor RTMP real, ThreadSanitizer ni alternancia completa de pantallas Qt↔Flutter.

## design_critic — completed

### design_critic-3-1 — Major — La reserva de cambio de interfaz deja iniciar una exportación concurrente

- **Alcance congelado:** `target-revisado.md:11,54`.
- **Observación:** `ObsHost.reserveUiSwitch()` verifica `sRecordingExports == 0` y reserva el cambio bajo `UI_SWITCH_LOCK`. Sin embargo, `recordingExportStarted()` incrementa el contador aun con la reserva activa. `switchUiProcess()` vuelve a mirar el contador bajo el lock, pero lo libera antes de crear/lanzar `ModeSwitchActivity`; esa actividad mata luego el PID anterior.
- **Cadena causal:** una finalización nativa puede invocar `QtObsActivity.onRecordingFinished()` después de la última lectura del contador. Ese callback inicia una copia SAF o MediaStore en un worker del proceso anterior. Si el proceso de cambio mata ese PID antes de que el worker termine, la copia pública queda incompleta. El original se elimina solo tras una copia completa; por eso no se afirma pérdida del archivo fuente.
- **Recomendación:** coordinar admisión de exportaciones y handoff con un único protocolo que impida que un callback empiece después del cierre de la puerta, o cancele el cambio y drene cualquier exportación nueva antes de matar el proceso. Añadir prueba concurrente en la ventana entre la última comprobación y el handoff.
- **Evidencia inspeccionada:** `ObsHost.java:39–57,146–163`; `QtObsActivity.java:672–799,1242–1284`; `ModeSwitchActivity.java:40–47`; ruta JNI `obs-session.cpp:326–364,459–460`; regresión `EgmRegressionActivity.java:47–51`.
- **Límites:** defecto inferido del interleaving estático, no reproducido en un dispositivo durante esta revisión. El fixture actual solo cubre la exportación ya contabilizada antes de reservar; no ejecuta una copia SAF/MediaStore real.

No encontró que reaparecieran los hallazgos previos de grupos o RTMP en las rutas que inspeccionó.

## zoom_out — completed

**Resultado:** sin hallazgos accionables.

Confirmó que la persistencia `sources`/`groups` concuerda con Qt/libobs y que las rutas examinadas de los accesores RTMP usan mutex. Revisó `OBSBasic::Save/LoadData`, el manejo de grupos de `obs-scene.c`, las rutas de stop en libobs/RTMP, el harness de grupos y evidencia.

**Límites:** revisó en contexto las fuentes largas de engine, output y RTMP; no ejecutó pruebas ni builds. Sin GUI completa, sesión RTMP real ni validación en varios dispositivos.

## Aislamiento y completitud

Los dictámenes no contienen el marcador de control que permaneció únicamente en el contexto padre. Los tres revisores completaron; ninguno figura como `not run`. El fingerprint final registra cero cambios en los 155 archivos fuente y el target vivo sigue coincidiendo con el snapshot congelado (`fuentes-inicio.json`, `fuentes-fin.json`).
