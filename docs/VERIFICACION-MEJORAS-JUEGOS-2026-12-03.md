# Mejoras de rendimiento inspiradas en ports de juegos

Fecha: 3 de diciembre de 2026. Cambios locales sobre `a182c22`, sin publicar.

## Captura de overlays transparentes

Las fuentes de navegador tienen la opción **Optimizar captura según tamaño y carga**, activada por defecto y desactivable en sus propiedades. El renderizador observa el mayor tamaño usado por la fuente durante ventanas de dos segundos. Considera el escalado de salida y usa pasos conservadores de 25%, 50%, 75% y 100%; un uso mayor aumenta inmediatamente la indicación y solicita otro cuadro incluso si la página está quieta. Java la consulta cada 100 ms cuando hay cuadros para capturar. Los filtros que renderizan a tamaño completo mantienen la captura completa.

`PixelCopy` escala únicamente el bitmap de destino. El WebView conserva su tamaño y viewport CSS; la fuente OBS conserva sus dimensiones y transformaciones. El bitmap conserva RGBA con alfa premultiplicado y el shader existente. Interactuar y VTuber no usan esta reducción. Las fuentes opacas conservan su ruta HardwareBuffer existente.

La ruta transparente sigue teniendo una copia CPU hacia AHardwareBuffer. Esta mejora reduce los píxeles transferidos para fuentes que se muestran pequeñas; no se presenta como una nueva ruta íntegramente GPU ni como una reducción de consumo ya medida.

## Presupuesto según trabajo medido

`SourceWorkBudget` mide los trabajos completados con una media móvil. Navegador registra latencia de servicio y coste de entrega JNI; gráficos registra el render y la entrega; segmentación y seguimiento registran el trabajo de inferencia. Los límites solicitados y térmicos siguen siendo techos. No se acumulan cuadros pendientes y la recuperación es gradual, con intervalos de dos segundos. Los relojes de animaciones siguen usando tiempo real.

La captura adaptable puede limitarse hasta 8 FPS por carga. No altera los FPS, resolución o bitrate configurados de la emisión. El control de inferencia tampoco sustituye el límite térmico existente. El informe de salud incluye `browser_work`, `graphics_work`, `segmentation_work`, `tracking_work` y `production_work`.

## Preparación de recursos

Una cola de hasta 32 referencias débiles prepara imágenes y colores con filtros gráficos conocidos antes de iniciar salidas. No activa cámaras, páginas, decodificadores, audio ni plugins arbitrarios. Procesa como máximo una fuente cada 500 ms, con el equipo sin restricción térmica o Eco; se suspende mientras hay salidas de video activas. Se inicia tanto en Qt como en el motor compartido por Compose/Flutter. Usa el tick gráfico con adquisición explícita del contexto, incluyendo las fuentes existentes y los eventos de canvas.

El destino temporal es de 64×64. Se rechazan fuentes mayores de 1920×1080 o con más de cuatro filtros. Un presupuesto conservador estimado de 32 MiB por sesión considera la imagen y dos intermediarios por filtro; no es una medición exacta de la memoria privada del driver o de cada filtro. La cola y el destino se liberan al preparar el cierre. Durante una emisión, Preview utiliza su render normal.

## Audio de auriculares

El monitor AAudio solicita inicialmente dos ráfagas del dispositivo. Si el driver informa nuevos underruns, amplía una ráfaga hasta ocho y respeta la capacidad del stream. Tras 30 segundos estables, intenta reducir una ráfaga hasta el nivel inicial. Las llamadas de configuración se hacen desde el productor, fuera del callback de audio.

El callback permanece sin asignaciones de memoria ni mutex. Los diagnósticos distinguen underruns del driver, falta de muestras en la cola, cuadros descartados y duración máxima del callback. Una desconexión se señala atómicamente y el productor intenta reabrir el stream en el siguiente bloque. El cierre y la escritura se serializan; los índices se inicializan antes de iniciar el callback.

Esto afecta al monitor de auriculares. No sustituye los codificadores ni cambia el audio enviado por RTMP.

## PGO: instrumentar, entrenar y optimizar

