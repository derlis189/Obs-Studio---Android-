# Estándar de revisión del port existente

Este estándar se aplica a una auditoría del software ya implementado y sus afirmaciones documentadas, no a una propuesta de función nueva.

## Exactitud

Toda afirmación actual debe corresponder al código. Identificar documentación histórica como tal. Para un cierre previo, comprobar la propiedad que se declaró corregida, no solo la presencia de un nombre o guard. Diferenciar compatibilidad declarada, compilación y ejecución probada.

## Operación y fallos

Revisar propietarios y orden de cierre de libobs, UI, referencias a fuentes, hilos, locks, EGL, JNI y MediaCodec. Comprobar rutas de error y reintento, persistencia de escenas/perfiles y correspondencia entre controles y acciones. Un bool de cierre no sustituye una espera o un protocolo que asegure duración de objetos.

## Confianza y recursos

Comprobar autenticación y autorización en interfaces accesibles, validación de archivos/URLs, liberación de recursos y límites de memoria/colas. No reportar advertencias genéricas ni exigir cambios de seguridad sin un recorrido concreto y una consecuencia.

## Simplicidad y reproducibilidad

Buscar reutilización de mecanismos existentes antes de proponer nuevos motores o abstracciones. Distinguir complejidad necesaria para dos frontends de duplicación con divergencia observable. Verificar que parches, manifiestos y comandos puedan reconstruir los cambios presentes; no modificar ni resetear árboles existentes para probarlo.

## Evidencia y clasificación

- Blocker: impide confiar en una afirmación esencial o expone pérdida de datos, ejecución inválida o fallo grave en un recorrido identificado. No equivale automáticamente a P0 de producción: indicar impacto y condiciones.
- Major: defecto relevante, riesgo concreto sin resolver o carencia que impide verificar un comportamiento importante.
- Nit: mejora menor, claridad o mantenibilidad sin fallo operativo demostrado.

Cada hallazgo debe citar archivo/símbolo y líneas, cadena causal, consecuencia, recomendación y límites de comprobación. Preferir pocos hallazgos sustanciales; no inventar incidentes, porcentajes de mejora ni exigencias de funciones nuevas. Reportar también candidatos refutados cuando ayuden a no repetir falsos positivos. No escribir archivos ni ejecutar compilación desde revisores; devolver el informe al orquestador.
