# Recorte táctil de fuentes — 4 de diciembre de 2026

Se añadieron controles de recorte utilizables sin teclado ni mouse en Qt, Flutter y Compose. El recorte modifica el elemento de la escena, como la transformación de OBS; no añade un filtro a todas las instancias de la fuente.

## Uso

1. Seleccionar una fuente en el lienzo o en Fuentes.
2. Pulsar **Recortar**. En Qt también está en **Herramientas → Recorte táctil de fuente…**.
3. Deslizar **Izquierda**, **Derecha**, **Arriba** o **Abajo**. Los botones **− / +** ajustan en pasos de **1 o 10 píxeles**. El resultado cambia en la vista previa.
4. **Quitar recorte** elimina únicamente los cuatro márgenes. **Volver al inicial** recupera los valores presentes al abrir el panel. **Listo** guarda y cierra.

El panel Qt es independiente y se coloca a un lado en horizontal o en la mitad inferior en vertical. Flutter y Compose usan un panel inferior desplazable. Los botones de ajuste tienen objetivos táctiles de al menos 44 unidades lógicas. Los deslizadores permiten recortar más del 45% de una dimensión y limitan cada borde según el opuesto para conservar al menos un píxel.

Las fuentes bloqueadas o sin dimensiones de video no se editan. Flutter y Compose fijan la escena de destino al abrir el editor y serializan los cambios hacia JNI, combinando los eventos intermedios de un deslizamiento rápido. Guardan al soltar y al cerrar. En Qt, cerrar el panel añade una operación de deshacer que restaura únicamente los márgenes del elemento editado.

## Archivos

- Flutter: `flutter_ui/lib/widgets/touch_crop_editor.dart`, acceso desde `studio_pro_widgets.dart` y `main.dart`.
- Compose: `SourceCropSheet.kt`, acceso desde `ObsStudioApp.kt`; `ObsModels.kt` y `ComposeStudioActivity.kt` transportan dimensiones y márgenes existentes.
- JNI: `obs-flutter-studio-ops.cpp` valida los márgenes contra las dimensiones reales y permite fijar la escena para `transform_set`.
- Qt reproducible: `patches/obs-studio/0030-android-touch-source-crop.patch` y hashes en `android/source-manifest.json`. El parche incorpora `frontend/utility/android-touch-crop.hpp` y los accesos en `android-tools.cpp`.

## Verificación

- **PASS:** análisis Flutter sin incidencias.
- **PASS:** siete pruebas de widgets: recortes existentes grandes; límites de bordes opuestos; botones de 1/10 px; escritura ordenada y guardado al volver atrás; quitar/restaurar sin restablecer la transformación; fuentes bloqueadas/sin dimensiones; pantallas de 320×640 y 780×360 sin desbordamiento. Algunos casos se agrupan en la misma prueba.
- **PASS:** compilación y enlace ARM64 del frontend Qt.
- **PASS:** compilación Kotlin del módulo Compose y su puente Android.
- **PASS:** el parche reconstruye exactamente los dos archivos Qt; todos los hashes del manifiesto coinciden con las fuentes preparadas.
- **PASS:** APK ARM64 de depuración generado con OMT y Advanced Scene Switcher. Las tres bibliotecas del APK (Qt, JNI y Flutter AOT) coinciden con sus salidas finales de empaquetado; Flutter coincide además con el AAR y el identificador de compilación Qt coincide con el frontend recién enlazado. Evidencia: `out/touch-crop/package-check.json`.

Las pruebas Flutter usan un puente simulado: verifican interacción, valores y orden de peticiones, no los píxeles renderizados por libobs. `adb devices -l` no mostró dispositivos conectados. Quedan pendientes la instalación, la comprobación visual con video real, el uso físico de los controles en las tres interfaces y la persistencia al reiniciar en un teléfono.

Los registros de esta ejecución están en `out/touch-crop/`. El APK se genera en `android/app/build/outputs/apk/debug/app-debug.apk`, incluyendo OMT y Advanced Scene Switcher.

SHA256 del APK verificado: `6d53401b47890821d9b9d5e1f1f58d6acbb5fdc42470d0998ae247bd3bdfc691`.

## Comprobación posterior en el teléfono

El mismo 4 de diciembre se instaló el APK en el paquete principal y, durante la revisión de producto, se comprobó el recorrido de recorte **0 → 1 → 0 px** en Qt y Compose sobre Pantalla y en Flutter sobre Cámara. Qt respetó también el bloqueo de Cámara. Se volvió a Qt y se restauraron los márgenes y el bloqueo; la comparación detectó una diferencia en la coordenada relativa de Cámara, con posición absoluta y escala conservadas. No se presenta como una restauración exacta de todos los campos.

Las capturas reales mostraron limitaciones de espacio en los paneles, diferencias entre interfaces y un recorrido de consentimiento de captura que necesita mejoras. El detalle, la evidencia y los criterios de cierre están en el [plan de consolidación móvil](PLAN-CONSOLIDACION-MOVIL-2026-12-04.md).
