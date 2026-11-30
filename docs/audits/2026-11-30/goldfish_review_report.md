# Goldfish Annotated Review Report — OBS Android

**Fecha:** 30 de noviembre de 2026, America/Asuncion.\
**Target:** `docs/audits/2026-11-30/contexto.md`, full file, líneas 1–60.\
**HEAD auditado:** `711c1456a24b8e2149ba59f6a4258bc9d97ebf22`.\
**Status: resolved.** El usuario aceptó implementar las ocho correcciones. Cambios aplicados y comprobaciones en [remediacion.md](remediacion.md). La ronda inicial se conserva en `goldfish_review_report-ronda1.md`. La [ronda 2](ronda-2/goldfish_review_report.md) está completada con 1 Blocker, 1 Major y 1 Nit pendientes; no hay convergencia EGM.

## Resultado y alcance

Los tres revisores devolvieron nueve hallazgos formales: un mismo interbloqueo apareció en dos revisiones independientes. La consolidación deja **8 hallazgos únicos: 2 Blocker y 6 Major**. Todos se clasifican como **PROPOSE FIX**; no hay CONTEST, ESCALATE ni DECLINE. Se conservan las severidades recibidas; Blocker es la clasificación EGM definida en `criterios.md`, no una equivalencia automática con P0 de producción.

Los defectos se sustentan en lecturas del código y sus recorridos; no se observaron crashes, pérdidas de archivos ni deadlocks en dispositivo en esta ronda. Los cierres anteriores se contrastaron donde el alcance lo permitió. No debe interpretarse como auditoría exhaustiva de todas las funciones o certificación para producción.

## Método y trazabilidad

- Paquete oficial: `https://github.com/google/elephant-goldfish-model`, revisión `46933754e63c0424daa9c270d7e0734245d79560`, descargado a `out/audit-egm-tool-2026-11-30/` sin instalación global.
- Flujo: `skills/egm-review-loop/SKILL.md`, resolución mediante `skills/egm-resolve/SKILL.md` y guía `docs/codex.md`. Se eligió una ronda configurada para el port existente; no se ejecutó el pipeline completo de cinco etapas de una especificación nueva.
- Direct dispatch de `codebase_details`, `design_critic`, `zoom_out`, todos con `fork_turns: "none"`, sin pasar el transcript del padre. Se suministraron persona oficial, target, estándares y lista explícita de fuentes. Los tres confirmaron sus lecturas y devolvieron informe final: **completed**; ninguno se cuenta como revisión vacía o no ejecutada.
- Estándar común: `criterios.md`; Zoom Out también leyó el estándar oficial `resources/document_standards/zoom-out-standard.md`. Las lecturas y límites de cada uno están en `revisores.md`.
- El aislamiento se refiere al historial de turnos del padre. No se realizó una prueba que demostrara exclusión de instrucciones del anfitrión o memoria configurada. A los revisores se les indicó no consultarlas y confirmaron no consultar memoria/chats. El filesystem sigue compartido.
- El Elefante verificó recorridos, descartó el cierre normal como disparador del interbloqueo y ejecutó comprobaciones separadas de fuentes y Dart. No modificó código de aplicación ni documentos anteriores.

## Comprobación de fuentes parcheadas

**PASS:** se creó una copia independiente desde el checkout upstream local fijado en `0c790bd0151fb9f574867e025ecf57e6eedc58e2`, en `out/egm-2026-11-30/repro-06fd0cc4/`. Se ejecutó `git apply --check` y `git apply` secuencial para los **14 parches**. Las **111 entradas SHA-256 normalizadas a LF** de `android/source-manifest.json` coincidieron con la copia reconstruida y con el árbol local `out/src/obs-studio`.

Evidencia íntegra: `reproducibilidad.json`. Esto verifica reproducción de los archivos declarados, no compilación de dependencias, APK limpio ni identidad de todos los binarios locales. No se ejecutó el clon remoto completo de `verify-patch-manifest.py`: se comprobó el mismo contrato de aplicación y hashes usando la fuente local fijada, conservando intacto el árbol de trabajo actual.

## Análisis estático de Flutter

**PASS:** `flutter analyze --no-pub`, ejecutado en `flutter_ui`, terminó con código 0: `No issues found! (ran in 9.0s)`. Evidencia: `flutter-analyze.log`. Se utilizaron las dependencias locales existentes; no demuestra resolución limpia de paquetes, corrección de JNI/C++, funcionamiento visual ni ausencia de carreras.

