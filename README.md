# OBS Studio nativo para Android (ARM64)

Port experimental y nativo del **motor `libobs` original completo** para Android ARM64, con backend gráfico adaptado a **EGL / OpenGL ES 3.2**, frontend móvil **Flutter Mobile Studio** (por defecto), interfaz completa **Qt 6.9.3** intercambiable, **Estudio Vertical 9:16 simultáneo**, decodificación multimedia **Zero-Copy GPU (`AMediaCodec → AHardwareBuffer → OES`)**, núcleo nativo en **Rust + ARM NEON**, y plugins de producción en vivo.

- **Comunidad y soporte (Telegram):** [t.me/obsmobileandroid](https://t.me/obsmobileandroid) — puedes enviar ahí los problemas que tengas con la app, adjuntar el registro de diagnóstico o hacer cualquier consulta.
- **Base upstream fijada:** [`obsproject/obs-studio`](https://github.com/obsproject/obs-studio/tree/0c790bd0151fb9f574867e025ecf57e6eedc58e2) (`0c790bd0151fb9f574867e025ecf57e6eedc58e2`, observado el 23 de noviembre de 2026). El checkout oficial permanece intacto en `upstream/`; la serie reproducible de **51 parches** (`0001`–`0051`, 171 entradas verificadas) se aplica sobre `out/src/obs-studio`.
- **No es una versión oficial de OBS Project.** Requiere Android ARM64 con soporte de EGL / GLES 3.2.

---

## Novedades recientes destacadas

- **Estudio Vertical 9:16 simultáneo (Flutter y Qt):** escenas verticales independientes (`720×1280` / `1080×1920`), **Copiar Programa**, editor táctil con pellizco/arrastre y **Perspectiva 3D**, **Vínculos** automáticos por escena horizontal (con sincronización de transiciones y **Moscas**), vista previa 9:16 a pantalla completa (incluyendo primer fotograma de fuentes locales antes de emitir), emisión simultánea, grabación y **Backtrack** (15–120 s).
- **Lienzo general vertical en Flutter (`1080×1920`):** la textura de vista previa principal adapta dinámicamente su relación de aspecto al cambiar `baseW × baseH` en caliente, evitando deformaciones en configuraciones verticales.
- **Reproducción multimedia Zero-Copy GPU (`0048`–`0051`):**
  - Pipeline `AMediaCodec → AImageReader (AHardwareBuffer) → EGLImageKHR → GL_TEXTURE_EXTERNAL_OES` con recorte exacto Codec2 (`AMEDIAFORMAT_KEY_DISPLAY_CROP`) y respaldo automático a ByteBuffer NV12 y FFmpeg SW.
  - **Rotación automática (`0° / 90° / 180° / 270°`)** de videos grabados verticalmente con el celular (`displaymatrix`).
  - **Transparencia alfa WebM VP8/VP9 (8 bits)** en la ruta nativa de FFmpeg sin requerir `libvpx`.
  - Búsqueda (`seek`) en pausa, bucles continuos a 30 FPS sin congelamientos y compatibilidad con entradas de red **RTMP / RTSP**.
- **Eficiencia térmica, reposo y núcleo Rust / ARM NEON:**
  - Pausa en segundo plano (Flutter y Qt, `~4,4 %` CPU en reposo), límite de refresco a 30 Hz en paneles GeckoView, **Pantalla negra / Modo Directo Seguro**, avisos y gobernador térmico opcional (`ADPF` + `android_thermal_bitrate`).
  - Núcleo nativo en **Rust (`#![no_std]`, LTO fat + ARM64 NEON)** con `36` funciones exportadas: `bitstream` (Annex-B H.264/HEVC SPS/VPS/IDR), `usb_proto` (descriptores/payload UVC ISO/Bulk + PTP/MJPEG), `audio_dsp` (decimación/VAD LocalVocal 16 kHz + alfa HTML NEON), `net_proto` (VMC/OSC UDP iterativo + Head Euler, RFC 6455 WS + comparación tiempo constante, PTZ VISCA/Pelco-D), `ringbuf`, `srtla_native`, `voice_modulator`, `ws_codec` y rutas SIMD en `audio-levels` / `media`.
- **Plugins móviles y automatización (`-WithMobilePlugins`):** Director automático (Advanced Scene Switcher en Qt + alternancia A/B en Flutter), **Director por voz** (2 micrófonos), **MIDI nativo**, **LocalVocal · Subtítulos locales con Whisper**, **Filtro Shader GPU personalizado**, **Monitor de Audio (AAudio)**, **SRTLA v2** (bonding experimental Wi-Fi + datos móviles), **OMT**, **Waveform 1.9.1** y **HTML Source 0.1.0**.
- **Paneles de navegador GeckoView y Multichat:** paneles personalizados compartidos entre Flutter y Qt con teclado táctil estable, **Multichat** de hasta 6 canales combinados (YouTube, Twitch, Kick) con 10 diseños y **Chat flotante de juegos** (overlay transparente click-through).

---

## Dos interfaces sobre el mismo motor `libobs`

La APK abre **Flutter Mobile Studio** por defecto desde `LauncherActivity` y permite cambiar al frontend completo **Qt 6.9.3** desde la barra superior (reiniciando la sesión cuando no hay salidas ni exportaciones activas):

| Capacidad | Flutter Mobile Studio | Qt 6.9.3 Completo |
|---|---|---|
| Escenas, fuentes, filtros, colecciones, perfiles y Modo Estudio (`CUT/TR`) | Sí (táctil de una mano + plantillas) | Sí (escritorio completo) |
| **Estudio Vertical 9:16** (escenas, vínculos, editor táctil, emisión/grabación/Backtrack) | Sí (pestaña **Vertical**) | Sí (**Herramientas → Producción en Vivo**) |
| **Paneles de navegador (GeckoView)** y **Multichat** (hasta 6 canales) | Sí (pestaña **Paneles**) | Sí (docks compartidos con Flutter) |
| **Recorte táctil sin teclado ni mouse** (`±1 / ±10 px` con vista previa) | Sí | Sí |
| **Plugins móviles** (Director A/B y voz, MIDI, LocalVocal, Shader, Monitor AAudio, SRTLA) | Sí (panel **Plugins**) | Sí (incluye macros Advanced Scene Switcher y OMT Output) |
| **Moscas (DSK)**, gráficos animados, VTuber, quita-fondos IA, Replay, ISO y Multistream | Sí (controles integrados) | Sí (menú completo `Herramientas`) |

---

## Catálogo de funciones de producción en vivo

### Producción, Gráficos y VTuber
- **Director Deck y Modo Directo Seguro:** switcher táctil de un toque (Programa / Previa / Transición / Replay / Título / Silenciar), bloqueo táctil para eventos largos y modo **Pantalla negra** (atenúa la pantalla y suspende la vista previa sin detener la emisión).
- **Plugins de video integrados (ARM64 / GLES 3.2):** `obs-composite-blur` (Gaussian/Kawase/Tilt-Shift/Pixelate), `obs-source-clone`, `obs-downstream-keyer` (Moscas siempre encima), `obs-advanced-masks`, `obs-stroke-glow-shadow`, `Waveform 1.9.1`, `HTML Source 0.1.0`, `Move Transition`, más módulos opcionales `OMT` (`-WithOmt`) y `Advanced Scene Switcher` (`-WithSceneSwitcher` / `-WithMobilePlugins`).
- **Generador Avanzado de Títulos y Gráficos:** motor GPU 30 FPS con 8 plantillas, 7 animaciones de entrada, 4 de salida, shimmer, ticker, Marcador Deportivo, Lower Third, Cronómetro/Temporizador, Biblia RV1909 offline y **Fecha, Hora y Clima** (Open-Meteo, 6 diseños).
- **VTuber Pro v2:** captura WebGL zero-copy (`HardwareBuffer` side-by-side alpha-pack sin `glReadPixels`), seguimiento facial local **MediaPipe Face Landmarker (52 ARKit Blendshapes)** y **Hand Landmarker (2 manos + dedos)**, animaciones `.vrma`, toggles Live2D (`.cdi3.json`), estados `.veadomini`, marionetas **Inochi2D (`.inp`/`.inx`)**, protocolo **VMC** (`UDP :39539`) y **VTube Studio WebSocket (`:8001`)**.
- **Llamadas e Invitados WebRTC:** sala automática en 1 toque (QR / WhatsApp con transparencia) o invitados individuales con captura GPU zero-copy y layouts automáticos (`Pantalla completa`, `Lado a lado`, `2×2`, `PIP`).

### Capturas, Cámaras, Audio y Color
- **Cámaras y Pantalla Zero-Copy:** cámaras Android independientes simultáneas (`Camera2 → AHardwareBuffer`), **captura USB UVC** NV12 directa a `libobs` con selección de modo/FPS, y **Pantalla (Android)** con autorización directa por sesión.
- **Quitar Fondo / Bokeh IA:** filtro GPU con MediaPipe GPU Delegate y PBO doble asíncrono aplicable a cualquier fuente de video.
- **Audio y Voz:** Audio Pro (cadena limpia en 1 toque), **Modulador de voz** (núcleo Rust), **LocalVocal** (transcripción local con Whisper), **Monitor de Audio (AAudio)** y **Ruedas de color (LGG)**.
- **Control PTZ:** VISCA sobre IP (UDP/TCP), ONVIF Profile S (SOAP + WS-Discovery), Pelco-D y soporte nativo para mando **PlayStation DualShock 4 / DualSense** (Bluetooth/USB).

### Grabación, Replay y Salidas en Red
- **Doble emisión simultánea y Multistream:** RTMP/RTMPS (H.264 / HEVC / AV1 por MediaCodec Surface, `android_cpu_h264`, `obs_x264`, AAC 128–320 kbps), **SRT** (Caller/Listener), **SRTLA v2** (bonding Wi-Fi + datos móviles), **RIST**, **NDI** (entrada mDNS y salida RGBA/audio con runtime ARM64 importable), **OMT** y salida **HDMI / Miracast**.
- **Grabación ISO y Mosaico 2×2:** hasta 4 pistas MP4 independientes con AAC compartido o modo Mosaico 2×2 en un único codificador GPU (finalización asíncrona).
- **Repetición Instantánea (Instant Replay) y Backtrack 9:16:** ring buffer de hasta 60 s (15–120 s en vertical) con exportación MP4 asíncrona y reproducción en cámara lenta.
- **Control Remoto Web y Respaldos:** servidor web local con QR en puerto `4455` (token efímero por sesión) y respaldo/restauración `.zip` con redacción automática de claves RTMP/SRT/PTZ.

---

## Rendimiento térmico verificado (Samsung SM-S931B)

Mediciones reales de **600 segundos (10 minutos)** emitiendo simultáneamente **Horizontal `1920×1080 @ 30 FPS (6000 kbps)`** + **Vertical `720×1280 @ 30 FPS (3500 kbps)`** hacia receptores RTMP locales con escenas multimedia en bucle y panel de navegador Facebook visible (`org.obsandroid.port.egmtest`, sin credenciales):

| Etapa (18/12/2026) | CPU `test_main` | Render medio / pico | Batería inicio → fin (máx) | Superficie SKIN | Nivel térmico máx | Cuadros H / V (600 s) | Perdidos / Descartados |
|---|---:|---:|---|---|---:|---:|---:|
| Referencia SW inicial | `~133 %` | `6,52 ms` | `36,9 → 40,0 °C` (+3,1) | `38,0 → 40,6 °C` | `1` *(a 6m58s)* | `18.000 / 18.000` | `0` |
| ByteBuffer `AMediaCodec` (`0048`) | `86,64 %` | `7,52 / 9,84 ms` | `41,3 → 41,5 °C` (42,4) | `41,2 → 41,2 °C` | `2` | `18.000 / 18.000` | `0` |
| Zero-Copy OES (`0049`) | `68,02 %` | `3,19 / 4,96 ms` | `39,4 → 40,7 °C` (40,7) | `40,2 → 40,4 °C` | `1` | `18.000 / 18.000` | `0` |
| **OES + Rotación + WebM alfa (`0050`–`0051`)** | **`56,73 %`** | **`2,11 / 2,63 ms`** | **`37,0 → 37,9 °C` (37,9)** | **`37,9 → 38,0 °C`** | **`0`** | **`18.000 / 18.000`** | **`0`** *(máx gap `34 ms`)* |

> *Nota metodológica:* la corrida final (`0050`–`0051`) inició con la batería más fría (`37,0 °C` frente a `39,4 °C` en `0049`), lo cual influye en el techo térmico. En el perfil de hilos (`t=590 s`), `obs_graphics_thread` bajó a **`6,0 %`** y los dos decodificadores `mp_media_thread` a **`1,7 % + 1,8 %`**. En la prueba multimedia aislada pasaron **56/56** verificaciones (rotación 9:16, filtros, pausa/seek, WebM VP9 alfa, RTMP/RTSP, teclado Flutter y Qt). Ver detalle completo en [HANDOFF-GEMINI-2026-12-18.md](docs/HANDOFF-GEMINI-2026-12-18.md) y [VERIFICACION-MULTIMEDIA-2026-12-18.md](docs/VERIFICACION-MULTIMEDIA-2026-12-18.md).

---

## Compilar y probar

### Requisitos
- Git, **Android SDK 36**, **NDK `29.0.14206865`**, **JDK 21** (en Windows se puede apuntar `JAVA_HOME` al JBR de Android Studio), Ninja, Gradle `8.13`, **Flutter 3.44.4 / Dart 3.12.2** (revisión fijada `ad70ec4617166f1c38e5d2bfd388af71fda14f06`), y Rust (`aarch64-linux-android`) para el núcleo nativo.
- **Qt 6.9.3** para Android ARM64 y MinGW anfitrión en `tools/qt6/6.9.3/android_arm64_v8a` y `tools/qt6/6.9.3/mingw_64`.
- CMake `3.30.8` se descarga con verificación SHA-256 mediante `bootstrap-tools.ps1`. Las versiones exactas están fijadas en `source-lock.json` y `dependencies-lock.json` (ver [Dependencias](docs/DEPENDENCIAS.md)).

### Compilación completa (PowerShell)
```powershell
& .\scripts\fetch-source.ps1
& .\scripts\bootstrap-tools.ps1
& .\scripts\build-dependencies.ps1
& .\scripts\build-stream-dependencies.ps1
& .\scripts\build-frontend-dependencies.ps1
& .\scripts\build-srt.ps1
& .\scripts\build-rist.ps1
& .\scripts\build-vlc-dependencies.ps1
& .\scripts\prepare-source.ps1
& .\scripts\build-libobs.ps1 -Frontend

# APK estándar (o añadir -WithMobilePlugins para OMT + Advanced Scene Switcher + Whisper)
& .\scripts\build-apk.ps1
# APK aislada de pruebas (paquete org.obsandroid.port.egmtest, sin tocar la app principal):
# & .\scripts\build-apk.ps1 -RegressionApp -WithMobilePlugins
# Compilación Release (R8/ProGuard + firma por variables de entorno):
# & .\scripts\build-apk.ps1 -BuildType Release
```

### Verificación de parches y pruebas
```powershell
# 1) Comprobar la serie completa de 51 parches OBS y 171 entradas del manifiesto (0 drift)
python scripts/verify-patch-manifest.py --local-source upstream/obs-studio --check-local-tree out/src/obs-studio

# 2) Análisis y pruebas unitarias de Flutter (25 pruebas)
Push-Location flutter_ui; dart analyze lib test; flutter test --no-pub -r expanded; Pop-Location

# 3) Pruebas aisladas en dispositivo (sobre org.obsandroid.port.egmtest)
& .\scripts\test-egm-device.ps1 -Serial '<serial ADB>'
python scripts/test-media-preview-device.py --serial '<serial ADB>' --out out/media-check --rtmp --rtsp
python scripts/test-thermal-dual-output.py --serial '<serial ADB>' --seconds 180 `
  --h-port 19753 --v-port 19754 --chat-port 19755 --auto-start-streams --out out/thermal-check
```

El APK debug queda en `android/app/build/outputs/apk/debug/app-debug.apk`. Para instalar sin perder datos locales usa `adb -s '<serial>' install -r <apk>` y abre `org.obsandroid.port/.LauncherActivity`.

---

## OMT y operación en red

- **OMT (`-WithOmt` / `-WithMobilePlugins`):** requiere .NET 8 SDK (`& .\scripts\build-omt.ps1`). Recibe mediante **OMT Source** (`omt://IP:puerto`, TCP 6400 por defecto) y envía desde **Herramientas → OMT Output Settings** en Qt (admite direcciones directas y `DiscoveryServer` en `files/omt/settings.xml`).
- **SRT / SRTLA:** con datos móviles usa **Caller** (CGNAT suele bloquear **Listener**). **SRTLA v2** solicita Wi-Fi y datos móviles simultáneamente hacia un receptor compatible que reenvíe a un servidor SRT.
- **NDI:** requiere red con mDNS (UDP 5353) e importar el runtime ARM64 desde la app (para emitir el Programa el runtime debe incluir `NDIlib_send_create`, `NDIlib_send_send_video_v2` y `NDIlib_send_send_audio_v2`).
- **Control Remoto Web:** **Herramientas → Salidas y Red → Control Remoto Web (QR)…** en puerto TCP `4455` con token efímero por sesión (usar en Wi-Fi de confianza).

---

## Documentación

- [Índice completo de documentación](docs/README.md)
- [Arquitectura actual y glosario](docs/ARQUITECTURA.md) · [Dependencias y comandos](docs/DEPENDENCIAS.md) · [Licencias y distribución](docs/LICENCIAS.md)
- **Informes más recientes (diciembre 2026):**
  - [Informe térmico 10 min, Zero-Copy OES, rotación y estado actual](docs/HANDOFF-GEMINI-2026-12-18.md)
  - [Verificación multimedia 56/56 (rotación 9:16, vista previa inactiva, WebM alfa, RTMP/RTSP y Qt)](docs/VERIFICACION-MULTIMEDIA-2026-12-18.md)
  - [Handoff técnico Zero-Copy OES y lienzo vertical Flutter](docs/HANDOFF-CODEX-2026-12-18.md)
  - [Plugins móviles y automatización (LocalVocal, MIDI, Director, Shader, Audio Monitor, SRTLA)](docs/PLUGINS-MOVILES-2026-12-17.md)
  - [Estudio Vertical 9:16 (Flutter y Qt)](docs/ESTUDIO-VERTICAL-2026-12-04.md)
  - [Multichat](docs/MULTICHAT.md) · [Waveform y HTML Source](docs/PLUGINS-WAVEFORM-HTML-SOURCE.md) · [Firefox GeckoView y reposo](docs/FIREFOX-Y-REPOSO.md) · [Cámara USB UVC](docs/CAMARA-USB-UVC-FPS-2026-12-15.md)
  - [Recorte táctil](docs/VERIFICACION-RECORTE-TACTIL-2026-12-04.md) · [Plantillas de escenas](docs/PLANTILLAS-DE-ESCENAS.md) · [Base común móvil Android/iOS](docs/PLATAFORMAS-MOVILES.md) · [Spike iOS](ios/README.md)
