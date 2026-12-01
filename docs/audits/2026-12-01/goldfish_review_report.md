# Goldfish Annotated Review Report — OBS Android (proyecto completo)

**Fecha:** 1 de diciembre de 2026.\
**Base auditada:** `HEAD 4569f4c` + árbol de trabajo con cambios locales (parches `0017`–`0022` sin commit, `GraphicsDriverSelector.java`, `set-android-renderer.ps1`).\
**Estándar:** [`../2026-11-30/criterios.md`](../2026-11-30/criterios.md).\
**Resultado:** **no limpio**. Hay 2 Blocker, 17 Major y 6 Nit verificados. No hay convergencia EGM.

**Seguimiento posterior:** [correcciones locales, pruebas y límites](remediation.md). El resultado anterior corresponde a la base auditada y se conserva como registro histórico.

## Método

- Hubo cuatro revisores Goldfish independientes, de solo lectura y sin acceso al historial del padre: `codebase_details`, `design_critic`, `zoom_out` e `inventive_catalyst`. Todos terminaron su informe.
- El Elefante (orquestador) volvió a leer en el código cada hallazgo que se conserva aquí. Se descartaron o rebajaron los hallazgos cuya cadena causal no resistió esa lectura (ver la sección *Rebajados / refutados*).
- **Comprobaciones ejecutadas:**
  - `python scripts/verify-patch-manifest.py`: **PASS**, 22 parches y 115 entradas.
  - `flutter analyze --no-pub`: **PASS**, `No issues found!`.
  - Se compiló el APK `-WithOmt -WithSceneSwitcher` y se instaló en un Samsung SM-S931B. Se verificó el brillo de la vista previa Qt en Vulkan (ANGLE) y en GLES.
- **Límites:**
  - No se compiló desde cero ni se ejecutaron sanitizers.
  - No se reprodujeron en el dispositivo las carreras inferidas (grabación, UVC, NDI y encoder).
  - Los revisores no pudieron listar directorios. La correspondencia entre los parches `0017`–`0022` y el árbol la confirmó el orquestador con `verify-patch-manifest.py`.

## Blockers

### EGM-B1 — Flutter publica y borra la grabación antes de que el muxer MP4 termine
- **Código:** `obs-flutter-engine.cpp:1312-1335` (`fe_stop_record_locked`); `plugins/obs-outputs/mp4-output.c:457-460,533-534`; `ObsHost.java:371-391,456-490`.
- **Cadena causal:**
  1. `obs_output_stop()` solo fija `stop_ts`.
  2. El cierre real (`mp4_output_actual_stop`, que escribe el `moov`) ocurre después, cuando llegan paquetes con `dts ≥ stop_ts`.
  3. Sin esperar la señal `stop`, `fe_stop_record_locked` llama a `obs_android_on_recording_finished()`.
  4. `ObsHost` copia el archivo a MediaStore. Si la cantidad de bytes copiados coincide con `src.length()`, ejecuta `src.delete()`.
- **Impacto:** el MP4 publicado puede quedar sin `moov`. Además, el muxer puede terminar de escribir sobre un inodo ya desvinculado, con lo que se pierde la grabación. El riesgo aparece en cada «Detener grabación» en Flutter.
- **Propuesta:** conectar la señal `stop` de `g_rec_out` (o esperar fuera de `g_fe_mutex` a que `!obs_output_active`) y exportar solo después. Agregar una regresión que pare la grabación y valide el MP4 con `ffprobe`.

### EGM-B2 — Al cerrar Flutter, se sobrescribe la configuración de salida de Qt en `basic.ini`
- **Código:** `obs-flutter-engine.cpp:499-521` (lectura), `569-599` (escritura) y `2256` (se llama siempre en `flutterStopEngine`).
- **Cadena causal:**
  1. La lectura usa solo `[SimpleOutput]` y `[AdvOut] RecTracks`.
  2. La escritura copia esos valores sobre `[AdvOut] Encoder/RecFilePath/RecFormat2/FFVBitrate` y `[SimpleOutput] RecEncoder`, sin tener en cuenta `[Output] Mode`.
- **Impacto:** si un usuario configuró Salida Avanzada en Qt, entra a Flutter y vuelve a Qt, pierde encoder, ruta, formato y bitrate de grabación aunque no haya editado nada. Las pistas de Qt en modo Simple (`[SimpleOutput] RecTracks`) tampoco se sincronizan.
- **Propuesta:** persistir solo los campos que se editaron (con un flag de cambios) y respetar `[Output] Mode`. No escribir `basic.ini` al cerrar sin cambios.

## Major

