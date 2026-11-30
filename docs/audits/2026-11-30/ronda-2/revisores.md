# Revisores Goldfish — ronda 2

Los tres revisores se lanzaron con `fork_turns: "none"` y finalizaron sus tareas. Se les entregaron persona oficial, target completo, estándares y GoldfishContext explícito. Confirmaron lectura completa, solo lectura de fuentes, ausencia de consultas a chats/memoria y ausencia de compilación o pruebas propias. Los ensayos ejecutados por el Elefante se distinguen en el informe consolidado.

## codebase_details — completed

**Lecturas confirmadas:** `agents/codebase_details.md`, target `remediacion.md` completo (68 líneas), `criterios.md`, `ronda-2/configuracion.md` y GoldfishContext.

### codebase_details-2-1 — Nit

La evidencia original citada para la barrera no contiene su resultado. `remediacion.md:48` remite a `session-gate.log:1`, que contiene únicamente el push ADB; el resultado real lo guarda `Invoke-Recorded` en otro archivo desde `test-session-gate-device.ps1`. La cita original no permite comprobar PASS/60.000 intentos, sin demostrar fallo del código. Propone conservar/enlazar el resultado efectivo y distinguir ejecución original de repetición. No ejecutó la prueba. El Elefante comunicó una repetición con 2.490 aceptados/57.510 rechazados y archivo `ronda-2/session-gate-result.log`; el revisor no trató ese mensaje como prueba independiente del código.

No encontró Blocker/Major confirmado en las rutas que inspeccionó. Respaldó estáticamente la publicación de Preview y reset fuera del mutex (`obs-flutter-engine.cpp:186–240,2119–2198`), barrera ISO, reservas/ack de alternancia, helper merged, cambio de audio entre colecciones, preservación del servicio, pin/fingerprint y documentación Qt/Flutter. No examinó el contrato `groups` que encontró el otro revisor.

Inspeccionó persistencia C++/servicio/RTMP, preflight y fingerprint, fixture C++/Java, Gradle/CMake, scripts/evidencia; rutas JNI, Qt/Flutter/host/switch y workers. No ejecutó tests, parches, dispositivo, GUI, red, SAF o varios encoders, ni certificó ausencia universal de carreras. Los límites expresos no se elevaron a fallos por sí solos.

## zoom_out — completed

**Lecturas confirmadas:** `agents/zoom_out.md`, target completo (1–68), `zoom-out-standard.md`, `criterios.md`, configuración y GoldfishContext.

### zoom_out-2-1 — Blocker

El guardado integrado puede consolidar una colección Qt sin grupos. Qt excluye grupos de `sources` y los guarda en `groups` (`OBSBasic_SceneCollections.cpp:835–854,871–884`); al cargar concatena arrays (`1269–1274,1348`). Flutter solo carga `sources` (`obs-flutter-engine.cpp:731–749`); no encontró manejo alternativo de `groups` en ese archivo ni en studio-ops. Libobs omite `group_item_backup` y descarta items cuyo grupo no existe (`obs-scene.c:1133–1148`; generación de backups `1339,1362–1374`). El saver merged reemplaza `sources` desde la escena incompleta (`obs-flutter-engine.cpp:603–635`) y el guardado de cierre ahora lo alcanza tras volumen/mute (`1792–1808,2075–2076`).

Disparador: colección con grupo guardada en Qt → abrir en Flutter → cambiar volumen/mute → cerrar/cambiar modo. Puede eliminarse de disco la referencia que incorpora el grupo a Programa, aunque `root.groups` conserve su objeto. Es pérdida condicional de composición persistida, no un P0 universal ni un incidente observado por el revisor.

Propone reutilizar el contrato Qt: cargar `sources + groups` y guardar grupos separados de `sources`, sin UUID duplicados ni grupos antiguos conservados indebidamente. Mantener el helper único; no crear un motor/abstracción general nuevos. Fixture actual sin grupos (`egm-regression.cpp:60–69`) no cubre esa propiedad.

Refutó divergencia `.json`, necesidad de reemplazar la barrera y supuesto de guardado duplicado/recursivo: esos mecanismos sí corresponden al código. Inspeccionó alternancia Java/JNI/Qt, parches, persistencia de servicio, SDK/fingerprint, docs y evidencia. No ejecutó GUI/red, drivers, ISO real, SAF ni parches. Resultado: 1 Blocker, 0 Major, 0 Nit.

## design_critic — completed

**Lecturas confirmadas:** `agents/design_critic.md`, target completo, `criterios.md`, configuración/GoldfishContext. Mode REVIEW; solo lectura.

### design_critic-2-1 — Major

El callback de error RTMP modifica `g_stream_error` sin sincronización (`obs-flutter-engine.cpp:1213–1220`; registro `1300`, lectura `1505`, polling JNI `2103–2106`). RTMP emite stop desde connect/send (`rtmp-stream.c:1499–1550,721–737`); `obs-output.c:2564–2575` y `callback/signal.c:290–305` llaman directamente al callback en ese hilo. Este escribe el `std::string` sin compartir el mutex que protege el lector del frontend. Una consulta que ya leyó `g_stream_stopping=false` en `1434` puede copiar `c_str()` mientras la cadena se reasigna; el atomic posterior no protege esa lectura.

Disparador: error de conexión/desconexión con mensaje mientras Flutter consulta estado (`main.dart:245–247`). Impacto: carrera de datos C++, texto inconsistente o memoria inválida; no observó crash. Propone mutex dedicado para todas las lecturas/escrituras, o evento pendiente seguro al controlador. No tomar simplemente `g_fe_mutex` en el callback: stop/release pueden esperar callbacks/hilos mientras lo retienen. Fixture de salida local sin red no ejercita esa ruta. Sin prueba de red ni sanitizador.

No reabre deadlock original de Preview ni recursos ISO retirados: confirmó referencia fuerte, reset sin mutex controlador y scope durante liberación/notificación. Los timeouts de stop no prueban UAF: `obs_output_release` espera stopping_event/hilo. Qt comprueba/guarda en GUI, contabiliza seis workers antes de lanzarlos y rechaza callbacks remotos al cerrar; switch exige ack/ESRCH. No eleva límites GUI/SAF/ISO/driver por sí solos.

Inspeccionó gate, ISO/replay, engine/session, Java de ambos modos/host/switch/WebRemote, Qt/parche 0015, libobs output/video/signals, RTMP y fixture/evidencia. No cubrió exhaustivamente persistencia, autenticación, reproducibilidad ni todos los plugins/productores. Resultado: 1 Major, 0 Blocker, 0 Nit.
