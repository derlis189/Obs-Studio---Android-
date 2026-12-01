# Gráficos aislados y rendimiento adaptativo

Fecha: 1 de diciembre de 2026. Cambios locales posteriores a la [remediación de la auditoría](audits/2026-12-01/remediation.md), sobre HEAD `4569f4c`. Sin commit ni publicación.

## Qué se incorporó

El botón **Cambiar controlador gráfico**, en Ajustes → Video de Flutter y en la configuración gráfica de Qt, abre ahora **Gráficos y rendimiento**. Ofrece el selector existente de GLES/ANGLE, **Comprobar compatibilidad** y **Rendimiento adaptativo (ADPF)**.

El diagnóstico ejecuta una biblioteca pequeña en el proceso privado `:graphicsprobe`; no carga libobs ni inicializa el motor Qt. Comprueba GLES 3.2, importación y lectura de un AHardwareBuffer RGBA, sincronización mediante GL fence y codificación H.264 con MediaCodec Surface a 320×240. Incluye información del renderer y del Vulkan del sistema. No abre cámaras, micrófonos, archivos del usuario ni conexiones de emisión. El informe se puede copiar; se conservan los tres últimos resultados en las preferencias privadas.

El proceso termina después de cada prueba. El controlador solicitado se prueba en un proceso nuevo antes de reiniciar la sesión principal, tanto en Flutter como en Qt. Si la prueba falla o carga un backend distinto del solicitado, se restaura la selección anterior y se muestra el error. No se permite iniciar el diagnóstico cuando libobs ya tiene salidas de video activas. La solicitud tiene un plazo de 12 segundos y limpieza posterior acotada.

ADPF está **desactivado por defecto** y requiere Android 13 o posterior y soporte del fabricante. Al activarlo, el hilo gráfico informa a Android su duración de trabajo y el intervalo objetivo de composición, respetando el límite de preview cuando no hay salida. La sesión pertenece a ese hilo y se cierra al desactivar la opción, al entrar en reposo sin trabajo gráfico, al llegar al nivel térmico 2 o al terminar el hilo. Puede volver a abrirse al enfriar. No cambia afinidad de CPU, resolución, bitrate ni FPS. Las funciones se resuelven dinámicamente para conservar la compatibilidad binaria con Android 10. El estado se incorpora al informe de salud de OBS.

Las rutas de cámara, captura de pantalla, navegador, VTuber y video MediaCodec comparten sincronización EGL/GLES con fences nativos. Cuando se puede obtener el fence, la imagen Android se mantiene en una cola acotada y se libera desde un worker al terminar el GPU; si no se puede crear el fence o se llena la cola, se espera con `glFinish` y se libera de forma síncrona. El decoder MediaCodec usa `AImage_deleteAsync` con el fence. La ruta Java limita a 16 imágenes retenidas y no espera por ellas en el hilo de captura. Así se evita la espera inmediata de CPU tras enviar el trabajo al GPU sin permitir que crezca la cola de imágenes.

## Prueba observada

Samsung SM-S931B, Android 17, Adreno 830. Se instaló exclusivamente el paquete separado `org.obsandroid.port.egmtest`; la aplicación principal no se actualizó ni se borraron sus datos.

| Comprobación | Resultado |
| --- | --- |
| GLES nativo | PASS; renderer Adreno 830; diagnóstico nativo 91 ms |
| ANGLE/Vulkan | PASS; Vulkan 1.3.284; diagnóstico nativo 121 ms |
| AHardwareBuffer RGBA y GL fence | PASS con ambos controladores; píxel leído `[51,102,153,255]` |
| H.264 Surface | PASS con ambos; `c2.qti.avc.encoder`, 3 paquetes de imagen y EOS |
| Proceso nuevo por diagnóstico | PASS; PID diferente del motor y del diagnóstico anterior |
| Terminación abrupta del proceso de prueba | PASS; error detectado y motor de pruebas continuó |
| Renderer distinto del solicitado | PASS; rechazó ANGLE al solicitar GLES nativo |
| Diagnóstico durante grabación | PASS; rechazado antes de abrir el proceso auxiliar |
| Sesión ADPF | PASS; API disponible, sesión activa, 5 informes iniciales, error 0, objetivo 33.333.333 ns |
| Suspensión térmica y reanudación ADPF | PASS con nivel térmico inyectado por la prueba |
| Desactivar ADPF | PASS; sesión cerrada |
| Regresión del motor y seguridad Java | PASS; perfiles, colecciones, reapertura, barreras de cierre/exportación, VTS y permisos de navegador |
| MP4 tras finalizar | PASS; dos archivos diferentes, un video y dos pistas AAC por archivo, píxel azul decodificado `[0,0,254]` |
| Cámara y fences del GPU | PASS; dos ciclos reales de abrir/parar, 120 cuadros con fence y cero imágenes pendientes al parar |
| Decoder MediaCodec y fence de liberación | PASS; 36 imágenes transferidas con fence. El contador de píxeles azules de la vista previa quedó en cero, así que la imagen compuesta de preview sigue sin estar verificada por esta prueba |
| Comparación de retiro de imágenes GLES | PASS; 24 buffers sintéticos RGBA. GLES nativo: llamada de retiro asíncrona 0,028 ms frente a 0,115 ms síncrona; ANGLE: 0,054 ms frente a 0,174 ms en esta ejecución |
| Composición/lectura GPU sintética | PASS; importación AHardwareBuffer, color sRGB, alpha, fence/timing y H.264 Surface en GLES y ANGLE |
| Compilación ARM64, Java/JNI y APK con OMT/Scene Switcher | PASS |
| `flutter analyze --no-pub` | PASS, sin incidencias |
| Manifiesto de fuentes | PASS, 24 parches y 120 entradas; nuevo parche `0024-android-adaptive-performance.patch` |
| `git diff --check` | PASS |

