# Escalar y aislar

El mismo programa sirve para un servidor pequeño y para repartir el trabajo. Todo lo de aquí se activa con variables: sin tocarlas, CX sigue siendo un solo proceso con una sola base.

**Orden recomendado:** medir (`capacidad.md`), separar procesos, subir réplicas, dar base propia a un espacio, y solo entonces una instalación propia. Cada paso cuesta más de operar que el anterior.

## Separar procesos
`CX_ROLES` dice qué hace cada proceso. Por defecto, todo.

| Papel | Qué hace | Réplicas |
|---|---|---|
| `web` | Aplicación, API, portal, páginas, chat web y avisos de proveedores. | Las que hagan falta |
| `voice` | Escucha al nodo de voz, marca y responde a `/internal/telephony`. | Una; una segunda sirve de reserva |
| `jobs` | Eventos, flujos, plazos, envíos, cobros, tableros y transcripción. | Una o más |
| `ingestion` | Archivos, buzones y SFTP. Lo que más CPU y memoria usa a ratos. | Una o más |

Los que no son `web` responden 404 a todo lo demás aunque el proxy se equivoque. PostgreSQL impide que dos réplicas hagan el mismo trabajo, así que no hay que elegir un líder.

Con varias réplicas de `web`:
- **El proxy debe enviar a cada persona siempre a la misma** (en Nginx, `hash $http_authorization consistent`): el tope de peticiones se cuenta en la memoria de cada una. Sin eso, el tope real se multiplica por el número de réplicas. Los topes por página de captación y por canal de chat sí se cuentan por réplica en cualquier caso.
- **Todas necesitan la misma carpeta** de adjuntos y grabaciones.
- Cada proceso abre hasta `DB_POOL_MAX` conexiones. La suma tiene que caber en `max_connections`.

`onpremise/compose.yaml` y su proxy son un ejemplo completo y probado.

## Aislar un espacio
| Nivel | Qué se separa | Cómo |
|---|---|---|
| **Compartido** (Pool) | Nada: PostgreSQL impide ver lo de otros. | Por defecto |
| **Proceso propio** | Su trabajo de segundo plano no espera al de otros. | Un proceso con `CX_ONLY_TENANTS=UUID` y los demás con `CX_EXCEPT_TENANTS=UUID` |
| **Base propia** (Bridge) | Datos, copias, CPU y disco de la base. | `CX_DEDICATED_DATABASES`, abajo |
| **Instalación propia** (Silo) | Todo. | `onpremise/LEEME.md` |

`CX_ONLY_TENANTS` y `CX_EXCEPT_TENANTS` valen para el trabajo que se busca por espacio. No separan las peticiones de las personas.

### Dar base propia a un espacio
La base puede estar en el mismo PostgreSQL o en otro servidor.

1. **Crear la base** con sus dos roles:
   ```bash
   TO="psql -h NUEVA -U postgres" DB_PASSWORD=… DB_MIGRATOR_PASSWORD=… db/tenant.sh create stuvcx_banco
   ```
   Si está en el mismo PostgreSQL, usa las contraseñas que ya tienen los roles: son los mismos.
2. **Declararla en todos los procesos** y reiniciarlos. CX crea las tablas y sigue atendiendo desde la compartida.
   ```bash
   CX_DEDICATED_DATABASES="banco|UUID_DEL_ESPACIO|NUEVA|5432|stuvcx_banco"
   CX_DB_BANCO_PASSWORD=…
   CX_DB_BANCO_MIGRATOR_PASSWORD=…
   ```
3. **Mudarlo**, fuera de horario:
   ```bash
   FROM="psql -h ACTUAL -U postgres -d stuvcx" TO="psql -h NUEVA -U postgres -d stuvcx_banco" db/tenant.sh move UUID_DEL_ESPACIO
   ```
   El espacio se cierra (sus personas ven un aviso de que no está disponible), se copia en una sola transacción, se comprueban el número de filas y todas las relaciones, y se da por mudado. Los demás espacios no lo notan. En unos 15 segundos CX pasa a la base nueva.
4. **Añadir la base nueva a las copias de seguridad.**

Si algo falla, los datos siguen en el origen: `db/tenant.sh reopen UUID` lo vuelve a abrir. Después de que alguien trabaje en la base nueva ya no se puede volver atrás así, porque se perdería lo hecho.

Los datos antiguos se quedan cerrados en la base compartida. Borrarlos es una decisión aparte: hay que hacerlo a mano, con una copia hecha y cuando lo permita el plazo legal.

**Si la base de un espacio cae**, solo ese espacio se queda sin servicio. Lo que llega sin decir de quién es (un aviso, una llamada a un número) recibe un error temporal, para que el proveedor lo repita, en vez de perderse.

La organización que opera CX (`CX_OPERATOR_ORGANIZATION`) debe quedarse en la compartida, donde está la lista de empresas autorizadas. Y una empresa nueva crea primero su espacio en la compartida; después se muda.

### Para quien programa
- Toda tarea periódica lleva `@RunsIn(papel)`. `ArchitectureTest` lo exige.
- Buscar algo sin saber el espacio se hace con `TenantSearch`, que pregunta en todas las bases. Una consulta directa solo vería la compartida.
- Toda tabla lleva `tenant_id`. Si no, `tenant.sh` se niega a copiar el espacio.
- Una migración llega a todas las bases. La que falle en una dedicada deja a ese espacio sin servicio, no a los demás.

## Qué mirar para decidir
`/actuator/prometheus` da, por proceso: CPU y memoria, latencia de cada petición (`http_server_requests`) y conexiones usadas y en espera de cada base (`r2dbc_pool_*`; las dedicadas se llaman `dedicated-<nombre>`).

| Señal sostenida | Paso |
|---|---|
| p95 > 500 ms y CPU de CX > 60 % | Separar `web`, y luego más réplicas. |
| Conexiones en espera y PostgreSQL con CPU libre | Subir `DB_POOL_MAX`. |
| PostgreSQL > 60 % de CPU | Revisar las consultas más caras. Más réplicas de CX no ayudan. |
| Un espacio consume la mayor parte | Base propia. |
| Un contrato exige datos aparte | Base o instalación propia, según lo que pida. |

Son puntos de partida propuestos, no medidos.

## Lo que no hay
- Alta disponibilidad de PostgreSQL, varias zonas ni cambio automático de servidor.
- Reparto automático de espacios ni creación de bases desde la aplicación: lo hace quien opera.
- Lecturas en réplicas de PostgreSQL.
- Bus de mensajes ni Redis: la base y sus bloqueos bastan con lo medido.