| ID | Hallazgo | Evidencia verificada | Propuesta |
| --- | --- | --- | --- |
| M1 | Si `applyChoice()` falla, la app igual mata y reinicia el proceso. | `QtObsActivity.java:1270-1283`; `FlutterStudioActivity.java:793-813` | Validar y aplicar el driver antes de `beginUiSwitch()`, o abortar y reabrir el gate. |
| M2 | El diálogo «Detener e ir a Escritorio» no detiene nada, desmonta la vista previa y el error se descarta. | `main.dart:466-501`; `obs_bridge.dart:840-844` | Detener salidas y esperar el estado; si falla, volver a adjuntar la vista previa. |
| M3 | `flutterStopEngine` no llama a `obs_shutdown()`. Si se reabre la app en el mismo proceso, `obs_startup()` falla. | `obs-flutter-engine.cpp:2162,2177,2263-2264` | Hacer un shutdown completo, o permitir reentrar si `obs_initialized()`. |
| M4 | `VtsApiServer` no valida `Origin` y entrega tokens sin aprobación. Cualquier página en el teléfono puede controlar el avatar. Pool de hilos sin límite. | `VtsApiServer.java:61,121-142,202-205` | Rechazar `Origin` web, pedir aprobación en la UI, acotar el pool y los tokens. |
| M5 | WebView concede cámara y micrófono sin preguntar a orígenes `vdo.ninja`/`jitsi`/localhost, también dentro de iframes de overlays de terceros. | `BrowserSourceManager.java:533-559` | Opt-in por fuente y validar contra el frame principal. |
| M6 | Se elige MKV, pero se graba MP4 con `mp4_output`. | `obs-flutter-engine.cpp:1473-1474,1507` | Implementar `.mkv` con `ffmpeg_muxer` o quitar la opción. |
| M7 | `stop_all` desactiva el keepalive aunque la grabación siga activa, y `refresh_broadcast_keepalive` no considera `g_rec_out`. | `obs-flutter-studio-ops.cpp:96-108,461` | Un agregador único como `SyncBroadcastKeepalive` de Qt. |
| M8 | Flutter nunca informa el estado de segundo plano: `obs_android_set_app_foreground` solo se llama desde Qt. El reposo `android_bg_idle` no actúa en el modo por defecto. | Ninguna llamada en `java/` ni en `cpp/` de la app; `obs-android.c:9`; `obs-video.c:1165,1233` | Exponerlo en `NativeBridge` y llamarlo en `onStart`/`onStop`. |
| M9 | `AImage_delete` se ejecuta inmediatamente tras adquirir el AHB. El productor puede reescribir el buffer mientras GL lo muestrea. Además, se filtra el AHB si falla `ensure_hw_oes_ready()`. | `android-hw-video.cpp:534-537,591,688`; mismo patrón en `CameraController`/`BrowserSourceManager` | Retener el `AImage` hasta el blit, como hace `ScreenController`, y liberar el AHB fuera del `if`. |
| M10 | No hay fence GPU entre el contexto de libobs y `encoder.egl_ctx`: solo se hace `gs_flush()`. | `obs-video.c:507-509`; `android-encoders.cpp:749-777` | `glFenceSync` en el productor y `glWaitSync` en el encoder. |
| M11 | NDI: `android_ndi_shutdown` hace `dlclose` después de un `obs_output_stop` asíncrono. Copia punteros crudos fuera del mutex y usa un stride fijo `width*4`. | `android-ndi.cpp:732,764-775,816-835` | Esperar a que la salida quede inactiva, usar `shared_ptr` y `linesize[0]`. |
| M12 | UVC: `REAPURB` bloqueante sin timeout, y `stop` llega desde `onReceive`, con riesgo de ANR. `startUvcCapture` no es atómico con `stop_all`. | `android-uvc.cpp:435,496-505,512-529` | `poll` con `REAPURBNDELAY`, reap tras `DISCARDURB` y un solo mutex. |
| M13 | `gs_texture_unmap` lee un PBO que se mapeó sin `GL_MAP_READ_BIT` (intercambio BGRA), lo que es UB en GLES 3.2. | `gl-texture2d.c:201,235-237` | Usar swizzle de textura o mapear con lectura y escritura. |
| M14 | Si el dispositivo no tiene `EGL_EXT_image_gl_colorspace`, el pbuffer sigue en sRGB y el AHB en UNORM. Reaparece el oscurecimiento de la vista previa Qt corregido hoy. | `gl-android-egl.c:145-162,312-317,505-520` | Usar un pbuffer lineal cuando `!image_gl_colorspace_supported`. |
| M15 | `ObsHost` (host en Flutter) se desvió de `QtObsActivity`: `pickNdiLibrary` vacío, `resolveContentUri` es un stub, no hay exportación SAF ni `thermal_headroom`. | `ObsHost.java:305-343,371-410,521-531` | Un único host compartido por los dos modos. |
| M16 | Licencias y documentación: GeckoView (MPL-2.0) no figura en ningún documento ni lockfile (0 coincidencias). Advanced Scene Switcher falta en el lock. `README` dice que `.QtObsActivity` se puede lanzar, pero no está exportada. | `build.gradle.kts:63`; `docs/LICENCIAS.md`; `dependencies-lock.json`; `README.md:16,47` | Registrar las dependencias y licencias y corregir el README. |
| M17 | El CI usa JDK 17 (la documentación pide 21) y solo corre `gradlew help`. No compila Java/C++ ni corre `flutter analyze`. | `.github/workflows/android-ci.yml:31-33` | Alinear el JDK y agregar `flutter analyze` y compilación Java. |

