# Inteligencia

Qué calcula CX, con qué método y qué rutas lo entregan. Los tableros, pronósticos, hallazgos y leads están bajo `/api/v1/intelligence` y no usan ningún proveedor de IA. Lo que sale de las conversaciones está [al final](#conversaciones).

## Qué ve cada persona
Hace falta `intelligence.read` y, además, el permiso del área: `contact.supervise`, `growth.read`, `tasks.supervise` o `backoffice.read`, `revenue.read`, `ingestion.read`. Los datos de una institución solo los ve quien está autorizado en ella. Decidir sobre un hallazgo pide `intelligence.decide`. La probabilidad de los leads pide solo `growth.read`.

## Rutas
| Ruta | Qué da |
|---|---|
| `GET /areas` | Tableros que la persona puede abrir. |
| `GET /dashboards/{area}?from&to&institutionId&own` | Un tablero. `area`: `EXECUTIVE` o una de las anteriores. Sin fechas, los últimos 30 días. `own=true`: solo lo propio del espacio. |
| `GET /dashboards/{area}/report` | Lo mismo, en CSV. |
| `GET /forecasts/{indicador}?days=28` | Pronóstico de un indicador que se suma: `CALLS`, `CHATS`, `LEADS`, `VISITS`, `SALES`, `SALES_AMOUNT`, `TASKS`, `OPERATIONS`, `CHARGED`… |
| `GET /staffing?queueId&weeks=8&shrinkage=30` | Personas necesarias en una cola cada media hora de la semana. `weekday` 1 = lunes. |
| `GET /findings?area&status&after&limit` | Hallazgos, del más nuevo al más antiguo. |
| `GET /findings/{id}` · `GET /findings/queues` | Uno, y las colas donde se puede abrir una tarea. |
| `POST /findings/{id}/acceptance` | `{note?, followUp?: {queueId, priority}, version}` |
| `POST /findings/{id}/dismissal` | `{reason, version}` |
| `GET /leads?limit` · `GET /leads/{id}` | Leads abiertos por probabilidad de convertirse, con sus motivos. |
| `GET /lead-models` | El modelo de cada institución: con cuántos leads aprendió, cuánto acierta y si se usa. |

Un tablero trae todo lo necesario para pintarlo, así que una sola pantalla sirve para los siete:
```json
{"area":{"code":"SALES","label":"Ventas"},"period":{"from":"…","to":"…"},"grain":"DAY","refreshedAt":"…",
 "indicators":[{"code":"SALES_AMOUNT","label":"Monto vendido","help":"…","format":"MONEY","value":"160.50","previous":"120.00","change":"33.8","better":true}],
 "series":[{"code":"SALES_AMOUNT","label":"Monto vendido","format":"MONEY","points":[{"from":"2026-01-05","value":"20.00"}]}],
 "tables":[{"dimension":"PRODUCT","label":"Producto","columns":[{"code":"SALES","label":"Ventas","format":"COUNT"}],"rows":[{"id":"…","label":"Tarjeta","values":["3"]}]}]}
```
`format`: `COUNT`, `MONEY`, `PERCENT` (0 a 100), `DURATION` (segundos) o `SCORE`. Los números viajan como texto. `value` nulo significa que no hubo nada que medir: no es cero. `change` va en porcentaje, o en puntos si el indicador ya es un porcentaje. `better` nulo: el cambio no es ni bueno ni malo.

## Métodos
- **Sumas diarias.** Cada `CX_INTELLIGENCE_INTERVAL` (5 min) se rehacen las de ayer y hoy; una vez al día, las de los últimos 90 días, porque un lead antiguo puede convertirse hoy. Un cambio en algo más antiguo no se refleja.
- **Pronóstico.** Tres métodos sencillos (mismo día de la semana pasada, media de 8 semanas, tendencia). Se usa el que menos se equivocó al «pronosticar» las seis últimas semanas, y ese error se muestra. Pide 56 días de historia. No conoce feriados ni campañas futuras.
- **Personal.** Erlang C con el plazo y el objetivo de la cola. Supone que nadie cuelga.
- **Anomalías.** El día de ayer frente al mismo día de las 8 semanas anteriores, con mediana y desviación mediana.
- **Recomendaciones de campaña.** Solo si la diferencia supera el margen de error del 95 %.
- **Leads.** Regresión logística por institución, con lo que se sabía al entrar. Pide 200 leads terminados, y solo se usa si acierta con los más recientes, que no vio (AUC de 0,6 o más). Se entrena cada semana. No cambia el puntaje por reglas.

## Hallazgos
Doce tipos además de las anomalías: franja de llamada, intentos que no rinden, campaña floja, cola que se acumula, operaciones detenidas, estados sin equivalencia, conciliación con más diferencias, diferencia repetida, activadas sin cobrar, archivos con rechazos, clientes sin contacto y duplicados sin revisar.
Cada uno guarda su método, sus datos y lo que decidió una persona. CX no aplica ninguno: aceptar deja constancia y, si se pide, abre una tarea. Lo descartado no se repite en 30 días y lo aceptado, en 14. El que deja de ocurrir se cierra solo. Un flujo puede empezar con «Se detecta un hallazgo».

# Conversaciones

## Qué funciona sin contratar nada
| Función | Sin proveedor | Con Claude (`CX_AI_KEY`, de pago) | Con Whisper (`CX_TRANSCRIPTION_URL`) |
|---|---|---|---|
| Plantillas sugeridas | Sí | | |
| Temas en conversaciones escritas | Sí | | |
| Calidad de conversaciones escritas, por reglas | Sí | | |
| Respuesta sugerida y resumen | | Sí | |
| Preguntas abiertas de una pauta de calidad | | Sí | |
| Transcripción, temas, ritmo y calidad de las llamadas | | | Sí |

Whisper es de código abierto: se puede instalar un servidor propio con la ruta `/v1/audio/transcriptions` y el audio no sale de la red. También sirve uno contratado.
Configurar el servidor no basta: cada espacio tiene que activar `intelligence.ai` e `intelligence.transcription` en su configuración. Vienen apagados. `intelligence.aiDailyRequests` pone el tope diario de consultas (500).
El modelo es `claude-opus-5-6` salvo que `CX_AI_MODEL` diga otro. Anthropic exige conservar 30 días lo que se envía a ese modelo. Si se niega a contestar por precaución, la consulta se repite sola con otro modelo de Anthropic.

## Datos personales
Antes de guardar una transcripción o de enviar algo a la IA se ocultan correos, números de siete o más dígitos (tarjetas, documentos, cuentas, teléfonos), también dichos en palabras, y el nombre del cliente. No se reconocen direcciones ni nombres de terceros: reduce lo que se expone, no lo hace anónimo.
Una transcripción se borra con su grabación, junto con las frases citadas. Las respuestas de la IA se borran al mismo plazo.

## Rutas
**Asistencia** (`/api/v1/assistance`)
| Ruta | Qué da |
|---|---|
| `GET /` | Qué está configurado, qué acepta el espacio y cuántas consultas van hoy. |
| `GET /conversations/{id}/templates` | Hasta 5 plantillas que hablan de lo último que escribió la persona. |
| `POST /conversations/{id}/reply` | `{wish?}` → `{useId, model, content: {reply, missing}}`. Un borrador, solo para quien atiende. `missing`: qué comprobar antes de enviarlo. |
| `POST /conversations/{id}/summary` · `POST /calls/{id}/summary` | `{useId, model, content: {summary, request, pending[]}}` |
| `POST /uses/{useId}/outcome` | `{outcome: USED\|EDITED\|IGNORED}` |
| `GET /uses?after&limit` | Cada consulta: quién, para qué, modelo, versión de las instrucciones, tokens, respuesta y qué se hizo con ella. Pide `audit.read`. |

Si la IA está apagada, no responde o se agotó el tope, la ruta contesta 409 con el motivo en `message`.

**Temas** (`/api/v1/speech`)
| Ruta | Qué da |
|---|---|
| `GET·POST /topics` · `PUT /topics/{id}` | Tema: `{name, speaker?: AGENT\|CUSTOMER, phrases[], active}`. Al cambiar: `{plan, version}`. |
| `GET /report?from&to&kind` | Cuántas conversaciones tocaron cada tema, comparadas con el periodo anterior, y el ritmo de las llamadas. |
| `GET /dialogues?from&to&kind&topicId&after&limit` | Las conversaciones, con sus temas y una frase de cada uno. |
| `GET /calls/{interactionId}/transcript` | Lo que se dijo. Pide `recordings.listen` y queda auditado. |

**Calidad** (`/api/v1/quality`)
| Ruta | Qué da |
|---|---|
| `GET·POST /scorecards` · `PUT /scorecards/{id}` | Pauta: `{name, kind: CALL\|CHAT, queueIds[], criteria[], active}`. |
| `GET /proposals?status&after&limit` · `GET /proposals/{id}` | Notas propuestas, con el resultado y la evidencia de cada criterio. |
| `POST /proposals/{id}/answers` | `{version}`. La IA contesta las preguntas de la pauta. |
| `POST /proposals/{id}/confirmation` · `/discard` | `{score, comment, version}` · `{reason, version}` |

Un criterio es `{key, label, weight, kind, phrases[], seconds?, question?, critical}`. `kind`: `SAID` (con `seconds`, dentro de ese plazo), `NOT_SAID`, `MAX_SILENCE` (llamadas), `MAX_FIRST_REPLY` (escritas) o `QUESTION` (IA). Si falla uno `critical`, la nota es 0. `met` nulo: sin evaluar; no cuenta en la nota.

## Cómo funciona
- **Quién habla.** Las llamadas se graban en dos canales: el cliente en el izquierdo y quien atiende en el derecho. Cada canal se transcribe por separado, así que no hay que adivinar. En una grabación anterior, de un canal, no se sabe quién habla (`separated: false`).
- **Temas.** Comparación de palabras enteras, sin tildes ni mayúsculas. No entiende sinónimos: hay que escribirlos. Al crear o cambiar un tema se repasan los últimos 90 días.
- **Calidad.** Se revisa cada atención que termina con la primera pauta que le corresponde; la de una cola concreta gana a la general. La nota propuesta no cuenta para nadie hasta que otra persona la confirma. En una llamada, confirmar deja la evaluación definitiva de siempre.
- **IA.** Solo devuelve texto con un formato fijo: no puede enviar mensajes, consultar datos ni cambiar nada. Lo que escribe el cliente va marcado como material para leer.
