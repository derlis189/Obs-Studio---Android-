# Goldfish Annotated Review Report — ronda 2

**Status: resolved.** Las tres correcciones aprobadas se aplicaron y validaron; la revisión original continúa no limpia y falta otra ronda EGM para evaluar convergencia.

**Fecha:** 30 de noviembre de 2026, America/Asuncion.\
**Target:** `docs/audits/2026-11-30/remediacion.md`, full file, líneas 1–68; copia exacta en `target-revisado.md`.\
**Base Git:** `711c1456a24b8e2149ba59f6a4258bc9d97ebf22` más las correcciones locales aceptadas.\
**Estado de la revisión:** completada y **no limpia** (1 Blocker, 1 Major, 1 Nit); sigue **sin convergencia EGM**. El código no se modificó durante la ejecución de la revisión. En la actualización posterior del 30 de noviembre, el usuario aprobó las tres correcciones; ya están implementadas y la regresión de dispositivo pasó. Hace falta otra revisión EGM para evaluar si el checkpoint converge.

## Resultado de la auditoría EGM

Tres revisores nuevos completaron: **3 hallazgos únicos: 1 Blocker, 1 Major y 1 Nit**. No hubo revisores fallidos, reintentos ni hallazgos duplicados. Se conservan las severidades devueltas; los tres se clasifican **PROPOSE FIX**. No hay CONTEST, ESCALATE o DECLINE.

EGM-04 se **reabre para colecciones con grupos**: el helper unificado funciona, pero carga y guarda un contrato de colección incompleto. La carrera RTMP es un defecto adicional encontrado ahora; el callback ya estaba sin sincronización en el HEAD anterior, por lo que no se atribuye a la remediación. Los hallazgos de deadlock de Preview y drenaje ISO de ronda 1 no se reabren con la evidencia inspeccionada.

La ronda 1 tenía problemas pendientes al finalizar su revisión y esta ronda tiene Blocker/Major pendientes: **cero rondas consecutivas limpias**. Los PASS de los fixtures no sustituyen el resultado de la revisión ni cubren todos los casos de producto.

## Método

Se reutilizó el paquete oficial EGM `46933754e63c0424daa9c270d7e0734245d79560` y la configuración de `configuracion.md`. Direct dispatch de `codebase_details`, `design_critic`, `zoom_out` con `fork_turns: "none"`. Los tres confirmaron lectura completa de persona, target, estándares y GoldfishContext; sus informes, límites y hallazgos están en `revisores.md`. No se pasó el historial del padre ni se consultó memoria para completar el contexto del documento. La exclusión de instrucciones del anfitrión no se da por demostrada.

El Elefante contrastó fuentes, ejecutó las comprobaciones siguientes y conservó fingerprints de **155 archivos** en `fuentes-inicio.json`; no cambiaron durante la revisión. Los informes históricos siguen disponibles. El ensayo de grupos se creó fuera del código de la aplicación y no modifica colecciones del usuario.

## Reproducción de fuentes

**PASS repetido:** aplicar secuencialmente los 15 parches con `git apply --check`/`git apply` en otra copia local del OBS fijado. Coincidieron **111/111 hashes LF**, tanto en esa copia como en el árbol derivado actual. Evidencia: `reproducibilidad.json`. No se reconstruyeron todas las dependencias ni se repitió una compilación completa del APK, porque las fuentes permanecieron iguales.

## Regresión repetida en Samsung

**PASS repetido:** `test-egm-device.ps1` por ADB USB, en aplicación aislada `org.obsandroid.port.egmtest`, Samsung SM-S931B API 37 (serial omitido). Run ID **`b043f1a61e8a4452b65bd8f46c2e1022`**, evidencia `device-regression.json` y `regresion-repetida.log`.

Se compararon las bibliotecas **JNI, libobs y Qt** entre APK de diagnóstico y APK entregado: son idénticas (`binarios-comparados.json`). La prueba vuelve a comprobar Preview/reset, persistencia del fixture simple, audio entre colecciones, campos de servicio, barreras ISO, salida local y reserva Java de exportación. No registra cámara/micrófono ni inicia salida de red. No incluye grupos Qt ni fallos RTMP; por ello no contradice los hallazgos de esta ronda.

**PASS repetido de barrera:** `test-session-gate-device.ps1`, **2.490 aceptados + 57.510 rechazados = 60.000 intentos**. La evidencia efectiva de `Invoke-Recorded` está en `session-gate-result.log`; `session-gate.log` conserva solamente la salida capturada del wrapper.

## Análisis Dart y verificación de cambios

**PASS:** `flutter analyze --no-pub`, ejecutado desde la raíz del port, terminó sin problemas en 34,3 s (`flutter-analyze.log`). Esto es análisis estático, no prueba visual o de red. `git diff --check` pasó con la configuración normal del repositorio.