## Compilación, dispositivo y red

No se compiló un APK, no se instaló ni lanzó la app, no se interactuó con un dispositivo y no se inició ninguna transmisión. Los informes históricos conservan su fecha y alcance; no se reutilizan como validación del HEAD actual. HTTP/WebView, plugins, codecs y capturas no recibieron cobertura exhaustiva.

## Hallazgos priorizados y propuestas del Elefante

### EGM-01 — Blocker — Cambiar video puede interbloquear el motor con Preview Estudio activo

- **Revisores / IDs:** `codebase_details-1`, `design_critic-1` (duplicado consolidado).
- **Ubicación:** `android/app/src/main/cpp/obs-flutter-engine.cpp:198–204,2006,2042–2058,2118–2122`; `flutter_ui/lib/main.dart:250–259,591–612,2847–2853`; `out/src/obs-studio/libobs/obs.c:739–750,1534–1546`.
- **Discrepancia y motivo:** el guardado mantiene `g_fe_mutex` y llama `obs_reset_video`, que espera con `pthread_join` al hilo de video. El callback de Preview intenta tomar ese mismo mutex. Motor y video pueden esperarse mutuamente. Abrir Ajustes suspende docks, pero conserva el preview.
- **Disparador / impacto:** activar Estudio, abrir Ajustes y guardar otra resolución/FPS sin salidas principales activas. Si coincide con el callback, se bloquean render y siguientes operaciones del motor. No se observó en dispositivo.
- **AI Suggestion:** **PROPOSE FIX**. La cadena de espera se encuentra en las fuentes actuales y fue detectada por dos revisores.
- **Proposed Edit — código:** `obs-flutter-engine.cpp`: publicar estado/referencia de Preview con duración asegurada para que render no tome `g_fe_mutex`; separar preparación del cambio y espera/reinicio de video, sin retener el mutex durante el drenaje. Conservar serialización de solicitudes y comprobar el resultado de `obs_reset_video`. Desadjuntar/recrear displays como parte del protocolo cuando corresponda.
- **Proposed Edit — target:** añadir a `contexto.md`, después de las afirmaciones: «Pendiente EGM-01: el reinicio de video de Flutter aún mantiene un mutex que puede necesitar el callback de Preview; la ausencia de bloqueos no está acreditada para ese recorrido».
- **Validación de cierre:** prueba de intercalado controlado entre callback y reconfiguración; en dispositivo, alternar resolución/FPS repetidamente con Estudio activo, comprobar respuesta, render y recuperación de superficies. Verificar también rechazo/diferimiento correcto durante salidas activas.

### EGM-02 — Blocker — El cierre no drena los recursos ISO que ya retiró un worker

- **Revisor / ID:** `design_critic-2`.
- **Ubicación:** `android/app/src/main/cpp/android-iso-replay.cpp:550–563,769–790`; `out/src/obs-studio/frontend/utility/android-tools.cpp:5909–5916,7910–7926`; preservado en parches `0002:13–22` y `0012:462–477`.
- **Discrepancia y motivo:** stop mueve pistas/encoder a variables locales y libera `g_iso_mutex` antes de drenarlos. Shutdown encuentra globals vacíos y no espera al worker. `g_iso_stopping` solo informa estadísticas; el bool `androidFrontendClosing` antes/después no asegura duración de libobs.
- **Disparador / impacto:** detener ISO y cerrar OBS durante la finalización. El cierre puede llegar a `obs_shutdown` mientras otro hilo sigue usando outputs, views o encoders; riesgo de accesos inválidos y archivos incompletos. Carrera estática, sin crash observado.
- **AI Suggestion:** **PROPOSE FIX**. El cierre declarado en `docs/AUDITORIA-EGM-2026-11-26.md:138` no acredita esta barrera.
- **Proposed Edit — código:** introducir seguimiento y drenaje de trabajos ISO en curso, incluyendo recursos retirados de globals, y rechazar nuevos trabajos al comenzar cierre. Esperar antes de destruir libobs sin mantener mutexes necesarios por el worker. Preservar el cambio Qt en la serie de parches y actualizar manifiesto si se modifica el derivado.
- **Proposed Edit — documentación:** anotar la reapertura del cierre P1-3 histórico con referencia a este informe; no borrar el resultado anterior ni presentarlo como fallo observado en esa fecha. Añadir a target: «Pendiente EGM-02: el cierre debe esperar también trabajos ISO que ya trasladaron recursos a variables locales».
- **Validación de cierre:** forzar una pausa del worker después del swap y comprobar que shutdown espera su salida; probar detener/cerrar con 1 y 4 pistas, verificar finalización de archivos y ausencia de accesos tras destrucción.

