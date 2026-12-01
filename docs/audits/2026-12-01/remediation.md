# Correcciones de la auditoría del 1 de diciembre de 2026

Base: `HEAD 4569f4c` y cambios locales preexistentes, conservados. Las modificaciones de esta tarea son locales; no se creó un commit ni se publicó a GitHub.

Los 2 Blocker, 17 Major y 6 Nit tienen correcciones en el árbol actual. Esto describe implementación y comprobaciones concretas; no constituye una nueva auditoría independiente ni una declaración de convergencia EGM. La auditoría original se conserva como registro de la base revisada.

## Grabación y configuración

| ID | Corrección | Comprobación |
| --- | --- | --- |
| B1 | `fe_stop_record_locked` espera la señal de parada y la inactividad antes de exportar o liberar la salida. Un timeout conserva los propietarios y el archivo. `mp4_output_actual_stop` señala el fin después de vaciar/cerrar el escritor. Los fallos conservan el archivo privado. Los nombres incluyen tiempo monotónico para evitar sobrescrituras entre grabaciones consecutivas. Java comprueba que los MP4 sean legibles antes de publicarlos o recuperarlos. | Samsung: dos grabaciones consecutivas; tres pistas legibles ya dentro del callback; `ffprobe` verifica video y dos pistas AAC con paquetes y duración. FFmpeg decodifica el color esperado. |
| B2 | Se conservan las correcciones locales de guardado por campos modificados y por modo Simple/Avanzado. El bitrate avanzado usa `streamEncoder.json`, sin modificar el bitrate de grabación FFmpeg ni las opciones Simple. Se sincroniza `SimpleOutput.RecTracks`. | Samsung: configuración avanzada intacta al guardar sin cambios, cerrar y reabrir; editar pistas Simple conserva encoder avanzado y bitrate de grabación. |

## Major

| ID | Corrección implementada | Evidencia o límite |
| --- | --- | --- |
| M1 | Qt y Flutter abortan el reinicio si falla `applyChoice`; reabren la sesión y cancelan la reserva de cambio. | Java compilado. No se forzó un fallo de Settings.Global en la app del usuario. |
| M2 | Flutter detiene emisiones y grabación antes de cambiar a Escritorio. Java espera las exportaciones. Los errores de cambio llegan a Dart y la vista previa permanece disponible. También se confirma si hay emisiones adicionales o verticales. | Regresión de reservas/exportaciones y rechazo de cambios con salida activa; sin cambio visual a Qt en la app del usuario. |
| M3 | La reapertura reutiliza libobs ya inicializado; no repite startup ni carga de módulos. El cierre libera escenas, canales y referencias antes de reabrir. | Reinicio real del motor en el mismo proceso, repetido para perfiles Avanzado y Simple. |
| M4 | VTS rechaza cualquier `Origin` web, exige aprobación en Android para emitir tokens, limita tokens a 32 y trabajadores a 4; cierra sockets al parar y permite reiniciar el listener. | Sockets reales en loopback: orígenes HTTPS, localhost y null rechazados; token inválido y plugin anónimo rechazados; quinto cliente rechazado. La aprobación positiva requiere interacción manual. |
| M5 | Cada petición de cámara/micrófono de una fuente requiere aprobación. Se compara esquema, host y puerto con la página principal, también al confirmar. Un iframe de otro origen no recibe acceso. | Pruebas Android de comparación de orígenes; diálogo/permisos de captura pendientes de prueba manual. |
| M6 | La grabación Flutter ofrece MP4/FLV; no ofrece MKV sin muxer disponible. Se elimina el fallback que podía escribir FLV bajo extensión MP4. La configuración MKV independiente de Qt se conserva. | Análisis Dart y MP4 real. |
| M7 | `android-output-keepalive.h` agrega todas las salidas activas para grabación, emisión y multistream. `stop_all` no apaga el servicio si queda una grabación. | Samsung: `stop_all` durante una grabación mantiene keepalive activo. |
| M8 | `NativeBridge.setAppForeground` comunica `onStart/onStop` de Flutter al controlador de reposo de libobs. | Java/JNI compilados; sin medición térmica prolongada en segundo plano. |
| M9 | El decodificador retiene el AImage hasta completar la copia GPU y coordina su liberación con el lector. Se libera el AHB incluso al fallar la preparación OES. Cámara, pantalla y navegador completan la copia GPU antes de devolver el ImageReader al productor. | Compilación ARM64. La espera `glFinish` prioriza propiedad correcta; requiere medir FPS/temperatura con captura real. |
| M10 | Una fence GL acompaña la textura de libobs a MediaCodec y vuelve al productor. Cada consumidor espera al anterior; el productor espera antes de reutilizar la textura. También se destruyen las fences de colas liberadas. | Grabación Surface en Samsung con decodificación del color de composición esperado. No cubre todos los drivers. |
| M11 | NDI conserva receptores con `shared_ptr`, serializa inicio/actualización/cierre y espera a que la salida quede inactiva antes de descargar el runtime. El stride usa `linesize[0]`. Se completa el contrato begin/end de captura de la salida. | Compilación; transmisión y recepción con SDK propietario pendientes. |
| M12 | UVC usa `REAPURBNDELAY` y `poll` acotado; drena cancelaciones antes de reciclar URBs. Inicio y parada comparten mutex y gate de sesión. La parada desde UI se despacha a un hilo. | Compilación; cámara/capturadora USB física pendiente. |
| M13 | El PBO BGRA se mapea con lectura y escritura, sin flags de invalidación incompatibles. Se comprueba el puntero devuelto por map. | Samsung GLES: roundtrip BGRA de píxeles exactos. |
| M14 | El pbuffer sRGB solo se solicita cuando también existe soporte de colorspace para EGLImage; de lo contrario se conserva la ruta lineal. | Compilación y prueba gráfica en Samsung. Falta un dispositivo sin la extensión. |
| M15 | `ObsHost` comparte resolución/cache de URI, publicación MediaStore/SAF, instalación de NDI e información térmica con Qt. Flutter dispone de selector SAF para grabaciones. Los replay clips conservan su copia privada. | Compilación Java. MediaStore y proveedores SAF no se ejercitaron con archivos del usuario. |
| M16 | GeckoView queda registrado con coordenada, revisión Mozilla, SHA-256 y MPL-2.0; se empaquetan avisos y licencia. Scene Switcher usa la revisión del lock. README explica el acceso interno a Qt y retira instrucciones del harness anterior. | Metadatos del POM/AAR local y configuración de empaquetado. |
| M17 | CI usa JDK 21, Flutter fijado, análisis Dart, compilación real de dependencias/libobs/Qt/JNI/Java y APK; ejecuta pruebas térmicas, pacing y bitrate. | Flujo preparado; no ejecutado en GitHub porque no se publicó esta tarea. |

