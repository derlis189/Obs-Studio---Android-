# Consolidación móvil: implementación y validación

Validación del 4 de diciembre de 2026 en un Samsung SM-S931B con el paquete principal `org.obsandroid.port`.

## 1. Inventario de funciones y comparación

La disponibilidad en código se separa de la comprobación visual y de la recepción de una salida real. El inventario siguiente no certifica funciones por la sola presencia de un menú.

| Función | Acceso actual | Dispositivo en esta entrega | Salida recibida / requisitos |
| --- | --- | --- | --- |
| Recorte por cuatro bordes, pasos 1/10, restauración | Qt, Flutter y Compose | En validación; pruebas Flutter y motor completadas | Ver pruebas de transformación; no cambia los píxeles originales de la fuente |
| Deshacer/rehacer transformaciones | Qt conserva su historial; Flutter/Compose comparten historial de sesión de 64 ediciones | Compose: +1 → deshacer → rehacer → deshacer; elemento JSON idéntico al respaldo | No incluye alta/baja de escenas o fuentes; no persiste al cambiar de proceso |
| Orden de capas | Lista superior primero en las tres interfaces | En validación de cambios de interfaz | El orden nativo de composición no se invierte |
| Transición y colección compartidas | Colección OBS, identificador estable de transición y ajustes configurables | En validación | Conserva entradas de transiciones no seleccionadas; fichero móvil anterior queda como migración de respaldo |
| Colecciones | Qt/Flutter existentes; crear, elegir y renombrar añadidos a Compose | Compilación confirmada; recorrido visual pendiente | Cambiar colección está sujeto al bloqueo por salidas activas del motor |
| Audio avanzado | Balance, sincronía y pistas en Compose; Qt/Flutter existentes | Compilación confirmada; recorrido visual pendiente | La monitorización avanzada nativa no está disponible en el motor móvil; no se presenta como funcional |
| Control VTuber | Gestos, expresiones y encuadre añadidos a Compose | Interfaz compilada; modelo real pendiente | Requiere fuente activa y expresiones admitidas por el modelo; VMC requiere un tracker externo |
| Preparación Cámara / Pantalla + Cámara | Flutter: Nueva escena; Compose: Más | En validación | Nueva escena, captura de cámara candidata a 720p30, pantalla con límite 1280; conserva lienzo, perfiles y destinos. Reutiliza micrófono global Android si ya existe |
| Captura de pantalla | Activación explícita; estado y reintento móvil; acción en Herramientas Qt | En validación aceptar/cancelar/reintentar | Requiere consentimiento de Android; cambiar de proceso puede requerir otro consentimiento |
| RTMP local, multistream y grabación | Motor libobs y prueba aislada de salidas locales | Prueba breve aprobada y pasada larga interrumpida | Se conserva el inicio explícito; nunca se inicia por crear escena, guardar ajustes o elegir destino |
| SRT, NDI de salida, ISO/Replay y PTZ | Rutas específicas de Qt; Compose indica esa ruta | Sin validación nueva de estas herramientas | SRT Caller/Listener, NDI con biblioteca externa y hardware real se verifican por separado |
| OMT, UVC, Bluetooth, VMC, RTMPS público | Disponibilidad depende del módulo, hardware y servicio | No certificados por esta entrega | No se sustituyen pruebas entre dispositivos por una conexión local USB |

PRISM y Streamlabs no están instalados en este teléfono. Larix Broadcaster sí aparece en el inventario de paquetes, pero todavía no hay pasadas equivalentes entre productos. No se atribuyen ventajas de batería, temperatura o rendimiento por la arquitectura de cada interfaz.

## 2. Editor táctil y accesibilidad

Qt vuelve al cuadro flotante y a los cuatro deslizadores del recorte anterior, a solicitud del usuario. Flutter mantiene el diálogo adaptable con la vista previa y Compose mantiene el panel integrado. Los dos frontends móviles muestran un borde activo a la vez.

La barra de Fuentes Qt recupera el tamaño anterior. En los dos editores móviles se conservan los controles de paso y de incremento para el ajuste preciso.

Pruebas Flutter: nueve casos con puente simulado; incluye 320×640 y 780×360, texto 100 % y 130 %, límites de un píxel, pasos 1/10, cierre durante escrituras y preview sin superposición. No equivalen a una prueba de todos los botones de la aplicación.

## 3. Estado compartido y conservación