### EGM-03 — Major — Cambiar Qt → Flutter puede interrumpir salidas y exportaciones

- **Revisor / ID:** `design_critic-3`.
- **Ubicación:** `QtObsActivity.java:1239–1258,672–710`, `ObsHost.java:123–130`, `ModeSwitchActivity.java:39–53`, bajo `android/app/src/main/java/org/obsandroid/port/`; botones en `patches/obs-studio/0014-android-flutter-mode-button.patch:16–22,39–45`.
- **Discrepancia y motivo:** el botón de modo está disponible durante actividad de producción; el proceso separado mata el PID anterior tras 120 ms, sin recibir acuse de finalización de salidas ni exportaciones. `Activity.finish()` no aporta esa garantía.
- **Disparador / impacto:** cambiar durante emisión, grabación, detención lenta o exportación SAF. Puede cortar emisión o finalizar prematuramente archivos; daño condicionado al formato, almacenamiento y momento. No se demuestra que todo cambio pierda datos.
- **AI Suggestion:** **PROPOSE FIX**.
- **Proposed Edit — código:** impedir el cambio mientras haya salidas/finalizaciones/exportaciones activas, o coordinar su detención y esperar confirmación interna antes de habilitar el reinicio. No usar un retraso fijo como comprobación de cierre. Mantener intacta la selección de modo si el cambio no se puede completar.
- **Proposed Edit — target:** documentar que alternar modos reinicia el proceso y requiere un estado de reposo confirmado; vincular EGM-03 mientras no exista el protocolo.
- **Validación de cierre:** intentar cambio en emisión y en grabación/exportación lenta; comprobar que se bloquea con estado claro o que espera la finalización. Verificar archivos exportados y reapertura del modo elegido.

### EGM-04 — Major — La visibilidad y otros cambios pueden perderse al volver a Qt

- **Revisor / ID:** `zoom_out-1`.
- **Ubicación:** `obs-flutter-engine.cpp:514–552,1665–1678,1683–1718,1962–1964,2163–2257`; recorrido UI en `flutter_ui/lib/main.dart:1965–1974` y `FlutterStudioActivity.java:622–644`.
- **Discrepancia y motivo:** visibilidad marca dirty, pero el guardado de cierre reutiliza `sources[]` del archivo existente sin actualizarlo. El guardado completo/merged existe y lo usa CRUD, pero no este recorrido. Volumen/mute no marcan dirty; audio avanzado no global tampoco queda serializado por la ruta parcial.
- **Disparador / impacto:** colección existente → ocultar fuente → volver a Qt sin un CRUD posterior. Se carga la visibilidad anterior. Un guardado completo posterior puede ocultar el defecto al persistirlo incidentalmente.
- **AI Suggestion:** **PROPOSE FIX**.
- **Proposed Edit — código:** unificar el guardado en el mecanismo merged existente, mediante helper interno compatible con mutex ya adquirido y wrapper público. Preservar filtros de plugins no cargados y marcar/guardar también mutaciones de audio. Evitar llamar al wrapper que volvería a bloquear `g_fe_mutex` desde el cierre.
- **Proposed Edit — target:** registrar que la persistencia completa de mutaciones sin CRUD posterior está pendiente de EGM-04.
- **Validación de cierre:** ocultar fuente y cambiar mute/volumen/audio avanzado, cambiar modo y recargar sin operaciones intermedias; comparar JSON y estado efectivo. Incluir filtros Qt no disponibles en Flutter para verificar preservación.

### EGM-05 — Major — Cambiar colección mantiene el audio de la colección anterior