## Nit

| ID | Corrección |
| --- | --- |
| N1 | Se eliminan los escapes de las etiquetas `Pista ${i + 1}`. |
| N2 | Se retiran los controles de monitorización no implementada en Android; el backend informa la limitación y conserva el estado desactivado. |
| N3 | Un fallo de espera de fence completa el trabajo GPU antes de reciclar el slot y evita que quede ocupado para siempre. No se inyectó una pérdida real del contexto GL. |
| N4 | `mImportExec.shutdown()` se ejecuta al destruir FlutterStudioActivity. |
| N5 | Se elimina el motor demo de fases 2–6 y las tres Activities de captura, emisión y editor que lo usaban. Se eliminan sus rutas del servicio y las APIs JNI obsoletas. Los scripts antiguos informan su retiro; las pruebas vigentes usan el motor real. |
| N6 | Se comparten catálogo de plataformas, marco de hojas y diálogo de nombre entre escenas/colecciones. Se elimina el bloque Android duplicado de `SimpleOutput.cpp`. |

## Comprobaciones realizadas

- `python scripts/verify-patch-manifest.py`: **PASS**, 23 parches y 119 entradas. El parche 0023 reproduce los cambios nuevos en el árbol derivado sin modificar `upstream/` ni los parches anteriores.
- `flutter analyze --no-pub`: **PASS**, sin incidencias.
- Compilación incremental ARM64 de libobs, backend OpenGL, obs-outputs y frontend Qt: **PASS**.
- Java/JNI y APK con `-WithOmt -WithSceneSwitcher`: **PASS**, JDK 21.0.10.
- Paquete separado `org.obsandroid.port.egmtest` instalado en Samsung SM-S931B: **PASS**. No se instaló la actualización de la app principal ni se cambiaron sus datos.
- MP4: **PASS**, dos archivos distintos; un video y dos pistas de audio por archivo, duración y paquetes válidos; píxel central decodificado `[0, 0, 254]` para el azul de la escena de prueba.
- Orígenes/autenticación/límite de trabajadores VTS, perfiles, reapertura, keepalive, colecciones, barreras ISO y señales concurrentes: **PASS** en el paquete aislado.
- `test-graphics-device.ps1`: **PASS**, BGRA dinámico, PNG/sRGB, composición, fundido y corte. El test carga solo los módulos necesarios, utiliza un directorio temporal independiente y libera sus fuentes antes de cerrar libobs.
- `test-thermal-policy.ps1`: **PASS**, política térmica, pacing y separación de bitrate configurado/red/térmica. Se actualiza la expectativa antigua del test de preview al contrato existente de 30 FPS normal y 15 FPS severo, sin cambiar esa política de producción.
- `git diff --check` y sintaxis PowerShell de los scripts modificados: **PASS**.

Evidencia local: `out/audit-2026-12-01/`, `out/egm-remediation-2026-11-30/device-regression.json`, `out/egm-remediation-2026-11-30/ffprobe-recordings.json` y `out/phase3/logs/device-graphics-test.log`.

## Límites y propuestas arquitectónicas

No se realizó compilación limpia, ASan/TSan, emisión pública, recepción/envío NDI real, captura USB, prueba manual de proveedores SAF/MediaStore ni una sesión larga de cámara/navegador. La prueba gráfica de consola usa GLES; no equivale a una comprobación visual nueva de la vista Qt en ANGLE ni de equipos sin soporte colorspace.

La separación de bitrate base/red/térmica propuesta en TRIZ sí está implementada y probada. El host comparte las operaciones que habían divergido y el harness alternativo fue eliminado. Un fast-path RGBA hacia MediaCodec, un protocolo de fences nativas para presentar AHB en Qt y reducir las esperas de captura son trabajos de arquitectura/rendimiento adicionales; no se presentan como implementados ni como mejoras medidas por esta corrección.

## Artefacto preparado

APK debug del paquete principal, con OMT y Advanced Scene Switcher: `out/artifacts/OBS-Android-audit-2026-12-01.apk`.

SHA-256: `ad1e506f36e947e47fb4b9ec26d84fbfcd3870b612caa887daf461383f17c6ae`.

Se comprobó en el ZIP del APK la presencia de avisos/licencia GeckoView, OMT y Scene Switcher y la ausencia de las tres Activities retiradas. La app de pruebas aislada fue detenida al terminar; sus resultados y grabaciones se conservan en `out/`.