## Nit

| ID | Hallazgo | Evidencia |
| --- | --- | --- |
| N1 | Las etiquetas muestran literalmente `Pista ${i + 1}` por el `$` escapado. | `main.dart:3732`; `studio_pro_widgets.dart:879` |
| N2 | El control de monitorización tiene 3 estados aunque Android usa `null-audio-monitoring`; «Solo monitor» salta a 2. | `studio_pro_widgets.dart:843`; `obs-flutter-engine.cpp:1756` |
| N3 | Si `glClientWaitSync` devuelve `GL_WAIT_FAILED`, el slot nunca se libera y la fuente RGBA se congela. | `android-rgba-frame.cpp:204-206` |
| N4 | `mImportExec` no se apaga en `onDestroy`. | `FlutterStudioActivity.java:56,1180-1182` |
| N5 | Harness legado de Fases 2–6 (unas 500 líneas) y 3 probes de debug obsoletas; `test-capture-device.ps1` sigue citado en el README. | `obs-session.cpp:1297-1815`; `android/app/src/debug/` |
| N6 | Duplicaciones en Dart (`_kQuickPlatforms`, marcos de hojas, diálogos de nombre) y un `#ifdef __ANDROID__` duplicado en `SimpleOutput.cpp`. | Ver el informe de `zoom_out` |

## Contradicciones estructurales (TRIZ, `inventive_catalyst`)

1. **Zero-copy vs. contrato NV12:** el pipeline hace RGBA → NV12 → RGB (shader del encoder) → YUV (MediaCodec). Conviene un fast-path RGBA hacia la Surface del encoder, con fence.
2. **Aislamiento por proceso vs. un solo plano de control:** dos hosts Java y tres motores C++ (Qt, Flutter y el harness legado). Conviene un `ObsHost` único y eliminar el harness.
3. **Optimización GPU vs. sincronización:** la vista previa Qt entrega el AHB sin fence al consumidor, y `AndroidRgbaFrame` hace `memcpy` bajo el mismo mutex que el hilo gráfico. Conviene usar slots con estado y un native fence fd.
4. **Ahorro térmico vs. bitrate dinámico:** el factor térmico multiplica sobre el bitrate ya reducido por congestión (`android-encoders.cpp:284-303`). Conviene separar base, red y factor térmico.

## Rebajados / refutados

- **Interbloqueo `g_fe_mutex` y `obs_reset_video`:** refutado. La vista previa usa `atomic_load` y el reset libera el mutex.
- **Omitir `gs_enter_context`/`gs_begin_frame` en `obs-video.c`:** correcto. `device_begin_frame` no hace nada en `libobs-opengl`.
- **`COPY_TYPE_ARB`:** correcto. El único par de formatos distintos posible es `SRGB8_A8` ↔ `RGBA8`, que es compatible, y existe fallback por FBO.
- **`cur_render_target` persistente:** correcto en el caso nominal, porque cada textura tiene su propio FBO. El borde de un fallo de `glFramebufferTexture2D` queda como riesgo menor.
- **`gl_hot_success` y errores GL «pegajosos»:** rebajado a observación. Depende de que ocurra antes un error GL real. Se recomienda verificar `ptr` de `glMapBufferRange` en lugar de `gl_success()`.
- **UAF en `usbfs` tras `DISCARDURB`:** rebajado. usbfs copia los datos al usuario en el reap, así que se conserva solo el riesgo de bloqueo (M12).
- **`WRITE_SECURE_SETTINGS` y componentes exportados:** sin superficie IPC. Solo `LauncherActivity` está exportada y el selector valida y revierte.
- **Grupos Qt, error RTMP y `ModeSwitchActivity` con espera fija:** siguen corregidos, como se verificó en la ronda 3 del 30/11.

## Prioridad sugerida

1. **B1** (pérdida de grabaciones) y **B2** (configuración de Qt pisada).
2. **M1, M2, M6 y M7:** fallos visibles para el usuario con arreglos acotados.
3. **M4 y M5:** fronteras de confianza.
4. **M8–M14:** robustez nativa y GPU.
5. **M15–M17:** deuda de paridad, licencias y CI.
