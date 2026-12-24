# Arquitectura

## Decisiones
1. **Monolito modular hexagonal.** Un desplegable; cada contexto con `domain`, `application`, `adapter` y contratos `api`. ArchUnit lo hace cumplir. Se extraen servicios solo con métricas que lo justifiquen.
2. **Dos repositorios.** Backend Kotlin + Spring Boot (WebFlux) y cliente Kotlin Multiplatform. KMP sustituye al React de la especificación por decisión del propietario.
3. **Identidad en Management.** CX no guarda contraseñas. Guarda pertenencia, roles y permisos propios y los lee en cada petición: suspender surte efecto de inmediato.
4. **Tenant = organización de Management.** Sale siempre del token. Aislamiento por RLS con `FORCE`, rol de aplicación sin propiedad de tablas y claves foráneas que incluyen `tenant_id`.
5. **Aislamiento Pool** ahora. Bridge/Silo se habilitan con bases por cliente sin cambiar el producto (Fase 12).
6. **Historia inmutable.** Auditoría y versiones de configuración no se actualizan ni borran.
7. **Eventos.** Outbox e inbox en PostgreSQL (contexto `events`). El evento se guarda en la misma transacción que el cambio y se entrega **al menos una vez**; la bandeja de entrada evita aplicarlo dos veces. Tras 8 intentos queda como fallido hasta que una persona lo reintente. Broker cuando el volumen lo pida.
8. **Frontera por institución.** Cada cliente, lead, campaña, oportunidad y venta es propio del espacio o de una institución. Los de una institución solo los ven las personas autorizadas en ella (o con `institutions.all`), y los duplicados nunca se buscan entre instituciones: una misma persona atendida para dos bancos tiene dos fichas. La auditoría sí es de todo el espacio.
9. **Identidad del cliente.** Las coincidencias por documento, correo o teléfono van a revisión humana; nada se une solo. Unir enlaza una ficha a la otra sin mover ni borrar datos.
10. **Telefonía aparte.** Señalización y medios en componentes especializados (candidatos: Kamailio, RTPengine, a validar con pruebas). Kotlin orquesta. Nada de audio en los event loops.
11. **Reparto del Contact Center.** El trabajo se entrega cuando el escritorio pregunta (`desk/sync`, cada pocos segundos); no hay procesos en memoria, así que cualquier réplica puede atender y un reinicio no pierde llamadas. PostgreSQL impide dos llamadas abiertas por persona y repartir dos veces el mismo contacto. Sin señal durante 90 s la persona queda desconectada y una llamada de entrada sin contestar vuelve a la cola a los 45 s. Pasar a WebSocket cuando la latencia o el número de agentes lo justifiquen.
12. **Permiso para llamar.** Las campañas de venta y publicidad solo llaman a quien autorizó llamadas para esa finalidad; las de atención, a quien no las rechazó. Se comprueba al cargar la base y otra vez al entregar cada contacto. «No volver a llamar» revoca el consentimiento.
13. **Configuración del Contact Center.** Colas, tipificaciones, formularios, pausas y campañas se versionan y no se borran, solo se desactivan. Restaurar guarda el contenido antiguo como versión nueva. Una llamada cerrada no se modifica y conserva la versión del formulario con que se respondió.

## Vista
```
KMP (web · Android · iOS · escritorio)
   │ HTTPS, Bearer de Management
Nginx ─► CX API (WebFlux) ─► PostgreSQL (RLS)
              │ JWKS y /tenant/me
              ▼
          Management
```

## Cuándo pasar de etapa
Medir CPU, RAM, latencia p95, conexiones, IOPS, disco, colas y llamadas simultáneas. Punto de partida para revisar: RAM > 75 % o CPU > 60 % sostenidas, p95 > 500 ms, disco > 70 %. Son umbrales propuestos, no medidos.
