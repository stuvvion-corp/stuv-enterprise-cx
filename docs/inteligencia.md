# Inteligencia

Qué calcula CX, con qué método y qué rutas lo entregan. Todo está bajo `/api/v1/intelligence` y nada de esto usa un proveedor de IA.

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
