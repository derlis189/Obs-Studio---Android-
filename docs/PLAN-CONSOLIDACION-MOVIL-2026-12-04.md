# Verificación y plan de consolidación móvil

Fecha: 4 de diciembre de 2026. Estado de la revisión inicial. La implementación y sus pruebas se registran en [Consolidación móvil](VERIFICACION-CONSOLIDACION-MOVIL-2026-12-04.md).

La aplicación tiene una base de producción amplia, pero la comparación anterior no demuestra superioridad general frente a otras apps. Se comprobaron funciones, controles y diferencias concretas; la facilidad de uso, estabilidad comparativa y autonomía necesitan pruebas con condiciones equivalentes.

## Alcance de esta revisión

- Paquete revisado: únicamente el principal, `org.obsandroid.port`, en Samsung SM-S931B. No se instaló ni actualizó otra app.
- El SHA256 del APK instalado coincide con el APK del proyecto: `6d53401b47890821d9b9d5e1f1f58d6acbb5fdc42470d0998ae247bd3bdfc691`.
- Se inspeccionó código de Qt, Flutter, Compose, JNI, cambios de interfaz y configuración de emisión.
- Se recorrió **Qt → Compose → Flutter → Qt** mediante los controles de la aplicación, sin iniciar transmisión ni grabación.
- Se probó un incremento de recorte de **0 → 1 → 0 px** en Qt y Compose sobre Pantalla, y en Flutter sobre Cámara. La cámara se desbloqueó temporalmente para la prueba y volvió a quedar bloqueada.
- Antes del recorrido entre interfaces se guardó una copia local privada de las colecciones. Se compararon después identidades de fuentes, elementos, ajustes y filtros.
- Se repitieron pruebas automáticas existentes de recorte, recursos, audio, política térmica y cierre de callbacks.
- Se consultó documentación oficial de los productos comparados. No se ejecutó un benchmark de PRISM, Streamlabs o Larix en el teléfono.

La evidencia está en `out/product-review-2026-12-04/`. Las capturas y el respaldo privado pueden contener información del usuario; no forman parte de un paquete público.

## 1. Potencia de producción y comparación con otras apps

**Resultado: base confirmada; liderazgo general no demostrado.**

El proyecto utiliza libobs real y ofrece escenas, fuentes, propiedades, filtros, mezcla de audio, Programa/Vista previa, grabación y multistream. Hay herramientas adicionales en Qt. La presencia de un módulo o un menú no equivale a haber validado toda su función en una emisión real.

La comparación necesita estas correcciones:

| Producto | Lo respaldado por su documentación oficial | Lo que no podemos concluir todavía |
| --- | --- | --- |
| PRISM Mobile | Escenas con overlays, captura de pantalla, audio interno/micrófono y avatares; publica límites por tipo de fuente y modalidad | Que nuestro editor sea siempre más capaz o más sencillo para el mismo trabajo |
| Streamlabs Mobile | Escenas, pantalla y cámara simultáneas en Android, chat, alertas, multistream y servicios de continuidad de emisión | Que nuestro multistream local equivalga a sus servicios de red o integración de cuentas |
| Larix Broadcaster | SRT, RTMPS, varios destinos, bitrate adaptativo y controles de captura; además documenta otros protocolos y funciones premium | Que nuestra transmisión tenga igual robustez, latencia o cobertura de protocolos |