## Ensayo adicional del contrato de grupos

Se compiló un pequeño ejecutable ARM64 contra **el libobs actual** y se ejecutó en el Samsung, con datos sintéticos y tres procesos independientes: crear colección, cargar como Flutter, cargar como control Qt. Fuente reproducible: `group-contract.c`; log íntegro: `group-contract.log`.

```text
GROUP_FIXTURE_CREATED group_reference=present groups_array=1
GROUP_CONTRACT_REPRO group_found=0 resaved_program_items=0 groups_array=1
GROUP_CONTRACT_CONTROL group_found=1 resaved_program_items=2 groups_array=1
```

La carga `sources` deja la escena sin grupo y su serialización sin items; la carga `sources + groups` conserva la referencia (incluye el item de grupo y su backup en el serializado). No se observó una pérdida de colección del usuario ni se ejecutó la interfaz completa: el ensayo confirma el contrato causal de libobs usado por los loaders actuales. No inicializa gráficos, captura ni red.

Un primer ensayo que hacía dos ciclos en el mismo proceso emitió avisos de destrucción al cerrar el harness; se descartó como prueba y se conserva en `group-contract-attempt1.log`. El resultado utilizado es el ensayo de tres procesos, que aísla carga/guardado y no pretende validar shutdown.

## Hallazgos priorizados y sugerencias

### EGM-R2-01 — zoom_out-2-1 — Blocker — Se puede guardar una colección sin sus grupos Qt

- **Ámbito:** target revisado `remediacion.md:12,38` (EGM-04); `obs-flutter-engine.cpp:603–635,731–749,1792–1808,2075–2076`; `out/src/obs-studio/frontend/widgets/OBSBasic_SceneCollections.cpp:835–854,871–884,1269–1274`; `out/src/obs-studio/libobs/obs-scene.c:1133–1148`.
- **Discrepancia:** Qt guarda grupos aparte y concatena ambos arrays al cargar. Flutter solo carga `sources`. Libobs descarta referencias a grupos inexistentes y omite `group_item_backup`; el helper merged vuelve a guardar esa escena incompleta sobre `sources`.
- **Disparador:** colección Qt con un grupo → abrir en Flutter → cambiar volumen/mute → cerrar o cambiar modo. Una operación CRUD que guarda el helper también alcanza la misma ruta.
- **Impacto:** desaparición de composición agrupada y posible pérdida persistida de la referencia al grupo. Que el objeto siga en `root.groups` no restaura por sí solo su inclusión en Programa. El ensayo mínimo confirmó la pérdida de referencia al cargar/serializar sin `groups`; no se hizo una prueba táctil Qt/Flutter.
- **AI Suggestion:** **PROPOSE FIX**.
- **Justificación:** fuentes y control ejecutado concuerdan. La limitación del loader precede a la remediación, pero el nuevo guardado al cerrar amplía el recorrido en el que puede consolidarse la escena incompleta. Reabre el alcance de preservación de EGM-04.
- **Proposed Edit — código:** en `load_scene_collection_from_disk`, combinar `sources` y `groups` antes del dedup y `obs_load_sources`, respetando UUID e identidad. En `save_scene_collection_merged_locked`, guardar los grupos actuales en `groups`, excluidos de `sources`, siguiendo el contrato Qt; actualizar/eliminar entradas antiguas y evitar UUID duplicados. Mantener preservación de filtros y el helper único.
- **Proposed Edit — pruebas/documentación:** añadir fixture Qt con grupo, hijos, transformaciones, visibilidad y filtro; probar carga Flutter → edición de audio → cierre → recarga mediante contrato Qt, además de eliminación/renombrado del grupo. Actualizar EGM-04 sin afirmar cobertura que el fixture simple no tiene.

### EGM-R2-02 — design_critic-2-1 — Major — Carrera al publicar errores RTMP