La biblioteca auxiliar no depende de libobs. El binario libobs exporta la API interna de control/estado de ADPF y no importa directamente símbolos `APerformanceHint_*`.

Evidencia conservada en `out/graphics-adpf-2026-12-01/`: `device-regression.json`, `ffprobe-recordings.json`, registros de compilación, análisis y verificación de símbolos. Las pruebas originales y los MP4 también están en `out/egm-remediation-2026-11-30/`.

Para repetir la comparación de drivers, construir el APK aislado con `scripts/build-apk.ps1 -WithOmt -WithSceneSwitcher -RegressionApp`, copiarlo a `out/egm-remediation-2026-11-30/egm-regression.apk`, instalarlo y otorgar temporalmente `android.permission.WRITE_SECURE_SETTINGS` **al paquete de pruebas** por ADB. Ejecutar `scripts/test-egm-device.ps1 -Serial <serial> -SkipBuild` y revocar después el permiso temporal. La prueba restaura la selección previa del paquete al terminar. Sin ese permiso, comprueba el controlador actual y la separación de procesos, sin comparar ambos backends. El script borra exclusivamente los datos del paquete de pruebas.

## Qué se pudo aprovechar del port de Need for Speed

Se revisó [nfsmwpc-recompiled v0.1.17](https://github.com/codepdbh/nfsmwpc-recompiled/releases/tag/v0.1.17), commit `09a0e9d5ce376d6eec45df12d2237bf3232d0edc`. Se aprovecharon como referencia las ideas de sondear la GPU en otro proceso y comunicar el trabajo al planificador mediante ADPF. La implementación de OBS es propia, bajo la licencia del proyecto, utilizando las API oficiales. No se incorporaron código, binarios, recursos ni datos del juego, ni dependencias nuevas de ese port.

La carga de drivers Vulkan externos mediante adrenotools no se conecta directamente al ANGLE que Android selecciona para OBS. El [cargador de ANGLE](https://chromium.googlesource.com/angle/angle/+/main/src/common/vulkan/libvulkan_loader.cpp) busca normalmente el Vulkan del sistema; `ANGLE_USE_CUSTOM_LIBVULKAN` cambia esa decisión al compilar. La extensión [EGL_ANGLE_platform_angle_vulkan](https://chromium.googlesource.com/angle/angle/+/main/extensions/EGL_ANGLE_platform_angle_vulkan.txt) tampoco ofrece una entrada para inyectar el cargador del juego. **La importación de Turnip/PanVK no está implementada**: requiere distribuir e integrar un ANGLE propio, resolver la carga/dispatch de Vulkan y repetir las pruebas de EGL, AHardwareBuffer y MediaCodec con esa combinación. Copiar un ZIP de driver no realiza esa integración.

Referencias de ADPF: [API nativa APerformanceHint](https://developer.android.com/ndk/reference/group/a-performance-hint), [Performance Hint API de Android](https://source.android.com/docs/core/perf/performance-hint-api).

## Límites y APK

Estas pruebas no miden ahorro de batería, temperatura ni FPS sostenidos. La suspensión térmica se probó mediante el nivel de control inyectado, sin calentar físicamente el teléfono. El microbenchmark de retiro usa buffers sintéticos pequeños; sus tiempos solo muestran el costo de esas llamadas en esta corrida y no prueban un aumento de FPS ni una reducción térmica en una emisión. El diagnóstico no certifica cámaras YUV, USB, HEVC, salidas simultáneas, emisión pública, sesiones largas ni otros fabricantes. La prueba del decoder confirmó transferencias con fence, pero no verificó la imagen de preview. No se realizó una compilación limpia ni una nueva comprobación visual de toda la interfaz Qt. La mejora de rendimiento de ADPF y la sincronización GPU con cargas reales requieren medición sostenida.

APK debug preparado e instalado por ADB en el paquete principal, con OMT, Advanced Scene Switcher y fences de liberación GPU: `out/artifacts/OBS-Android-gpu-async-2026-12-01.apk`.

SHA-256: `43e83f83a7e6167c33134f24585838a9fa9ed9e1eec0330f252406879acdcbb9`.

El APK contiene `libobs-graphics-probe.so` y declara el servicio auxiliar como no exportado en su propio proceso. Se conserva el APK anterior de la auditoría. No se publicó en GitHub.
