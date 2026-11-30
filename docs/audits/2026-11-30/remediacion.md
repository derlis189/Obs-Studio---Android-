# Correcciones EGM — 30 de noviembre de 2026

El usuario aceptó las ocho propuestas de la ronda 1 mediante «APLICA LAS CORRECCIONES». Se aplicaron a código y documentación sobre HEAD `711c1456a24b8e2149ba59f6a4258bc9d97ebf22`, como cambios locales sin commit. `goldfish_review_report-ronda1.md` conserva el diagnóstico anterior a los cambios. La resolución de estas propuestas no equivale a convergencia EGM ni a una nueva aprobación por Goldfish.

## Cambios aplicados

| Hallazgo | Corrección |
| --- | --- |
| EGM-01 | Preview mantiene una referencia fuerte publicada atómicamente; render deja de adquirir `g_fe_mutex`. Start/stop/reconfiguración se serializan con mutex de ciclo de vida. El reinicio espera fuera del mutex del controlador, comprueba errores e intenta restaurar el video anterior; no guarda ajustes fallidos ni permite cambios de video con salidas activas. |
| EGM-02 | La barrera reutilizable `AndroidSessionGate` admite instancias independientes. ISO/replay protege toda la duración de sus operaciones, incluidos los recursos locales retirados de globals; shutdown cierra admisión y espera antes de destruir recursos. |
| EGM-03 | Se comprueban salidas libobs, operaciones ISO/replay y exports Java. Qt verifica/guarda/bloquea UI en su hilo y contabiliza sus seis tipos de workers detached desde el momento de programarlos. El cambio se rechaza con aviso mientras hay trabajo. El proceso `:switch` exige confirmación de preparación y comprueba la muerte del proceso anterior; se retiró el supuesto de cierre basado en 120/220 ms. |
| EGM-04 | Se sustituyó el guardado parcial de cierre por el helper merged compartido, sin bloqueo recursivo. Volumen/mute y selección de escenas marcan cambios. Los filtros no disponibles se conservan una sola vez, también en audio global. |
| EGM-05 | Cambiar colección libera los canales globales 1–6 y carga los de la colección entrante. Guardar borra claves de canales ausentes; una colección guardada sin micrófono no recibe un micrófono de fallback. |
| EGM-06 | El servicio se carga y actualiza conservando tipo, autenticación y campos no editados. Si servidor/clave no cambiaron, el archivo no se reescribe. Los ajustes de autenticación preservados también se entregan al servicio RTMP creado por Flutter. No se probó autenticación contra un servidor real. |
| EGM-07 | Flutter `3.44.4`, revisión `ad70ec4617166f1c38e5d2bfd388af71fda14f06`, Dart `3.12.2`, fijados en el lock. El preflight exige ese SDK incluso con AAR previo. Se compara fingerprint de fuentes/assets/pubspec/locks en lugar de timestamps; un caché sin fingerprint se reconstruye. |
| EGM-08 | README, Arquitectura, Dependencias y Plataformas Móviles describen Flutter predeterminado, Qt alternativo, propietarios por modo, selección de plugins y reinicio de proceso. La auditoría histórica se conserva con nota de revisión posterior. |

Los cambios Qt se preservan en `patches/obs-studio/0015-android-egm-ui-switch-drain.patch` y en el hash actualizado de `android/source-manifest.json`. `upstream/obs-studio` permanece sin modificaciones.

## Correcciones de la ronda 2

Después de una nueva revisión EGM (no limpia), se aceptaron y aplicaron sus tres hallazgos. La resolución es local al código/documentación; no equivale a convergencia de Goldfish ni a una ronda limpia.

| Hallazgo | Corrección posterior |
| --- | --- |
| EGM-R2-01 — contrato de grupos Qt | El loader Flutter combina `sources` y `groups`, deduplica objetos por UUID/nombre y carga las referencias de grupo. El guardado conserva las dos listas separadas, sustituye grupos obsoletos y evita guardarlos también como fuentes normales. Grupos no aparecen como escenas conmutables. Se conservan filtros de plugins no cargados en grupos y fuentes. |
| EGM-R2-02 — error RTMP sin sincronización | Un mutex dedicado protege cada lectura, escritura y borrado de `g_stream_error`; el callback de RTMP no toma `g_fe_mutex`. La regresión publica desde el callback de parada real con 6.000 mensajes de longitudes variables mientras JNI consulta el estado 500 veces. No se probó un servidor RTMP real ni ThreadSanitizer. |
| EGM-R2-03 — cita de barrera incompleta | Se enlazan los logs efectivos de la ejecución inicial y repetida por separado, manteniendo sus conteos reales. |

Evidencia de dispositivo: `ronda-2/device-regression-fixed.json`, PASS en Samsung SM-S931B, API 37, run ID `6d016f67dfbf44c3a96b24e09ea4c794`. La prueba valida renombrado, transformaciones y flags de hijos, deduplicación, eliminación sin resurrección, guardado al detener el motor, persistencia de volumen/mute y la publicación concurrente del error. El caso de grupos usa una colección sintética y no toca datos del usuario.

## Compilación

- Frontend Qt: target `obs-studio` compiló/enlazó con CMake/NDK. Se emitieron siete warnings de inicialización agregada en secciones ajenas a la corrección; no errores. Evidencia: `qt-build.log`.
- APK de regresión: aplicación separada `org.obsandroid.port.egmtest`, C++/JNI/Java reales, build debug. Se instaló y lanzó en Samsung SM-S931B por USB, Android API **37** (observado con ADB; compile/target SDK del proyecto sigue en 36).
- APK final actualizado tras R2: `build-apk.ps1 -FlutterPath C:/dev/flutter -WithOmt -WithSceneSwitcher`, ID `org.obsandroid.port`. Compilación exitosa; evidencia `ronda-2/final-gradle-build.log` y `artefacto.json`. Se conservan OMT y Advanced Scene Switcher en el empaquetado. No se instaló sobre la aplicación habitual.