Referencias verificadas: [PRISM: fuentes y límites](https://guide.prismlive.com/mobile/guides/widgets-and-effects/others/source-usage-limit-guide), [PRISM: Screencast](https://guide.prismlive.com/mobile/guides/features/screencast/using-screencast), [Streamlabs Mobile](https://streamlabs.com/mobile-app), [Larix Android](https://softvelum.com/larix/android/). Las funciones de cada competidor se contrastaron con su propia documentación, sin usar comparaciones comerciales de terceros como prueba.

**Trabajo propuesto:** inventario de funciones con cuatro estados: disponible en la interfaz, comprobada en dispositivo, comprobada en salida recibida y pendiente. Registrar por separado entrada/salida de cada protocolo, dependencia externa y límite por dispositivo.

**Cierre:** cada función anunciada tiene una ruta accesible y evidencia identificable, o una indicación explícita de sus requisitos y estado experimental.

## 2. Facilidad de uso táctil

**Resultado: las dificultades existen y se observaron en el teléfono.**

| Hallazgo | Evidencia | Consecuencia |
| --- | --- | --- |
| El recorte responde en las tres interfaces | Capturas y XML del recorrido 0 → 1 → 0; siete pruebas Flutter repetidas | El control básico funciona en este escenario; faltan bordes restantes, deslizamientos rápidos, fuentes giradas/reflejadas y reinicios en las tres interfaces |
| Qt centra el panel de recorte en este teléfono | `qt-crop.png` | El `move()` previsto en código no garantiza colocarlo a un lado; tapa parte importante de la vista previa |
| Compose cubre casi toda la vista previa en horizontal | `compose-crop.png` | Se modifica el margen con poca referencia visual de la composición |
| Flutter obliga a desplazar el panel para alcanzar todos los bordes | `flutter-camera-crop.png` | En horizontal solo se ve una parte del editor; el tamaño debe adaptarse al espacio real |
| Siguen existiendo controles pequeños | Barra Qt y `_toolBtn` Flutter; `SmallChip` Compose | El nuevo recorte no resuelve el resto del editor táctil |

En la captura Qt, el botón de acceso a Recortar tiene un rectángulo de 125×60 píxeles. Con la densidad Android informada de 480 dpi, su altura visible equivale aproximadamente a 20 dp. Esto mide su rectángulo visible/accesible, no demuestra por sí solo toda el área efectiva de toque. La escala Qt se calcula en `QtObsActivity.java` para acomodar el escritorio, por lo que un mínimo en unidades Qt no garantiza el mismo mínimo en dp Android.

La referencia de diseño será un objetivo de toque de **48×48 dp Android**, incluidos los controles personalizados; medir el área efectiva, no solo el icono. [Guía oficial de accesibilidad](https://developer.android.com/guide/topics/ui/accessibility/apps#large-controls).

**Trabajo propuesto, prioridad P0:**

1. Editor lateral en horizontal y panel inferior en vertical, reservando una vista previa visible y sin superponer controles sobre ella. Si falta espacio, mostrar un borde seleccionado por vez.
2. Ajustar la escala táctil de Qt sin ampliar todo el escritorio indiscriminadamente. Ampliar las áreas de toque de las acciones principales en Flutter y Compose.
3. Mantener siempre accesibles Listo, Volver al inicial y el valor del borde activo. Unificar selección, bloqueo y nombres de las acciones.
4. Comprobar semántica/accesibilidad: el panel Qt era visible en la captura, pero no aparecía completo en el árbol UIAutomator; Flutter también produjo una captura de jerarquía fallida por falta de reposo.

**Cierre:** seleccionar, mover, ajustar, bloquear, recortar, restaurar y ordenar con los dedos en las tres interfaces; objetivos de toque medidos; sin controles esenciales fuera de pantalla con 320 dp de ancho, horizontal y vertical, y fuente del sistema a 100% y 130%. La vista previa debe seguir mostrando la fuente durante la edición.

## 3. Coherencia entre Qt, Flutter y Compose

**Resultado: hay diferencias de funciones y de comportamiento.**

### Diferencias comprobadas

- **Orden visual de capas:** Qt y Compose muestran arriba Chat, Cámara y Pantalla; Flutter muestra primero Imagen y luego Pantalla y Cámara. Compose invierte explícitamente el orden recibido del motor en `ComposeStudioActivity.kt`; Flutter recorre `_state.sources` directamente. No se observó que esta diferencia cambiara por sí sola la composición, pero sí cambia la interpretación de la lista.
- **Transición seleccionada:** Qt volvió a mostrar Desvanecimiento; Flutter mostraba Stinger, ambos a 300 ms. El motor móvil carga `android-flutter-transitions.json` en `obs-flutter-engine.cpp`; no comparte íntegramente la selección del frontend Qt.
- **Colecciones:** Qt y Flutter ofrecen gestión; en el contrato/UI Compose inspeccionado no hay gestión equivalente de colecciones.
- **Controles VTuber:** Flutter ofrece gestos, expresiones y encuadre; no hay un panel equivalente en el contrato Compose inspeccionado. Esto no significa que una fuente VTuber no pueda renderizarse en Compose.
- **Audio avanzado:** Flutter tiene un editor explícito de monitorización, sincronía y pistas; Compose presenta un mezclador más reducido en el código revisado.
- **Herramientas profesionales:** SRT de salida, NDI de salida, ISO/Replay, PTZ y Director Deck tienen accesos específicos en Qt, sin accesos equivalentes en los paneles móviles revisados.
- **Deshacer:** se encontró la integración Qt; no se encontró un historial general equivalente expuesto por Flutter/Compose. Volver al inicial del recorte es una restauración local del editor.

### Matriz inicial de accesos

Esta tabla describe rutas de interfaz/código, no certifica todas las funciones en dispositivo.

| Función | Qt | Flutter | Compose |
| --- | --- | --- | --- |
| Escenas, fuentes, propiedades y filtros | Sí | Sí | Sí |
| Mover y escalar mediante gestos | Sí | Sí | Sí |
| Recorte táctil | Sí, probado brevemente | Sí, probado brevemente | Sí, probado brevemente |
| Programa/Vista previa y grabación | Sí | Sí | Sí |
| Mezclador básico | Sí | Sí | Sí |
| Gestión de colecciones | Sí | Sí | Sin acceso equivalente localizado |
| Panel de gestos/expresiones VTuber | Sí | Sí | Sin panel equivalente localizado |
| Multistream RTMP y vertical | Sí | Sí | Sí |
| Gráficos en vivo | Sí | Sí | Sí |
| Herramientas Qt específicas mencionadas arriba | Sí | Sin accesos equivalentes localizados | Sin accesos equivalentes localizados |

**Trabajo propuesto, prioridad P0/P1:** acordar un contrato común de escenas, selección, orden, transformaciones, transiciones y guardado. Corregir primero el orden visual y la persistencia de transición. Añadir después colecciones, audio avanzado y un historial de deshacer común. Exponer las herramientas avanzadas según las capacidades reales, sin cambiar de interfaz automáticamente durante una emisión.

**Cierre:** el mismo conjunto de escenas y acciones produce el mismo orden, selección de transición y resultado después de pasar entre interfaces. Cada herramienta tiene acceso equivalente o una explicación clara de dónde está disponible.

## 4. Primer uso y preparación de una emisión

**Resultado: el flujo móvil es principalmente manual y hay problemas reales de permisos.**

Los presets de Flutter y Compose contienen servidores y campos de clave RTMP/RTMPS. No se localizó un flujo nativo equivalente de inicio de sesión OAuth en esos frontends. Los paneles web existentes son otra forma de acceso; no deben confundirse con integración nativa de cuentas.

Durante el cambio entre interfaces apareció la solicitud MediaProjection de Android. En horizontal, en este Samsung/API, Cancelar y Siguiente aparecieron casi fuera del área visible. La captura de Pantalla en Flutter quedó temporalmente sin dimensiones y el editor informó que estaba esperándolas. Cámara sí permitió la prueba. El usuario completó después el permiso al volver a Qt. No se atribuye el diseño del diálogo del sistema exclusivamente al código de OBS; debe verificarse y resolverse el recorrido de la aplicación que lo invoca.

**Trabajo propuesto, prioridad P0 para permisos y P1 para preparación:**

1. Mostrar por fuente los estados: sin permiso, esperando consentimiento, activa, detenida y error. Ofrecer una acción para reanudar en lugar de esperar indefinidamente.
2. Solicitar la captura cuando el usuario la active; explicar cuándo cambiar de interfaz requiere un consentimiento nuevo. Probar aceptar, cancelar, revocar y regresar a la app en ambas orientaciones.
3. Preparar perfiles iniciales Cámara y Pantalla + Cámara con ajustes basados en las capacidades del teléfono, empezando por 720p30 como candidato de prueba, no como promesa universal.
4. Unificar la secuencia de preparación: fuentes → destino → comprobación → inicio explícito. Preservar el flujo RTMP manual; evaluar la conexión de cuentas como una etapa posterior con requisitos de cada plataforma.

**Cierre:** completar ambos perfiles desde una configuración vacía sin buscar menús de escritorio; cancelar permisos no deja controles esperando sin explicación; nunca se inicia una salida al guardar o elegir un destino.

## 5. Estabilidad, rendimiento, temperatura y batería

**Resultado: hay evidencia positiva, pero no alcanza para comparar productos ni certificar todas las cargas actuales.**

### Comprobaciones repetidas en esta revisión

| Comprobación | Resultado | Alcance real |
| --- | --- | --- |
| `flutter test ... touch_crop_editor_test.dart` | PASS, 7 pruebas | Widgets, límites, pasos, orden de escrituras y cierre; puente simulado |
| `scripts/test-source-performance.ps1` | PASS | Políticas de trabajo por fuente, buffers de audio y precarga, ejecutadas en el host |
| `scripts/test-thermal-policy.ps1` | PASS | Políticas térmicas, ritmo de preview y bitrate, ejecutadas en el host |
| `scripts/test-session-gate-device.ps1` | PASS | Ejecutable ARM64 independiente; drenaje de callbacks y rechazo de entregas tardías; no prueba completa del cierre de la app |
| Recorte 0 → 1 → 0 en tres interfaces | PASS, caso breve | Qt/Compose sobre Pantalla y Flutter sobre Cámara; controles por ADB |
| Qt → Compose → Flutter → Qt | Recorrido completado | Un ciclo con intervención del usuario para el permiso de captura; no prueba prolongada |
| Comparación de colecciones tras el recorrido | Identidades, ajustes de fuentes y filtros conservados | Colección principal de 14 fuentes, 5 escenas y 9 elementos; segunda colección también conservada |

La comparación detectó una diferencia en `pos_rel` del elemento Cámara, pese a volver al mismo recorte. Los campos absolutos `pos`, escala, bloqueo y los cuatro márgenes quedaron iguales al respaldo. Por ejemplo, `pos_rel.y` pasó de aproximadamente −0,07962805 a −0,07916665. No se presenta como una restauración binaria exacta. Revisar la conversión entre coordenadas relativas y absolutas y evitar que un comando de solo recorte vuelva a aplicar toda la transformación.

### Evidencia histórica que sigue siendo útil

- Una compilación del 25 de noviembre completó 1800 s con mínimo reportado de 30 FPS, grabación y dos RTMP locales, interrupción del receptor y decodificación de archivos. La temperatura de batería pasó de 42,7 a 44,9 °C mientras cargaba y el estado térmico máximo fue 3. Es un resultado de aquella compilación y de ese escenario.
- El 3 de diciembre hubo pruebas breves de 25–35 s, incluidos render, audio y entrega local; no sustituyen la prueba larga del APK actual.
- Los valores de RAM vistos durante los cambios de interfaz son muestras aisladas con distintas vistas y estados de captura. No demuestran por sí solos una ventaja de Compose, Flutter o Qt.

Referencias locales: [rendimiento del 25 de noviembre](VERIFICACION-RENDIMIENTO-2026-11-25.md) y [validación del 3 de diciembre](VERIFICACION-MEJORAS-JUEGOS-2026-12-03.md).

### Trabajo propuesto, prioridad P1

1. Repetir con el APK actual sesiones de 60 minutos por perfil: Cámara, Pantalla + Cámara y composición con navegador/gráficos. Medir fotogramas recibidos y decodificados, no solo el contador del motor.
2. Separar red local mediante USB de Wi-Fi real, RTMPS con TLS y SRT Caller/Listener. Probar desconexión del receptor, pérdida de Wi-Fi y cambio Wi-Fi/datos como escenarios distintos.
3. Probar cámara frontal/trasera, USB real, audio interno, micrófono y Bluetooth; permisos revocados; segundo plano; giro; cierre y reapertura. Repetir en otro fabricante antes de generalizar.
4. Registrar FPS, retrasos de render/codificación, frames descartados, PSS/heap, sincronía A/V, temperatura y estado térmico. Para batería, medir sin cargar, con brillo y red fijados.
5. Revisar la idempotencia de los comandos: recortar y restaurar no debe alterar posición, escala ni otras propiedades. Añadir pruebas del motor para esta condición y para cámara reflejada y fuentes con bounds.

**Criterios propuestos:** para un perfil de 30 FPS, al menos el 99% del objetivo medio recibido, como máximo 1% de frames descartados por render/codificación, sincronía A/V dentro de ±100 ms, recuperación dentro de 15 s después de restablecer la red y grabaciones completas decodificables. Ningún cierre inesperado ni estado térmico crítico. Una tendencia de memoria superior al 10% entre el minuto 5 y el final se investiga; no se etiqueta automáticamente como fuga. Ajustar estos umbrales si el protocolo o escenario requiere otra definición y registrar el motivo antes de probar.

## 6. Comparación medible y preparación de una versión estable

**Resultado: todavía no existe una comparación controlada entre apps.**

**Trabajo propuesto, prioridad P2, después de cerrar los puntos P0:**

- Comparar primero un perfil común de cámara a la misma resolución, FPS, bitrate, audio, destino y red. Comparar juegos solo entre apps/modalidades que soporten la misma carga; Larix Broadcaster y Larix Screencaster no son la misma modalidad.
- Mantener teléfono, brillo, orientación, estado inicial de batería y temperatura. Rotar el orden de las apps y repetir tres veces; proponer 10 minutos de calentamiento y 45 de medición por pasada.
- Separar los servicios de nube, bonding y protección del lado del servidor de las funciones locales del teléfono. No contar reconexión RTMP como equivalente a mantener una emisión remota durante un corte.
- Medir facilidad mediante tareas iguales: tiempo para preparar cámara, pantalla + cámara y una composición; errores de toque, pasos y ayuda necesaria. La inspección de documentación no reemplaza este ensayo.
- Identificar cada entrega con versión, fecha y revisión visibles. El APK actual sigue usando `versionCode=1` y `versionName=0.0.1-dev`, que no distinguen las entregas al usuario.
- Mantener como destino de instalación el paquete principal. No instalar una segunda app de pruebas sin que el usuario lo pida.

**Cierre:** informe repetible con resultados y límites, sin puntuaciones inventadas ni declaraciones de menor consumo basadas únicamente en arquitectura o una captura de RAM. Solo después decidir si la versión puede anunciarse como estable.

## Orden de ejecución recomendado

| Etapa | Prioridad | Entrega concreta | Condición para pasar a la siguiente |
| --- | --- | --- | --- |
| 1. Editor táctil y permisos | P0 | Recorte adaptativo, preview visible, acciones accesibles y reanudación de captura explicada | Recorrido manual y automatizado en las tres interfaces, sin controles esenciales inaccesibles |
| 2. Estado compartido | P0/P1 | Orden de capas y transiciones coherentes; recorte sin cambios colaterales; pruebas de conservación | Repetir 10 ciclos por ruta de cambio con escenas, filtros y transformaciones conservados; probar bloqueo del cambio con salidas activas |
| 3. Funciones comunes y preparación | P1 | Colecciones/audio/acciones comunes según matriz; perfiles iniciales y flujo de emisión unificado | Completar las tareas de preparación con una configuración nueva y con una existente |
| 4. Duración y recuperación | P1 | Pruebas de 60 min, red y capturas; archivos recibidos y mediciones | Cumplir criterios de recepción, sincronía, recuperación y cierre en las cargas objetivo |
| 5. Comparación y entrega | P2 | Ensayos equivalentes con otras apps e identificación de versión | Evidencia reproducible; limitaciones documentadas; decisión de estabilidad basada en resultados |