- **Revisor / ID:** `zoom_out-2`.
- **Ubicación:** `obs-flutter-engine.cpp:608–627,2180–2189,2420–2462,2487–2502`.
- **Discrepancia y motivo:** reset conserva canales 1–6 y el loader omite cargar el canal de la nueva colección si encuentra uno existente.
- **Disparador / impacto:** A y B tienen distinto dispositivo/mute/filtros globales; cargar A y cambiar a B deja el audio de A. Puede quedar activo un micrófono no previsto por B; un guardado posterior puede sobrescribir el audio de B en disco. No se hizo emisión.
- **AI Suggestion:** **PROPOSE FIX**.
- **Proposed Edit — código:** aplicar propiedad por colección a los canales globales: liberar los anteriores y restaurar los de la colección entrante, incluyendo canales ausentes. Reutilizar APIs/cargador existentes y el contrato Qt en `OBSBasic_SceneCollections.cpp:1007–1019,1559–1580`; coordinar productores Android cuando cambie dispositivo.
- **Proposed Edit — target:** advertir del alcance pendiente del aislamiento de audio entre colecciones, con EGM-05.
- **Validación de cierre:** A/B con dispositivos y mute opuestos, luego una colección sin micrófono; comprobar los canales efectivos, volver a abrir y asegurar que guardar B no incorpora configuración de A.

### EGM-06 — Major — Flutter regenera el servicio y elimina opciones de autenticación

- **Revisor / ID:** `zoom_out-3`.
- **Ubicación:** `obs-flutter-engine.cpp:434–449,499–511,1653–1658,1979`; cierre Java `FlutterStudioActivity.java:644`.
- **Discrepancia y motivo:** el lector solo guarda servidor/clave/nombre; el escritor reemplaza el objeto por `type=rtmp_custom`, `use_auth=false` y un subconjunto de ajustes. Se ejecuta incluso al cambiar tema o volver a Qt sin editar emisión.
- **Disparador / impacto:** usar perfil Qt con autenticación u opciones adicionales, entrar a Flutter y regresar. Se pierde configuración compartida; para solo servidor/clave sin autenticación no se acredita fallo de conexión.
- **AI Suggestion:** **PROPOSE FIX**.
- **Proposed Edit — código:** conservar objeto y tipo originales, actualizar únicamente campos editados y no reescribir el servicio al cerrar sin cambios. Respetar contrato de datos de `OBSBasic_Service.cpp:24–40,65–75`, sin dependencia de Flutter sobre Qt.
- **Proposed Edit — target:** declarar pendiente la preservación del servicio completo en EGM-06; no describir la escritura actual como compatibilidad completa.
- **Validación de cierre:** perfil de prueba con credenciales sintéticas y campos adicionales; alternar modos y cambiar tema, comprobar preservación byte a byte o semántica. Probar edición explícita de servidor/clave sin perder los demás campos.

### EGM-07 — Major — Los requisitos de reconstrucción omiten el SDK Flutter

- **Revisor / ID:** `codebase_details-2`.
- **Ubicación:** `README.md:30–42`, `docs/DEPENDENCIAS.md:5–17,47–56`, `scripts/build-apk.ps1:112–143`, `android/app/build.gradle.kts:83`, `android/settings.gradle.kts:9`, `flutter_ui/pubspec.yaml:21–22`.
- **Discrepancia y motivo:** APK depende del AAR Flutter, pero los requisitos enumerados omiten su SDK. Sin AAR previo el script falla si no encuentra Flutter. La revisión del SDK no está fijada/verificada; restricción Dart no equivale a pin de Flutter.
- **Impacto / límite:** la receta documental no basta desde limpio; un artefacto local puede ocultarlo. La reconstrucción de fuentes OBS sí pasó, pero no se ejecutó un build limpio del APK.
- **AI Suggestion:** **PROPOSE FIX**.
- **Proposed Edit — código/documentación:** fijar y verificar una revisión compatible de Flutter, documentar su resolución/preparación e incluirla en el preflight. Marcar el AAR como generado. Actualizar README y Dependencias, sin inferir que Flutter está ausente de `build-apk.ps1`, donde sí se construye.
- **Proposed Edit — target:** añadir Flutter a las dependencias que deben verificarse y delimitar la comprobación actual a fuentes OBS/análisis Dart.
- **Validación de cierre:** reconstrucción en directorios aislados sin AAR previo con SDK fijado; error temprano y comprensible si falta/incompatibilidad. No borrar el AAR ni caches actuales del usuario para realizarla.