Los comandos de solo recorte dejan de volver a aplicar la transformación completa. La prueba nativa crea seis combinaciones privadas de fuente reflejada/no reflejada y bounds NONE/STRETCH/INNER, con giro y posición fraccionaria. Recorta/restaura y compara el elemento serializado completo; también prueba márgenes extremos conservando un píxel. Resultado: PASS, seis casos, sin tocar las escenas del usuario.

En Compose se ejecutó +1 → deshacer → rehacer → deshacer sobre Cámara. Comparación del elemento completo guardado con el respaldo de inicio de prueba: idéntico, sin diferencias. Los ajustes de bloqueo que el usuario cambió antes de ceder el teléfono se consideran parte de ese respaldo, no se revierten a una copia anterior.

## 4. Permisos y preparación

Cargar una escena no solicita automáticamente MediaProjection. El usuario activa/reanuda Pantalla. Un host en vertical presenta el consentimiento del sistema para evitar los botones cortados observados en horizontal. En el APK actualizado, tocar Pantalla en la barra de Fuentes Qt mostró el permiso en vertical. Se canceló y se volvió a abrir correctamente. Con el permiso concedido, Android registró una proyección de pantalla completa para OBS. Tanto Pantalla como Cámara entregaron video al compositor durante la prueba breve.

Las plantillas preparan fuentes y una escena nueva, y mantienen la secuencia fuentes → destino → comprobación → inicio. No sustituyen la validación de capacidades, no cambian las claves guardadas y no inician emisiones. El flujo manual RTMP existente se mantiene.

## 5. Duración, recuperación y medios recibidos

La prueba breve Pantalla + Cámara pasó 24 muestras a 720p y 30 FPS. FFmpeg decodificó la grabación y los cuatro segmentos recibidos. Después de cerrar ambas conexiones en el receptor, las dos salidas volvieron en 7 segundos. Estado térmico máximo Android 0 y batería a 35,2 °C al inicio y al final. Evidencia local en `out/performance-checks/screen_camera-20261204-101907/summary-host.json`.

La pasada larga de Pantalla + Cámara quedó interrumpida. En la muestra 62 se cortó el receptor deliberadamente y las dos salidas volvieron en la muestra 69. En la muestra 1297 ambas perdieron conexión a la vez y el teléfono dejó de informar que cargaba por USB. ADB mostró otro identificador de transporte tras la interrupción. Las dos salidas seguían intentando reconectar al cerrar la sesión. La última muestra con cámara, pantalla y grabación fue la 1554. La siguiente devolvió `Session shutting down`. El texto inicial del informe de la sonda atribuyó el problema a la cámara porque esa muestra carecía de medidas de captura.

| Medio recuperado | Resultado |
| --- | --- |
| Grabación H.264/AAC local | 28 min 03 s, 50 504 cuadros decodificados, 1280×720 |
| RTMP A y B después del primer corte programado | Cada segmento registró 21 min 42 s y 39 047 cuadros |
| RTMP A y B antes del primer corte | Ambos segmentos se recuperaron y decodificaron |

FFmpeg decodificó los cinco archivos completos sin errores. La temperatura de batería pasó de 35,2 a 39,3 °C y el estado térmico máximo fue 2. El motor informó un mínimo muestreado de 28,06 FPS. Los resultados de 60 minutos y el requisito de recuperación tras una pérdida física de USB siguen pendientes. Evidencia local en `out/performance-checks/screen_camera-20261204-102014/partial-media.json` y `report.json`.

Se corrigió la sonda para conservar el error de cierre y para recuperar los medios parciales automáticamente. La comprobación de compilación Java pasó. El teléfono sigue usando el APK identificado abajo. Las pasadas de Cámara y Navegador quedaron en espera al salir de OBS. Receptor RTMP local por ADB reverse, dos salidas, interrupción controlada del receptor y grabación privada. Deben registrarse por perfil las medidas térmicas, memoria y archivos recibidos/decodificados. El teléfono permanece cargando por USB: estos datos no son una medición de autonomía.

La repetición de Pantalla + Cámara se detuvo a pedido del usuario para liberar el teléfono. El último estado registró 3249 muestras, 106 139 cuadros grabados, 30 FPS, 39,7 °C y estado térmico 1. El contador equivale a casi 59 minutos a 30 FPS. Las dos salidas RTMP seguían activas, con cero descartes reportados en la última muestra.

