# Base de revisión EGM — OBS Android, 30 de noviembre de 2026

## Objetivo y alcance

Evaluar si el port experimental conserva una operación coherente y segura al editar escenas, capturar, emitir y grabar, especialmente después de incorporar un segundo frontend Flutter. Identificar defectos verificables y diferencias entre documentación y código; no implementar funciones ni corregir código durante esta ronda.

La revisión es estática. Una compilación, una instalación, una interacción en dispositivo y una transmisión real son evidencias diferentes. Los informes históricos no demuestran que el HEAD actual haya repetido esas pruebas. No se presume aptitud para producción ni compatibilidad universal.

## Referencia de fuentes

- Raíz del proyecto: raíz del checkout activo.
- HEAD al iniciar la revisión: `711c1456a24b8e2149ba59f6a4258bc9d97ebf22`.
- Estado inicial: `git status --short` vacío.
- OBS upstream fijado en el proyecto: `0c790bd0151fb9f574867e025ecf57e6eedc58e2`; comprobar `source-lock.json`.
- Código Android propio: `android/app/src/main/cpp/`, `android/app/src/main/java/org/obsandroid/port/` y `android/app/src/main/assets/`.
- Frontend nuevo: `flutter_ui/lib/`; puente `FlutterStudioActivity.java`, `obs-flutter-engine.cpp` y `obs-flutter-studio-ops.cpp`.
- Cambios del frontend Qt: `patches/obs-studio/`; árbol derivado local `out/src/obs-studio/`. Este último es generado e ignorado por Git: verificar correspondencia antes de basar una conclusión en él.
- Scripts de preparación y compilación: `scripts/`; contrato de fuente preparada: `android/source-manifest.json`.
- No modificar `upstream/`, `out/src/`, código Android ni Flutter durante esta revisión.

## Afirmaciones que se deben contrastar

1. `README.md` presenta Qt como interfaz del motor OBS y describe captura, grabación, ISO/replay y salidas RTMP/SRT/NDI/HDMI. Determinar límites reales de implementación y evidencia sin convertir una lista de funciones en una certificación.
2. `docs/ARQUITECTURA.md` afirma cierre ordenado y reapertura entre sesiones mediante `obs_android_prepare_shutdown`, `android_session_close` y `NativeBridge.reopenSession`. Verificar alcance al coexistir Qt y Flutter y al cambiar de modo.
3. `docs/AUDITORIA-EGM-2026-11-26.md`, sección 6, declara cerradas correcciones de recursos, concurrencia, workers y cierre. Verificar esas declaraciones contra el código actual; conservar el contexto histórico de las secciones anteriores.
4. Los commits recientes agregan Flutter directo sobre libobs, edición de escenas/fuentes, multistream, lienzo vertical, medidores, colecciones y preview doble. Verificar que los controles llamen operaciones reales, que el estado persista y que las transiciones de ciclo de vida no produzcan acceso concurrente inválido o pérdida de recursos.
5. `README.md` describe una compilación reproducible con scripts y fuentes fijadas. Verificar que manifiestos, parches y dependencias cubran el frontend actual, sin confundir artefactos locales previos con reconstrucción limpia.

## Recorridos críticos

- Lanzar por `LauncherActivity`; abrir Flutter o Qt; alternar modos; salir y reabrir.
- Crear/duplicar/borrar escenas y fuentes, cambiar Program/Preview y persistir colecciones.
- Iniciar/detener grabación y emisión; fallar al iniciar; cerrar durante una exportación o detención.
- Ciclo de vida cámara/micrófono/pantalla/servicio, liberación de superficies y sincronización JNI.
- Control remoto HTTP, WebView/GeckoView, plugins y límites de confianza de archivos recibidos.
- Reproducir fuentes parcheadas desde `upstream/` sin depender de modificaciones no preservadas.

## Contexto de lectura explícito

Los revisores pueden leer estos archivos/directorios y seguir sus referencias de código dentro de la raíz:

- `README.md`, `docs/ARQUITECTURA.md`, `docs/DEPENDENCIAS.md`, `docs/LICENCIAS.md`, `docs/PLATAFORMAS-MOVILES.md`.
- `docs/AUDITORIA-EGM-2026-11-26.md` y `docs/VERIFICACION-*.md` como evidencia histórica delimitada.
- `source-lock.json`, `dependencies-lock.json`, `android/source-manifest.json`, `android/app/build.gradle.kts`, `android/settings.gradle.kts`, `android/app/src/main/AndroidManifest.xml`.
- `android/app/src/main/`, `android/app/src/debug/`, `flutter_ui/lib/`, `flutter_ui/pubspec.yaml`, `scripts/`, `patches/obs-studio/`.
- `out/src/obs-studio/frontend/utility/android-tools.cpp`, `out/src/obs-studio/frontend/OBSApp.cpp`, `out/src/obs-studio/frontend/CMakeLists.txt`, `out/src/obs-studio/frontend/cmake/os-android.cmake` y otros archivos referenciados por los parches.

No leer memoria de conversaciones, rollouts ni historial de chats. El contexto de conversación del autor no es material de revisión.

## Entregable esperado

Hallazgos con severidad EGM (Blocker/Major/Nit), archivo y líneas actuales, recorrido que dispara el problema, evidencia concreta, consecuencia y corrección propuesta. Distinguir defecto confirmado, riesgo por verificar y ausencia de evidencia. No declarar fallos de ejecución sin haberlos observado. Cero hallazgos no significa validación de dispositivo.

## Configuración de ronda 1

- TargetFile: este archivo completo, contrastando las afirmaciones con las fuentes listadas.
- SemanticTarget: `full file`.
- Revisores: `codebase_details`, `design_critic`, `zoom_out`, en contextos nuevos sin heredar turnos.
- Standards: `criterios.md` para todos; adicionalmente `resources/document_standards/zoom-out-standard.md` del paquete EGM para `zoom_out`.
- Una primera ronda de auditoría y resolución documental; cambios y rondas posteriores quedan sujetos a la decisión del usuario. No equivale a convergencia EGM.

## Resolución posterior a la ronda 1

Las primeras 60 líneas conservan el target revisado. El usuario aceptó las ocho correcciones; el estado implementado, mapa de propietarios Qt/Flutter, SDK Flutter fijado, cierre ISO y persistencia se documentan en `remediacion.md`, README y Arquitectura actualizados. La revisión inicial no equivale a una aprobación independiente de esas correcciones ni a convergencia. No se agregan advertencias «pendientes» que describan como vigente el código ya corregido.
