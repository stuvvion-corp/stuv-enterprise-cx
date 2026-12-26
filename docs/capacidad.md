# Capacidad: qué se ha medido

**Estos números no son la capacidad de producción.** Salen de una sola máquina de 4 núcleos virtuales (Xeon a 2,3 GHz) y 15 GB, donde también corrían el generador de carga y el carrier simulado, sin red real, sin Nginx y con un solo espacio de trabajo. Cada escalón se midió una vez, durante 20 o 30 segundos. Sirven para comparar versiones, encontrar cuellos de botella y hacer un primer dimensionamiento. **No demuestran los 10.000 agentes de la especificación.**

Medido el 24 de diciembre de 2026 con Java 21 (producción usa 25), PostgreSQL 17 sin ajustes y escritura real a disco, 10 conexiones y 20.000 clientes.

## Resultado
Se da por bueno un escalón con p95 de 500 ms o menos y 1 % de errores o menos (umbral de `arquitectura.md`); en el audio, sin llamadas fallidas y con un 1 % o menos de los tramos por debajo del 98 % de los paquetes.

| Escenario | Recursos | Último escalón bueno | Primer escalón malo | Qué se agota |
|---|---|---|---|---|
| Escritorio, teléfono externo | CX 2 núcleos, PostgreSQL 1 | 1.000 agentes (p95 96 ms) | 1.200 (p95 1.107 ms) | PostgreSQL |
| Marcador automático, nodo simulado | CX 2 núcleos, PostgreSQL 1 | 400 agentes, 308 llamadas a la vez (p95 89 ms) | 600 (el marcador no da abasto) | PostgreSQL |
| Audio real, teléfono SIP, con grabación | Nodo de voz 1 núcleo | 150 llamadas a la vez, sin pérdidas | 200 (11 fallidas) | CPU del nodo |
| Audio real, navegador (Opus cifrado), con grabación | Nodo de voz 1 núcleo | 50 llamadas a la vez (2 tramos de 200 al límite) | 75 (llega el 72 % del audio) | CPU del nodo |

Con 600 agentes el escritorio aún responde (p95 179 ms), pero solo hay 314 llamadas a la vez, casi las mismas que con 400: parte de la gente espera a que se marque. Por eso se da por malo aunque no pase el umbral.

## Escritorio
| Agentes | Peticiones/s | p95 ms | CPU CX | CPU PostgreSQL |
|---|---|---|---|---|
| 600, antes de la corrección | 151 | 402 | 0,62 | 0,86 |
| 800, antes de la corrección | 184 | 839 | 0,71 | 0,99 |
| 600 | 153 | 41 | 0,83 | 0,49 |
| 800 | 203 | 41 | 0,80 | 0,61 |
| 1.000 | 253 | 96 | 0,95 | 0,86 |
| 1.200 | 278 | 1.107 | 1,06 | 0,96 |

CPU en núcleos. Sin errores en ningún escalón. CX usó entre 490 y 570 MB y PostgreSQL unos 145 MB. Con 1.000 agentes: 286 transacciones/s, 276 KB/s de registro de escritura (WAL) y 258 escrituras confirmadas a disco (fsync) por segundo.

## Marcador
| Agentes | Llamadas a la vez | p95 ms | De contestar a conectar, p95 ms | CPU CX | CPU PostgreSQL |
|---|---|---|---|---|---|
| 300, antes de la corrección | 228 | 116 | 412 | 0,98 | 0,55 |
| 400, antes de la corrección | 102 | 1.882 | 8.326 | 1,70 | 0,78 |
| 300 | 233 | 45 | 161 | 0,88 | 0,52 |
| 400 | 302 | 62 | 230 | 0,91 | 0,68 |
| 400, con el código de las Fases 6, 7 y 9 | 308 | 89 | 327 | 1,08 | 0,66 |
| 600 | 314 | 179 | 528 | 1,22 | 0,89 |
| 800 | 220 | 867 | 3.227 | 1,19 | 0,96 |

## Un proceso o varios
Medido el 25 de diciembre de 2026 con las correcciones de la Fase 12 y los mismos 2 núcleos para CX en total. Una medida de 20 segundos por fila.

| Escenario | Procesos de CX | p95 ms | De contestar a conectar, p95 ms | CPU CX | CPU PostgreSQL | RAM CX |
|---|---|---|---|---|---|---|
| Escritorio, 1.000 agentes | 1 | 47 | — | 0,91 | 0,63 | 540 MB |
| Escritorio, 1.000 agentes | 3: dos `web` y el resto | 42 | — | 1,07 | 0,62 | 1.508 MB |
| Marcador, 400 agentes, unas 306 llamadas | 1 | 29 | 116 | 0,73 | 0,46 | 557 MB |
| Marcador, 400 agentes, unas 306 llamadas | 4: dos `web`, `voice` y el resto | 45 | 158 | 1,11 | 0,55 | 1.948 MB |