El motor y JNI comparten modos `OFF`, `GENERATE` y `USE`, compatibles con ThinLTO. El modo normal sigue siendo `OFF`. Los scripts comprueban que ambos usan el mismo modo y, en `USE`, el mismo hash de perfil. Una compilación de motor interrumpida invalida su marca de empaquetado. Sustituir un perfil provoca la reconfiguración y recompilación, usando una copia identificada por su hash.

`ObsApplication` hereda de QtApplication y configura `LLVM_PROFILE_FILE` antes de cargar las bibliotecas instrumentadas. Cada DSO tiene un runtime de perfil privado y un exportador. El receptor de exportación solo se incluye en debug; vuelca una vez por módulo y proceso, evitando contar nuevamente el mismo snapshot al terminar el proceso. Los perfiles quedan en el almacenamiento privado de la app.

```powershell
# Genera un APK de entrenamiento en un paquete separado.
& .\scripts\build-pgo.ps1 -Stage Training -WithOmt -WithSceneSwitcher

# Instalar ese APK, abrirlo y ejercitar escenas, overlays, filtros y salidas locales.
# Al finalizar una sesión representativa, exportar una vez por proceso.
python .\scripts\collect-pgo.py --serial '<serial ADB>'

# Compilar usando perfiles obtenidos en el teléfono.
& .\scripts\build-pgo.ps1 -Stage Optimized -Profile '.\out\pgo\collected\obs.profdata' -WithOmt -WithSceneSwitcher

# Volver a compilación normal.
& .\scripts\build-pgo.ps1 -Stage Baseline -WithOmt -WithSceneSwitcher
```

El recolector usa ADB `run-as`, conserva la procedencia y fusiona con `llvm-profdata` del NDK fijado. No extrae rutas arbitrarias del archivo TAR. No instalar una compilación de entrenamiento para uso habitual: la instrumentación agrega trabajo.

## Verificación local

- `scripts/test-source-performance.ps1`: PASS; carga, recuperación, concurrencia, límites de FPS, dimensiones de captura, buffers de audio y presupuesto de precarga.
- `scripts/test-thermal-policy.ps1`: PASS; política térmica, pacing de preview y separación del bitrate de red/térmica.
- Serie de 29 parches aplicada sobre un clon local del commit oficial fijado: PASS; 122 hashes del manifiesto coinciden.
- Compilación incremental ARM64 de libobs y Qt: PASS.
- Java/JNI y APK debug final con OMT y Advanced Scene Switcher: PASS.
- `scripts/test-pgo-toolchain.py`: PASS; ARM64/ThinLTO en `GENERATE` y `USE`, runtimes privados por DSO, reconstrucción al cambiar de perfil y rechazo de perfiles inexistentes. Usa un perfil sintético del fixture; no entrena ni mide OBS.
- JNI real instrumentado en un directorio separado: PASS; compilación, enlace y exportador presentes. El runtime LLVM no se exporta entre DSOs.
- Árbol real libobs/Qt configurado con `GENERATE` en un directorio separado: PASS; flags y exportadores generados. No equivale a compilar o ejecutar un APK de entrenamiento completo.
- APK: integridad ZIP, firma v2 y alineación de segmentos de carga de 16 KiB en sus 58 bibliotecas ARM64: PASS. Los nuevos símbolos JNI están presentes. La instrumentación PGO está desactivada en el APK entregado.
- Sintaxis de PowerShell/Python y `git diff --check`: PASS.
- El parche anterior de Composite Blur estaba colapsado en una sola línea. Se restauraron sus saltos de línea; el contenido aplanado coincide exactamente con el original.

Las pruebas ADB posteriores se detallan a continuación. Quedan pendientes una comparación de 30–60 minutos con la misma escena, brillo, red y estado inicial, la escucha física con auriculares y cargas de IA/seguimiento representativas. No se midió ahorro de batería o temperatura frente a una versión anterior ni se probó emisión pública.

El flujo PGO está preparado, pero falta entrenarlo con cargas representativas del teléfono y comparar el resultado con `OFF`. No se entrega un APK supuestamente optimizado con perfiles sintéticos.