Durante la repetición, Android reasignó el transporte USB y se perdieron los dos túneles. Se volvieron a abrir por ADB y ambas salidas RTMP reconectaron mientras OBS seguía grabando. Esta recuperación requirió intervención en el PC. FFprobe abrió los seis segmentos de 720p recibidos. El MP4 original se copió al PC. FFmpeg decodificó sus 106 140 cuadros a 720p30 y detectó un paquete AAC dañado al final del archivo. Se guardó una copia reparada sin recodificar el video y se decodificó de principio a fin sin errores. Conserva los 106 140 cuadros hasta 58 min 58 s y 58 min 57,899 s de audio. El original queda disponible por separado. Evidencia en `recording-verification.json`, `recording-remux.log` y `recording-repair.json` de la misma carpeta. Evidencia en `out/performance-checks/screen_camera-20261204-105548/stopped-by-user.json`.

Se cerró el proceso del OBS principal, se retiraron los túneles del receptor y se cancelaron las pasadas en cola de Cámara y Navegador.

Después se probó la recuperación automática del túnel con Cámara, 80 muestras. El transporte ADB USB cambió de 20 a 21 después de un reinicio controlado de ADB en la muestra 20. El controlador restableció ambos túneles en la 23 y las dos salidas se recuperaron en la 27. La grabación permaneció activa. FFmpeg decodificó el MP4 y los cuatro segmentos recibidos sin errores. El reinicio se hizo con ADB y el cable se mantuvo conectado. Evidencia en `out/performance-checks/camera-20261204-132509/usb-reset.json` y `summary-host.json`.

La primera pasada larga de Cámara se detuvo al recrearse la ventana de prueba por un cambio de orientación. Android abrió otra instancia de la sonda y esta intentó iniciar salidas duplicadas. El registro original llegó a 103 muestras. La sonda corregida reutiliza la sesión existente cuando se recrea la ventana y ofrece una parada que deja finalizar el archivo. En el Samsung se giró la pantalla durante una prueba, se comprobó que el identificador no cambió y se detuvo la sonda. FFmpeg decodificó el MP4 parcial sin errores. Evidencia en `out/mobile-consolidation-2026-12-04/probe-lifecycle-device.json`.

Navegador completó 3600 muestras. El MP4 duró 65 min 22 s (117 653 cuadros) y se decodificó completo junto con los cuatro segmentos RTMP. Los dos destinos recuperaron la conexión en 7 muestras tras el corte programado. El motor registró un mínimo de 30 FPS, estado térmico máximo 1 y PSS de 574 MB al minuto 5 y 575 MB al final. Evidencia en `out/performance-checks/browser-20261204-133024/summary-host.json`.

La repetición de Cámara con la sonda corregida recibió una orden de parada desde el teléfono. Cerró las salidas correctamente y registró 534 muestras con un mínimo de 30 FPS, estado térmico máximo 1 y recuperación del corte programado en seis muestras. El MP4 contiene 9 min 56 s de 720p30 y 17 878 cuadros. FFmpeg decodificó sin errores la grabación y los cuatro segmentos RTMP. El objetivo de una hora de Cámara queda pendiente. Evidencia en `out/performance-checks/camera-20261204-143840/cancelled-media.json`.

La validación de duraciones y timestamps A/V no demuestra por sí sola sincronía perceptual dentro de ±100 ms. La red local por USB no representa Wi-Fi, movilidad de red ni continuidad de un servicio en la nube.

## 6. Entrega y límites de estabilidad

El APK principal usado para Pantalla + Cámara, la prueba breve de USB y la pasada larga de Navegador tenía SHA256 `777ad10e7bec281c345c95009dcb51a37414bb96b73e1d2dc87e3fadc7e1afb1`. Se actualizó después solo el paquete principal con la sonda corregida para la repetición de Cámara. La versión instalada `0.1.0-dev.20261204+4959c4588fde` coincide con el APK local por SHA256 `0fbeb25bbce28ea411501c626bf6899b957fe6ebb8556ba26a1a2545af80379f`.

`versionCode=2026120401`; nombre `0.1.0-dev.20261204+<huella de fuentes>`. La huella identifica el código local real de Android, los dos frontends móviles y las adaptaciones Qt. Hay información de versión en Herramientas Qt y en la información de estado móvil.

La evidencia y los respaldos privados permanecen en el directorio local `out/`, excluido del repositorio.

La etiqueta sigue siendo de desarrollo. Las pruebas de otro fabricante, cámara USB, Bluetooth real, protocolos externos, autonomía sin cargar y comparación controlada con competidores quedan como requisitos independientes antes de anunciar una versión estable.
