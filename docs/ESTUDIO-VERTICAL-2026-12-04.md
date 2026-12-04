# Vertical 9:16

En Qt, abre **Herramientas → Producción en Vivo → Vertical 9:16**. El panel abre en **Escenas y fuentes** y la pestaña **Salida** reúne los modos de captura, la configuración, la transmisión, la grabación y Backtrack. Puedes crear una escena vacía o copiar las capas visibles y ocultas de Programa horizontal. Cada escena nueva se guarda en un lienzo de 720 × 1280 de la colección. La salida admite 720 × 1280 y 1080 × 1920.

Selecciona una escena y pulsa **Editar fuentes 9:16**. Arrastra la vista para mover la capa seleccionada o arrastra una esquina azul para cambiar su tamaño proporcionalmente. El control **Tamaño** indica el ancho de la capa como porcentaje del lienzo. Puedes usar el deslizador o los botones **−** y **+**. **Centrar** conserva el tamaño y el recorte. **Encuadre…** permite ajustar por separado el ancho y el alto, cambiar la rotación o aplicar un preajuste. **Más acciones** reúne las propiedades, los gráficos globales, la perspectiva 3D y la opción de quitar la capa.

**Activar** cambia el diseño de la salida vertical. El editor conserva la escena y el orden de capas horizontales. Flutter y Compose ofrecen la selección de escena en los ajustes de **Salida Vertical 9:16**. La edición del diseño se abre desde Qt.

Al reutilizar una cámara o una fuente de video, cada lienzo guarda su posición, recorte y visibilidad. La señal y su configuración de captura se comparten. Puedes crear una fuente nueva si necesitas ajustes propios. Los gráficos globales conservan su comportamiento compartido.

Para **Pantalla (Android)**, abre sus **Propiedades** y pulsa **Autorizar captura de pantalla**. Android muestra su solicitud de captura. Si la capa de Pantalla es compartida y la estás editando en vertical, la misma acción está en **Más acciones**. Puedes volver a solicitar el permiso desde allí si cierras el aviso o termina la sesión.

Se conservan las opciones de seguir Programa, vínculos con escenas horizontales, recorte del Programa, fondos, perspectiva, emisión, grabación y Backtrack. Las escenas verticales anteriores siguen disponibles. **Duplicar** permite copiar una de ellas al nuevo lienzo y mantener el original.

## Verificación

- En el Samsung SM-S931B, desde Qt, se copió Programa con cuatro capas. La escena se guardó en el lienzo secundario con dimensiones de 720 × 1280.
- En la copia se probó arrastrar una capa, recortarla, cambiar su orden, ocultarla y desbloquearla. La lista de escenas y los datos de las fuentes horizontales coincidieron con los de antes de la prueba. También pasó la comprobación nativa de aislamiento y serialización.
- Se comprobó en Qt el tamaño con los botones del control rápido y al arrastrar una esquina. En ambos casos se conservaron la proporción, el recorte y los datos horizontales. La pestaña **Salida** abrió con los tres modos y conservó el modo seleccionado.
- Desde las propiedades de **Pantalla (Android)** en Qt se abrió el aviso del sistema. Tras autorizarlo, Android inició la captura y la fuente se ajustó nuevamente a la rotación horizontal. Flutter y Compose usan el mismo botón nativo en sus inspectores de propiedades.
- La compilación ARM64, el análisis de Flutter y la reconstrucción de los 32 parches contra las 123 huellas del manifiesto pasaron. Quedan por comprobar en el teléfono el selector de escenas de Flutter y Compose y una transmisión real con el nuevo lienzo.