## Instalación y pruebas ADB

Samsung SM-S931B, Android 17 / API 37, Adreno 830. Se instaló el APK final con `adb install -r`. La app principal conservó todos los valores de `obs_android_prefs` y volvió a la escena original en Compose. Se respaldaron sus archivos antes de actualizar. La regresión general y las pruebas adaptativas usaron `org.obsandroid.port.egmtest`; los permisos temporales fueron revocados.

| Prueba | Resultado observado |
| --- | --- |
| Regresión del motor | PASS; grupos, colecciones, reapertura, barreras de cierre y dos MP4 finalizados con una pista de video y dos AAC por archivo |
| Diagnósticos GLES y ANGLE | PASS; importación AHB, alfa, fences y H.264 Surface en procesos separados |
| Composición/transparencia, paquete aislado | PASS, 25 s a 1280×720; 30 FPS reportados, rojo/opacidad media/transparencia correctos y tono de navegador recibido |
| Captura adaptativa y página estática | PASS, 35 s: 640×360 → 1280×720 al agrandar → 640×360; captura suspendida al ocultar y reanudada al mostrar |
| Precarga | PASS; una fuente preparada antes de iniciar salidas, aproximadamente 0,408 ms en esa ejecución |
| Monitor AAudio | PASS de ejecución; 9.690 callbacks, cero underruns del driver y cero cuadros descartados. Antes de ocultar la fuente, solo hubo 384 cuadros iniciales sin muestras. El intervalo oculto genera silencio intencional y aparece en el contador de falta de muestras |
| App principal con configuración conservada | PASS, 25 s a 1280×720; 30 FPS reportados, máximo de los tiempos medios de composición muestreados 2,168 ms |
| Grabación y RTMP | PASS; dos destinos exclusivamente locales, codificador compartido, MP4 y FLV recibidos. Se decodificaron completos video y audio de los tres archivos de cada prueba sin errores |
| Estado final | App principal abierta con su escena original; pruebas detenidas, sin redirecciones ADB pendientes ni excepciones fatales en el registro del proceso final |

La temperatura de batería de la última prueba pasó de 35,1 a 36,7 °C mientras el teléfono cargaba por USB; el estado térmico Android se mantuvo en 0. Esto no demuestra ahorro térmico.

La primera comprobación de colores falló porque el fixture utilizaba una URL de archivo bloqueada por las restricciones existentes de WebView. El fixture se sirve ahora mediante HTTP de localhost, sin habilitar acceso general a archivos. La prueba física también detectó que la precarga no estaba conectada al arranque Compose/Flutter y dependía de un callback de composición que podía no ejecutarse en reposo. Ambas rutas se corrigieron y se repitieron las pruebas antes de instalar el APK final.

Resultados: `out/device-performance-2026-12-03/summary.json`, `out/device-performance-2026-12-03/adaptive-stages.json`, `out/device-performance-2026-12-03/egm/`, `out/performance-checks/smoke-20261203-161121/`, `out/performance-checks/adaptive-20261203-161222/` y `out/performance-checks/smoke-20261203-161528/`.

## Artefacto

APK debug: `out/artifacts/OBS-Android-performance-2026-12-03.apk`.

SHA-256: `c98d05efdbf32c27c236fa8bfa7dd337583c9a5e101bfaaa0650894b1753f625`.

Evidencia: `out/production-performance/artifact-verification.json`, `out/production-performance/jni-pgo-final.log`, `out/production-performance/core-pgo-configure.log`, `out/pgo-toolchain-checks/`, `out/phase7/logs/` y `out/android/logs/assemble-debug.log`.

Referencias de diseño: [NFS y audio/frame pacing](https://github.com/codepdbh/nfsmwpc-recompiled/blob/main/docs/AUDIO_FRAME_PACING.md), [RSDKv5](https://github.com/RSDKModding/RSDKv5-Decompilation), [Xash3D FWGS](https://github.com/FWGS/xash3d-fwgs), [PGO en Android](https://developer.android.com/games/agde/pgo-overview).