- **Ámbito:** `obs-flutter-engine.cpp:1213–1220,1300,1434,1505,2103–2106`; `rtmp-stream.c:1499–1550,721–737`; `libobs/obs-output.c:2564–2575`; `libobs/callback/signal.c:290–305`.
- **Discrepancia:** stop se emite desde connect/send y ejecuta directamente `fe_stream_stop_cb`, que reasigna `g_stream_error` sin sincronización. El polling lee/copía `c_str()` con `g_fe_mutex`, que el callback no comparte.
- **Disparador:** fallo/desconexión RTMP con mensaje mientras Flutter consulta estado. Haber leído `g_stream_stopping=false` no impide que la escritura comience antes de copiar el texto; el store posterior del atomic no protege esa consulta.
- **Impacto:** carrera de datos C++ y posible lectura inválida o texto inconsistente. Identificación estática; no se reprodujo con red ni sanitizador y no se afirma crash observado.
- **AI Suggestion:** **PROPOSE FIX**.
- **Justificación:** la cadena de llamadas conecta el callback de hilo de red con el lector del frontend. El callback ya era igual en HEAD, confirmado por `git show`; es un hallazgo adicional, no una regresión atribuida a los cambios de esta sesión.
- **Proposed Edit — código:** encapsular **todas** las lecturas, asignaciones y clear de `g_stream_error` con un mutex dedicado o entregar un evento seguro al controlador. Copiar el texto bajo ese mecanismo y soltarlo antes de otras llamadas libobs. No bloquear `g_fe_mutex` desde el callback, porque stop/release pueden esperar ese hilo mientras ya lo retienen.
- **Proposed Edit — pruebas/documentación:** ejercitar publicación de error desde otro hilo durante polling y stop/reintento; incluir la ruta de error con un receptor local cuando corresponda. Mantener separada esa evidencia de autenticación o transmisión pública.

### EGM-R2-03 — codebase_details-2-1 — Nit — Log original de barrera incompleto

- **Ámbito:** target revisado `remediacion.md:48`; `docs/audits/2026-11-30/session-gate.log:1`; `scripts/test-session-gate-device.ps1` e `Invoke-Recorded`.
- **Discrepancia:** la cita de evidencia original contiene solo el push y no permite comprobar PASS/60.000 intentos. El resultado real se registra en otro archivo. No es fallo funcional de la barrera.
- **AI Suggestion:** **PROPOSE FIX**.
- **Justificación:** la cita original es incompleta; la repetición de ronda 2 sí conserva el resultado en `session-gate-result.log`, con 60.000 intentos comprobables.
- **Proposed Edit:** distinguir ejecución original de repetición y enlazar el log efectivo; no sustituir retrospectivamente los números de una ejecución por los de otra. La evidencia nueva ya se guardó en el directorio de esta ronda.

## Confirmaciones y límites

Los revisores respaldaron la eliminación del lock del controlador en render, el reset fuera de ese lock, el scope completo de stop ISO, el uso de guardado único sin bloqueo recursivo, canales globales por colección, conservación del servicio, SDK/fingerprint y documentación de ambos modos. Esa cobertura no invalida la reapertura específica de grupos.

No se consideran bugs nuevos por sí solos los límites expresos de SAF, ISO con varios encoders, restauración ante fallo de driver, GUI completa, red pública, duración o varios fabricantes. Tampoco se reabre UAF de stop solo por un timeout: release espera stopping_event/hilo en libobs. No se exige otro motor ni un rediseño general para resolver los hallazgos.

## Remediación posterior a la revisión

Tras la revisión, el usuario indicó que se aplicaran las tres correcciones. La ronda sigue registrada como **no limpia** y no se declara convergencia sin una revisión posterior.

- **EGM-R2-01 (Blocker): corregido.** El loader concatena `sources` y `groups` antes de cargar y deduplica UUID/nombres, el guardado reemplaza ambas listas por separado y excluye grupos de `sources`. También se filtran grupos de las listas de escenas conmutables y se retienen filtros de plugin no cargados. La regresión crea grupos, cambia nombre y transformaciones, verifica visibilidad/bloqueo de hijos, evita duplicados, elimina grupos sin resurrección y valida el guardado al detener el motor. Evidencia: `device-regression-fixed.json`, run ID `6d016f67dfbf44c3a96b24e09ea4c794`.
- **EGM-R2-02 (Major): corregido.** Todas las lecturas, escrituras y borrados de `g_stream_error` usan un mutex dedicado; el callback no adquiere `g_fe_mutex`. La prueba llama al callback de parada de producción con errores de longitudes distintas desde un hilo escritor, mientras consulta el estado desde JNI: 6.000 publicaciones y 500 lecturas, PASS. Evidencia en el mismo JSON. No se usó servidor RTMP real ni ThreadSanitizer.
- **EGM-R2-03 (Nit): corregido documentalmente.** Se enlazan por separado los logs efectivos de la ejecución original y de la repetición, conservando sus conteos (3.564/56.436 y 2.490/57.510); no se intercambian datos entre corridas.

Se reconstruyó el APK debug habitual con OMT y Advanced Scene Switcher; su identificador es `org.obsandroid.port`. SHA-256 y comando constan en `../artefacto.json`; compilación en `final-gradle-build.log`. La aplicación de regresión usa `org.obsandroid.port.egmtest`, no inicia salida de red, y no se instaló el APK habitual sobre la aplicación de uso diario.

**Revisión EGM siguiente:** pendiente. Los PASS del fixture y el APK actualizado resuelven las propuestas de esta ronda en el árbol local, pero no convierten retrospectivamente la revisión en limpia ni demuestran convergencia.