### EGM-08 — Major — La arquitectura actual documentada omite el frontend predeterminado

- **Revisor / ID:** `codebase_details-3`; observación coincidente de `zoom_out`.
- **Ubicación:** `README.md:7,47`, `docs/ARQUITECTURA.md:3–8,30`, `docs/PLATAFORMAS-MOVILES.md:3,23`; `LauncherActivity.java:20–25`, `FlutterStudioActivity.java:85–130`, `obs-flutter-engine.cpp:1884–1953`, `ModeSwitchActivity.java:39–53`.
- **Discrepancia y motivo:** documentación actual presenta Qt como propietario principal, mientras el arranque predeterminado es Flutter directo sobre libobs con selección de plugins. La alternancia mata/reinicia proceso; no es la reapertura en caliente descrita sin límites.
- **Impacto / límite:** inducción a error sobre disponibilidad, propietarios y ciclo de vida. No equivale a afirmar que todas las funciones de README fallan.
- **AI Suggestion:** **PROPOSE FIX**.
- **Proposed Edit — documentación:** describir `LauncherActivity → FlutterStudioActivity o QtObsActivity`, propietario y plugins por modo, persistencia compartida y reinicio de proceso al alternar. Delimitar la garantía de cierre/reapertura a rutas verificadas y enlazar los riesgos abiertos de esta ronda. Conservar fases y auditoría anteriores como históricas.
- **Proposed Edit — target:** ampliar el mapa de propietarios por frontend y dejar explícito que equivalencia funcional y cierre seguro entre modos requieren validación separada.
- **Validación de cierre:** contrastar los diagramas y cada afirmación de disponibilidad con launcher, loaders, callbacks y controles reales; documentar por separado cualquier prueba posterior.

## Candidatos descartados y cierres anteriores

- **Doble `.json`: descartado.** El Qt fijado guarda filename con extensión (`frontend/models/SceneCollection.cpp:28–31`, `OBSBasic_SceneCollections.cpp:780–781`).
- **Flutter nunca compilado por el script: descartado.** Sí existe build condicional de AAR; el problema es el requisito/pin/documentación.
- **Cierre normal como disparador demostrado de EGM-01: descartado.** Java desadjunta el preview antes del stop; el recorrido confirmado es guardar ajustes de video con Estudio adjunto.
- **`obs_scene_release` implica destrucción inmediata: descartado.** El canvas conserva referencia de escena.
- **Release de grabación implica liberación antes de parar: no demostrado.** El destructor de output espera finalización e hilo de captura.
- **`flutterStopEngine` sin `obs_shutdown` prueba fallo de reapertura del producto: no elevado.** No se estableció un disparador inequívoco dentro del mismo proceso; el cambio normal reinicia el proceso.
- **Dos interfaces implican dos compositores: no demostrado.** Se reutiliza libobs; no se propone otro motor ni un gran refactor sin necesidad medida.
- El Elefante observó `reset_codec` en errores de configure/start/formato (`android-encoders.cpp:498–534`), `ConcurrentHashMap` y `volatile surfaceZeroCopy` en BrowserSourceManager, y limpieza de instancias en `android-browser.cpp:675–700`. Esto respalda la presencia de esas remediaciones anteriores; no certifica exhaustivamente todas sus rutas ni todos los cierres de v2. El cierre ISO/worker se reabre específicamente como EGM-02.

## Orden de remediación aceptado

1. EGM-01 y EGM-02: resolver bloqueos/vida de recursos y comprobar intercalados controlados antes de afirmar cierre seguro.
2. EGM-03: proteger alternancia de interfaz durante producción/finalización.
3. EGM-04, EGM-05 y EGM-06: preservar configuración y colecciones con pruebas sobre datos sintéticos y recorridos de ida/vuelta.
4. EGM-07 y EGM-08: completar contrato de build y documentación del estado final, usando resultados de verificación reales.

**Resolución:** las ocho propuestas se aceptaron mediante «APLICA LAS CORRECCIONES» y se implementaron en código y documentación. La evidencia y los límites están en `remediacion.md`. Se conserva el contenido de los hallazgos como diagnóstico de la ronda inicial; no describe el estado posterior a las correcciones. La siguiente ronda se ejecutó por petición del usuario y su resultado está en `ronda-2/goldfish_review_report.md`.