Artefacto actualizado: `artifacts/egm-2026-11-30/obs-android-egm-arm64-debug.apk`; SHA-256 `FEB1F03CA7CAADA1D2F8CD93D8E1F31F6C6E2888E373EA699BEB5F0437D8EA70`.

## Regresión en dispositivo

**PASS**, run ID `c23facc587af44d9b5d8b13d66644de5`; resultado completo en `device-regression.json`.

La aplicación de diagnóstico usa un proceso `:egmtest` y una carpeta nueva con datos sintéticos. No registra hosts de cámara/micrófono ni inicia salidas de red. Su ImageReader consume realmente los cuadros de Preview; las operaciones se ejecutan contra el libobs y JNI compilados del proyecto.

Se comprobó:

1. Callback de Preview pausado de forma controlada mientras comienza el reinicio de video; el callback continúa y el reinicio termina. Después se completaron seis cambios adicionales de FPS con preview adjunto.
2. Carga A → B con dispositivos/mute diferentes, seguida de C sin audio global. B obtiene su propio audio y C permanece sin canales; guardar C no incorpora el micrófono previo.
3. Ocultar fuente y cambiar volumen/mute, seguido directamente del cierre de motor sin CRUD intermedio: los cambios llegan al JSON. El filtro de plugin no cargado conserva su sentinel y no se duplica tras guardados repetidos.
4. Cambiar tema y cerrar sin cambios de emisión conserva `service.json` byte a byte. Editar explícitamente la clave sintética conserva autenticación, contraseña y campos adicionales.
5. Cambio de interfaz y reconfiguración de video rechazados durante una salida local de video sin red. La comprobación de reposo sí admite la sesión inactiva.
6. Stop ISO pausado después de retirar globals: shutdown espera la operación, la comprobación de cambio de modo la detecta y las consultas ISO posteriores al cierre se rechazan. Esta prueba controla duración de la operación con pistas vacías; no valida finalización de 1/4 grabaciones ISO reales.
7. La reserva Java de cambio de modo se rechaza mientras está contabilizada una exportación y vuelve a admitirse cuando termina.

La instrumentación de barreras está limitada al build Debug (`OBS_ANDROID_EGM_TEST`); las rutas de producción son las mismas que ejercita el test. La aplicación de diagnóstico puede retirarse después de capturar la evidencia; no utiliza las colecciones de la aplicación habitual.

## Otras comprobaciones

- **PASS** `test-session-gate-device.ps1`: la ejecución original registró 3.564 aceptados y 56.436 rechazados en `session-gate-original-result.log`; la repetición R2 registró 2.490 y 57.510, respectivamente, en `ronda-2/session-gate-result.log`. `session-gate.log` conserva la salida del wrapper, no el resultado efectivo.
- **PASS** aplicación limpia de **15 parches** al commit OBS fijado, en copia independiente local; **111/111 hashes LF** coinciden tanto en la reconstrucción como en `out/src/obs-studio` (`reproducibilidad-15.json`). `prepare-source.ps1` acepta el árbol preparado. Esta comprobación no reconstruye todas las dependencias desde cero.
- **PASS** `flutter analyze --no-pub`: sin problemas. No se modificó Dart durante la remediación.
- **PASS** SDK ausente o revisión distinta se rechazan en preflight (`flutter-preflight.log`). El SDK fijado se aceptó en todas las compilaciones.
- **PASS** parseo de scripts PowerShell modificados y `git diff --check` con la configuración normal del repositorio.

## Reproducción

```powershell
& ./scripts/test-session-gate-device.ps1 -Serial '<serial USB>'
& ./scripts/test-egm-device.ps1 -Serial '<serial USB>' -FlutterPath '<raíz del SDK Flutter fijado>'
# El script anterior genera/instala solo org.obsandroid.port.egmtest.
# Generar después el APK habitual, pues comparten la ruta de salida Gradle:
& ./scripts/build-apk.ps1 -FlutterPath '<raíz del SDK Flutter fijado>' -WithOmt -WithSceneSwitcher
```

## Límites y siguiente checkpoint

No se hizo transmisión a servidores públicos, prueba de reconexión/autenticación real, sesión larga, prueba con varios fabricantes ni revisión táctil. No se ejecutó el cambio completo Qt ↔ Flutter desde sus pantallas: se compilaron ambas rutas y se probaron barreras nativas/Java de reposo con fixtures. Tampoco se validó la copia SAF real ni finalización ISO con múltiples codificadores. La prueba de restauración del video ante un fallo real de EGL/driver queda pendiente.

Al cerrar la remediación inicial, los ocho cambios aceptados estaban implementados y las comprobaciones anteriores habían pasado. Todavía no se había ejecutado una nueva ronda EGM; no se declaró convergencia.

## Seguimiento de la ronda 2

La revisión posterior sí se ejecutó por petición del usuario y **no quedó limpia**: 1 Blocker (contrato incompleto de grupos Qt al cargar/guardar en Flutter), 1 Major (carrera preexistente de publicación de error RTMP) y 1 Nit (cita incompleta del log original de barrera). Se reabrió específicamente EGM-04 para grupos. Tras la aprobación posterior, las tres correcciones se aplicaron y validaron; los cambios, límites y evidencia de dispositivo se registran en [el informe actualizado de ronda 2](ronda-2/goldfish_review_report.md). La revisión histórica sigue no limpia y no se declara convergencia hasta otra ronda EGM.
