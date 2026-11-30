# Goldfish Annotated Review Report — ronda final (3)

**Target:** `docs/audits/2026-11-30/remediacion.md`, full file, snapshot de 84 líneas en `target-revisado.md`.\
**Resultado:** **no limpia**; 0 Blocker, 1 Major, 0 Nit.\
**Convergencia EGM:** no alcanzada. Ronda 2 fue no limpia, y esta ronda final también contiene un Major nuevo.

## Resultado de revisores

Tres revisores nuevos completaron: `codebase_details`, `design_critic` y `zoom_out`. No hubo fallos ni revisores ausentes. Dictámenes íntegros y límites: `revisores.md`.

Los hallazgos R2 de grupos Qt y sincronización del error RTMP **no reaparecieron**. Los tres revisores encontraron coherente el tratamiento separado de `sources`/`groups`; la publicación/lectura de error utiliza mutex dedicado. El revisor de código verificó que el target distingue correctamente los dos resultados de la barrera. Esto confirma esas correcciones en los recorridos inspeccionados, sin ampliar los límites de las pruebas sintéticas.

## Hallazgos priorizados

### EGM-R3-01 — design_critic-3-1 — Major — Una exportación Java puede empezar después de la última comprobación del cambio de interfaz

- **Ámbito del target:** `remediacion.md:11,54`.
- **Código relacionado:** `ObsHost.java:39–57,146–163`; `QtObsActivity.java:672–799,1242–1284`; `ModeSwitchActivity.java:40–47`; `obs-session.cpp:326–364,459–460`.
- **Discrepancia:** `reserveUiSwitch()` rechaza una exportación que ya está activa, pero no impide que `recordingExportStarted()` incremente el contador después de reservar. `switchUiProcess()` comprueba el contador bajo el lock y lo suelta antes de lanzar la actividad de cambio. `ModeSwitchActivity` mata el proceso viejo. Hay una ventana entre la comprobación final y el handoff donde el callback nativo puede iniciar la copia SAF/MediaStore en un worker de ese proceso.
- **Impacto:** el proceso puede morir mientras copia la grabación, dejando una exportación pública incompleta o un elemento MediaStore pendiente. El archivo original se conserva porque solo se elimina después de completar la copia; no se afirma pérdida del original.
- **AI Suggestion:** **PROPOSE FIX**.
- **Recomendación:** unificar la reserva y la admisión de callbacks de exportación, o cancelar el cambio y drenar toda exportación que empiece antes del handoff. Añadir una regresión concurrente en la ventana final.
- **Evidencia y límites:** inferido estáticamente de las llamadas y locks presentes. No se reprodujo esta carrera con SAF/MediaStore real. La regresión actual prueba solo una exportación ya contabilizada antes de reservar.

## Evidencia de congelación

El target completo tiene 84 líneas; SHA-256 `4fc85fb82b1a770ca0c6493cd18555cf01b1c113dd2b089ea8692b9001058b19`. Los **155 archivos fuente** registrados al inicio mantienen el mismo fingerprint al cierre y el target vivo coincide con el snapshot. Ver `fuentes-inicio.json` y `fuentes-fin.json`.

## Decisión

Al cierre de la revisión, esta última ronda solicitada quedó **no limpia** por un Major nuevo. En ese momento no se cambió el código ni se ejecutaron pruebas/builds durante el audit. Ronda 2 y ronda 3 no son dos rondas limpias consecutivas; por tanto, no corresponde declarar convergencia. La revisión se detuvo según la solicitud de una última EGM.

## Seguimiento posterior a la auditoría

Después de la revisión, el usuario aprobó aplicar la corrección. Se implementó un drenado de productores/exportaciones y una regresión concurrente en dispositivo; el Major quedó corregido en el código local. Esta implementación **no modifica el dictamen histórico** ni equivale a una nueva ronda de Goldfish. Detalles, evidencia y límites: [`resolucion-R3-01.md`](resolucion-R3-01.md).