Sin errores. **En un mismo servidor, más procesos no dan más capacidad:** gastan más CPU y memoria. Sirven para que un trabajo pesado no frene las llamadas, para que la caída de uno no pare a los demás y para repartir CX entre servidores. Cuánto se gana con varios servidores no se ha medido; el límite sería PostgreSQL. No se repitieron los escalones de más de 1.000 agentes.

## Audio
| Teléfono | Llamadas | Fallidas | Audio recibido, nodo / extremos | CPU nodo | RAM nodo |
|---|---|---|---|---|---|
| SIP | 50 | 0 | 100 % / 100 % | 0,23 | 87 MB |
| SIP | 150 | 0 | 100 % / 100 % | 0,62 | 204 MB |
| SIP | 200 | 11 | 100 % / 98,4 % | 0,96 | 265 MB |
| Navegador | 25 | 0 | 100 % / 100 % | 0,36 | 60 MB |
| Navegador | 50 | 0 | 99,5 % / 98,3 % | 0,63 | 97 MB |
| Navegador | 75 | 0 | 88,5 % / 71,9 % | 0,88 | 131 MB |

El audio se estropea antes de llegar al 100 % de CPU: para dimensionar, no pasar del 60 %. Cada llamada grabada ocupa 16 KB/s, unos 57 MB por hora. Los topes por defecto del nodo (500 sesiones, dos por llamada) permiten 250 llamadas, más de lo que aguantó un núcleo: hay que ajustarlos al servidor real.

## Cuellos de botella
1. **Corregido: leer la llamada en curso recorría todos los clientes.** Era el 77 % del tiempo de PostgreSQL y crecía con la base: 63 ms por lectura con 200.000 clientes, 0,3 ms ahora. Con RLS, `id = coalesce(…)` no usa el índice. El mismo patrón se corrigió después en el resto de módulos: leer una ficha entre 200.000 pasa de 25 a 0,09 ms (una sola lectura con `EXPLAIN ANALYZE`).
2. **Corregido: cada consulta del escritorio leía las líneas de todo el espacio** para quedarse con una. Ahora lee solo la suya.
3. **Corregido: el reparto de llamadas contestadas.** Por cada una se comprobaban los permisos de todas las personas libres, de una en una, y las llamadas simultáneas hacían cola por la misma persona. Ahora se comprueban juntas y se salta a quien ya está tomado. Además, conectar a quien contestó no espera a que se marquen las siguientes.
4. **Mejorado: la pantalla de supervisión** (`/live`) tardaba 39 ms en PostgreSQL con 1.000 agentes; ahora 15 ms. Sigue siendo la consulta más cara del escritorio (un tercio del tiempo de PostgreSQL) y el siguiente límite.

Por lectura del código, sin medir: el marcador lanza como mucho 20 llamadas por segundo y campaña, y los eventos de un espacio se entregan en tandas de 100 cada 2 segundos.

## Cómo se simula
- **Agentes:** mismas peticiones y frecuencia que la aplicación (cada 5 s, o 2 s con teléfono conectado). Hablan de 20 a 40 s y registran de 5 a 15 s, menos que en la realidad: cada uno da más trabajo del normal. Hay una pantalla de supervisión por cada 20.
- **CX:** el jar real en su proceso, con los dos roles y límites de base de datos de producción. Management es simulado.
- **Marcador:** el nodo simulado habla el protocolo real sin audio y contesta el 100 % de las llamadas.
- **Audio:** la imagen de `telephony/` con el carrier del laboratorio y sin CX. El modo navegador usa Opus cifrado por SIP; no incluye WebRTC completo (ICE, DTLS) ni redes con pérdidas.

## Sin medir
CX y el nodo real a la vez bajo carga, llamadas de entrada, varios espacios, réplicas en servidores distintos, bases dedicadas bajo carga, si separar procesos protege las llamadas durante una carga de archivos, varias horas seguidas, bases grandes, archivos, mensajería y carriers reales. Tampoco el WebSocket: estas mediciones son del escritorio consultando por HTTP, que sigue siendo el respaldo.

## Repetirlo
Requiere Linux y Docker. No toca servidores ni carriers.
```bash
./gradlew loadTest -Pscenario=desk   -Psteps=600,800,1000 -Pcores=0,1/2/3
./gradlew loadTest -Pscenario=dialer -Psteps=100,200,300  -Pcores=0,1/2/3
docker build -t stuv-cx-voice telephony
./gradlew loadTest -Pscenario=media -Psteps=50,150,200 -Phold=20 -Pcores=0/1,2/3
./gradlew loadTest -Pscenario=media -Pphone=web -Psteps=25,50,75 -Phold=20 -Pcores=0/1,2/3
```
Con `-Pprocesses=web/web/voice,jobs,ingestion` se arranca un proceso de CX por cada grupo.
`cores` reparte los núcleos: CX/PostgreSQL/generador, o nodo/carrier/generador en `media`. También se admiten `hold` (segundos de medida), `pool` (conexiones), `customers` e `image`. Se detiene al pasar el umbral y deja un CSV en `build/reports/load`. No ejecutar nada más a la vez.
Antes de producción hay que repetirlo en el servidor elegido, con el generador en otra máquina.
