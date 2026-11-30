# Informes de revisores — ronda 1

Los siguientes registros conservan los hallazgos y severidades devueltos por los revisores. La consolidación y las decisiones del Elefante están en `goldfish_review_report.md`. Cada subagente se lanzó con `fork_turns: "none"`, sin transmitir la conversación del padre; se le indicó no consultar memoria ni chats y no modificar archivos ni compilar.

## codebase_details — completed

Confirmó lectura completa de `agents/codebase_details.md`, `contexto.md` (1–60) y `criterios.md`.

### codebase_details-1 — Blocker

Cambio de video puede bloquear motor y render con preview Estudio activo. `obs-flutter-engine.cpp:2006,2058` retiene `g_fe_mutex` durante `obs_reset_video`; `libobs/obs.c:1546,750` espera el hilo de video; ese hilo ejecuta el callback `obs-flutter-engine.cpp:203` que espera `g_fe_mutex` en `:2120`. Recorrido real: Modo Estudio → Ajustes → cambiar resolución/FPS → guardar sin emisión/grabación. Los ajustes suspenden docks, no preview (`main.dart:250,591,2852`). Propone snapshot de render con duración asegurada y reconfigurar fuera del mutex. No reproducido en dispositivo.

### codebase_details-2 — Major

Receta de reconstrucción omite Flutter obligatorio. `README.md:30–42`, `docs/DEPENDENCIAS.md:5–17,47–56` enumeran requisitos sin Flutter; `build-apk.ps1:112–143` necesita su SDK si falta el AAR, declarado en `build.gradle.kts:83` y `settings.gradle.kts:9`. `pubspec.yaml:21–22` restringe Dart pero no fija Flutter. Propone documentar y verificar una revisión concreta del SDK y tratar el AAR como generado. No ejecutó build limpio.

### codebase_details-3 — Major

Arquitectura marcada actual describe exclusivamente Qt, mientras `LauncherActivity.java:20–25` selecciona Flutter por defecto. Referencias: `README.md:7,47`, `ARQUITECTURA.md:3–8,30`, `AndroidManifest.xml:36–44`, `FlutterStudioActivity.java:85–130`, `obs-flutter-engine.cpp:1884–1953`, `ModeSwitchActivity.java:39–53`. Flutter arranca libobs directamente con plugins seleccionados; alternar interfaces reinicia el proceso. Propone documentar propietarios por modo, disponibilidad y mecanismo real. La auditoría histórica no acredita alineación posterior a Flutter. No implica fallo de todas las funciones enumeradas.

### Candidatos refutados y alcance

- El cierre normal no es el disparador demostrado del deadlock: Java desadjunta preview antes de detener el motor. La ruta válida es cambiar ajustes de video.
- 111/111 hashes LF del manifiesto coinciden con el árbol derivado; rutas de los parches y manifiesto también coinciden. No aplicó la serie desde cero.
- `EngineRuntime` no acredita serialización de Flutter: Flutter tiene executors propios.
- Inspeccionó documentación, scripts de preparación/build/verificación, locks, Gradle/manifest/pubspec, Java de launcher/cambio de modo/Flutter/host, C++ Flutter/JNI y recorridos Dart. Contrastó locks con `libobs/obs-display.c`, `obs-video.c`, `obs.c` derivados.
- No cubrió exhaustivamente capturas, HTTP/WebView, codecs, ISO/replay, todos los widgets ni dispositivo/red.

## zoom_out — completed

Confirmó lectura completa de `agents/zoom_out.md`, `contexto.md` (1–60), `criterios.md` y `resources/document_standards/zoom-out-standard.md`.

### zoom_out-1 — Major

Dos rutas de guardado Flutter pierden cambios de escena. `set_source_visible` (`obs-flutter-engine.cpp:1665–1678`) cambia visibilidad y marca dirty; al cerrar (`:1962–1964`) se llama `save_scene_collection_non_destructive` (`:514–552`), que solo genera `sources[]` si no había archivo. Recorrido: colección existente → ocultar fuente (`main.dart:1965–1974`) → volver a Qt (`FlutterStudioActivity.java:622–644`). No se serializa el cambio. Una operación CRUD posterior puede salvarlo incidentalmente mediante `obs_flutter_save_collection_merged` (`:2163–2257`). Propone reutilizar ese guardado, con variante interna que no vuelva a adquirir el mutex y preservando filtros no cargados. Audio avanzado no global comparte el riesgo; volumen/mute no marcan dirty. No observó ejecución.

### zoom_out-2 — Major

Cambiar colección conserva audio global anterior. `reset_non_global_scenes_locked` (`:2420–2462`) conserva canales 1–6; `load_scene_collection_from_disk` (`:608–627`) omite reemplazarlos si ya existen. Recorrido A → B con dispositivos/mutes diferentes (`:2487–2502`). B usa audio de A; un guardado completo posterior (`:2180–2189`) contamina B en disco. Propone liberar/restaurar canales por colección, reutilizando `obs_set_output_source` y el contrato Qt (`OBSBasic_SceneCollections.cpp:1559–1580,1007–1019`). Contaminación persistente requiere guardado posterior; no se ejecutó emisión.

### zoom_out-3 — Major

