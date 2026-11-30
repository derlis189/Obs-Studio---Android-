# Resolución posterior — EGM-R3-01

**Estado:** corrección aplicada y regresión en dispositivo aprobada. Se ejecutó después del dictamen R3 y con aprobación del usuario. No cambia el resultado histórico de la ronda ni constituye una ronda nueva de Goldfish.

## Corrección

- `AndroidSessionGate` ahora ofrece cierre no bloqueante para operaciones ISO. El preflight congela y drena productores de salida; si ya existe una operación ISO en curso, reabre las puertas y rechaza el cambio. Si no hay operaciones activas, comprueba salidas con la admisión cerrada y mantiene esa puerta cerrada durante el handoff.
- Los métodos de inicio/parada de multistream, grabación vertical y backtrack participan en la puerta de sesión. La parada vertical mantiene su ámbito hasta después de despachar el callback de archivo a Java, incluso después de liberar el mutex de multistream.
- Si Qt detecta trabajo o una salida activa, el preflight vuelve a abrir las puertas antes de rechazar el cambio.
- El contador Java sigue reteniendo el handoff mientras una copia pública ya iniciada está pendiente. La regresión ahora cubre el caso en que la exportación empieza después de reservar el cambio.

## Regresión

**PASS**, Samsung SM-S931B, Android API 37, paquete aislado `org.obsandroid.port.egmtest`, run ID `3398b90f159449e9b65b5497709972d2`. El resultado íntegro está en [`device-regression-R3-01.json`](device-regression-R3-01.json).

La prueba pausa la operación de parada vertical en el punto posterior a liberar su mutex. En el build EGM, esa pausa produce una ruta sintética y ejecuta el callback JNI hasta un host Java de prueba; el intento concurrente de handoff debe esperar a que vuelva el callback. También verifica que una exportación Java admitida tras reservar el cambio impide el handoff hasta que el contador vuelve a cero. El caso ISO comprueba que una operación ISO ya activa hace que el preflight rechace sin destruir la sesión.

Artefacto usado: `out/egm-remediation-2026-11-30/egm-regression.apk`; SHA-256 `DA68A2D9AD2F4788DDC0167688B5B0D36C800F955CCD726A9B63B6697899E4F7`. Se instaló únicamente el paquete de regresión; no se instaló ni reemplazó la app habitual.

El lanzador de pruebas limpia los datos del paquete aislado y su task Android antes de iniciar cada run, de modo que usa directorios frescos y pasa el `run_id` a `onCreate`. En dos intentos limpios previos, verificaciones anteriores e independientes de esta corrección fallaron antes del caso de handoff (`preview callback not reached` y `explicit key edit dropped service fields`); la ejecución PASS indicada incluye la suite completa, el callback JNI→Java y ambos casos Java/nativos de handoff.

## Límites

No se realizó una copia SAF/MediaStore real ni el cambio de pantallas Qt↔Flutter completo. La prueba valida el despacho del callback JNI a Java y la retención del handoff, pero no valida el contenido publicado en la galería. El dictamen EGM R3 conserva su estado histórico **no limpio**; no hubo una nueva revisión de los tres auditores.