Cambiar de Flutter a Qt destruye ajustes del servicio compartido. Lectura `:434–449` importa servidor/clave/nombre; escritura `:499–511` crea `service.json` nuevo con `type=rtmp_custom`, `use_auth=false`; cierre `:1979` la llama incondicionalmente desde Java `:644`. También cambiar tema (`:1653–1658`) lo dispara. Pierde credenciales y opciones adicionales de un perfil Qt aunque no se edite Emisión. Propone preservar objeto/tipo y actualizar solo campos modificados; reutilizar contrato de `OBSBasic_Service.cpp:24–40,65–75`. Impacto condicionado a ajustes adicionales; no demuestra fallo para solo servidor/clave.

### Candidatos refutados y alcance

- Doble extensión `.json`: refutado; el Qt fijado devuelve `filename()` con extensión (`models/SceneCollection.cpp:28–31`) y lo guarda en `OBSBasic_SceneCollections.cpp:780–781`.
- Flutter ausente del build: refutado; `build-apk.ps1:112–147` reconstruye AAR. Esto no certifica SDK fijado ni build limpio.
- 111/111 hashes LF del manifiesto coinciden; no aplicó parches en otro árbol.
- Dos compositores por tener dos interfaces: no demostrado. Las divergencias concretas no justifican un motor nuevo ni gran refactor.
- Observó además deriva documental Qt/Flutter, coincidente con codebase_details-3.
- Inspeccionó docs, locks/manifiesto, preparación/build/Gradle, Dart/Java/C++ Flutter y Qt, `OBSApp.cpp`, `android-tools.cpp`, modelo de colecciones y widgets Qt de servicio/colecciones.
- No cubrió compilación, dispositivo/red, reproducción separada de parches, auditoría completa workers/JNI, seguridad remota, capturas ni plugins.

## design_critic — completed

Confirmó lectura completa de `agents/design_critic.md`, `contexto.md` (1–60) y `criterios.md`.

### design_critic-1 — Blocker

Interbloqueo al aplicar video con Preview Studio activo. Coincide independientemente con codebase_details-1: `obs-flutter-engine.cpp:2006,2042–2058,198–204,2118–2122` y `libobs/obs.c:739–750,1534–1546`. El callback se invoca desde render en `obs-display.c:280–286`. El motor retiene mutex y espera al hilo que necesita ese mutex. Propone snapshot estable y reconfiguración/drenaje sin retener mutex del controlador. No observado en dispositivo.

### design_critic-2 — Blocker

El cierre no espera pistas ISO retiradas por el worker. `android-iso-replay.cpp:769–790` mueve pistas y encoder a locales y drena sin mutex; shutdown `:550–563` solo drena globals y no espera esos trabajos. El worker Qt `android-tools.cpp:7910–7926` revisa `androidFrontendClosing` antes/después, sin proteger la duración; cierre `:5909–5916` llama preparación y continúa hacia shutdown. Riesgo de acceso a libobs destruido y archivo incompleto al detener ISO y cerrar inmediatamente. `AUDITORIA-EGM-2026-11-26.md:138` declara ese cierre resuelto. El worker está preservado en patch0012:462–477 y preparación antes de obs_shutdown en patch0002:13–22. Propone registrar trabajos en curso, impedir nuevos al cerrar y esperar su finalización antes de destruir libobs. No afirma crash observado.

### design_critic-3 — Major

Qt → Flutter termina proceso sin esperar salidas/exportaciones. `QtObsActivity.java:1239–1258`, `ObsHost.java:123–130`, `ModeSwitchActivity.java:39–53`: botón sin condición solicita cambio; el proceso separado mata PID anterior tras 120 ms sin acuse de cierre de outputs ni exportaciones. SAF se exporta en `QtObsActivity.java:672–710`. Riesgo de interrumpir emisión o grabación/exportación en curso. Botones preservados en patch0014:16–22,39–45 y `android-tools.cpp:4418–4424,11359–11365`. Propone bloquear cambio mientras hay operaciones o cierre coordinado con confirmación interna de finalización. Daño concreto depende de formato/almacenamiento/momento; no todo cambio pierde archivos.

### Candidatos refutados y alcance

- Liberar referencia inicial de escena no demuestra destrucción: canvas PROGRAM incluye SCENE_REF (`obs.h:2642–2646`, `obs-canvas.c:329–332`).
- Liberar output después de detener no prueba liberación prematura: destructor espera stopping_event e hilo de captura (`obs-output.c:292–304`).
- No encontró llamador inequívoco de `EngineRuntime.releaseIfIdle` que provoque cierre durante Flutter/Qt.
- `flutterStopEngine` no llama `obs_shutdown`, pero no completó un disparador inequívoco de producto para error de reapertura en mismo proceso; no se elevó.
- Inspeccionó gate/JNI/sesión/Flutter, captura/servicio, ISO/replay, Java Qt/host/cambio de modo, parte WebRemote, manifest, auditoría histórica, parches y protocolos libobs correspondientes.
- No cubrió completamente BrowserSourceManager, PluginInstaller, codecs, confianza de archivos ni reconstrucción integral del generado; otros cierres históricos no quedan aprobados por esta revisión.
