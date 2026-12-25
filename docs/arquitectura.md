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
9. **Identidad del cliente.** Las coincidencias por documento, correo o teléfono van a revisión humana; nada se une solo. Unir enlaza una ficha a la otra sin mover ni borrar datos, y guarda lo necesario para separarlas.
10. **Telefonía aparte.** Señalización y medios en un nodo especializado; Kotlin orquesta y ningún audio pasa por sus event loops. Detalle en las decisiones 14 a 18.
11. **Reparto del Contact Center.** El trabajo se entrega cuando el escritorio pregunta (`desk/sync`, cada pocos segundos); no hay procesos en memoria, así que cualquier réplica puede atender y un reinicio no pierde llamadas. PostgreSQL impide dos llamadas abiertas por persona y repartir dos veces el mismo contacto. Sin señal durante 90 s la persona queda desconectada y una llamada de entrada sin contestar vuelve a la cola a los 45 s. Pasar a WebSocket cuando la latencia o el número de agentes lo justifiquen.
12. **Permiso para llamar.** Las campañas de venta y publicidad solo llaman a quien autorizó llamadas para esa finalidad; las de atención, a quien no las rechazó. Se comprueba al cargar la base y otra vez al entregar cada contacto. «No volver a llamar» revoca el consentimiento.
13. **Configuración del Contact Center.** Colas, tipificaciones, formularios, pausas y campañas se versionan y no se borran, solo se desactivan. Restaurar guarda el contenido antiguo como versión nueva. Una llamada cerrada no se modifica y conserva la versión del formulario con que se respondió.

14. **Motor de voz: FreeSWITCH.** Un solo componente cubre lo que pide la fase: SIP con carriers, teléfonos SIP, WebRTC, espera, grabación, escucha y susurro. Se probó en laboratorio con llamadas reales entre un navegador, el nodo y un carrier simulado. Kamailio y RTPengine reparten señalización y audio entre varios nodos, pero no graban ni mezclan: harían falta además de FreeSWITCH, no en su lugar. Se añadirán cuando un nodo no baste.
15. **Línea abierta.** El teléfono de cada persona hace una sola llamada al nodo al conectarse y queda abierto; CX le une cada cliente. Así contestar es inmediato, vale igual para navegador y teléfono SIP, y quien llama nunca depende de que suene otro aparato.
16. **CX decide, el nodo ejecuta.** Las órdenes salen solo cuando la transacción se confirma y los eventos se pueden repetir sin efecto. Lo que se pierda en un reinicio lo cierra un repaso cada 30 segundos y al reconectar. La configuración vive en PostgreSQL, versionada: el nodo no guarda nada.
17. **Conmutación.** Para llamadas nuevas: si una troncal falla (no si la persona está ocupada o no contesta) se prueba la siguiente de la ruta, y la que no responde se salta. Una llamada ya contestada no se mueve de carrier ni de nodo: si cae, se corta y se registra. Prometer otra cosa exigiría replicar el audio en curso.
18. **Secretos y grabaciones.** Las contraseñas de los carriers se cifran (AES-256-GCM) con una clave que solo está en el servidor, y la aplicación nunca las devuelve. Las grabaciones están en disco, se escuchan con permiso propio, cada escucha se audita y se borran al cumplir el plazo configurado.
19. **Un adaptador por proveedor y versión.** El núcleo de `omnichannel` no conoce a ningún proveedor: habla con un contrato (`MessagingAdapter`, `VideoAdapter`) y cada canal guarda qué proveedor y versión usa. Cambiar de versión es una decisión de quien administra, no un efecto del despliegue.
20. **Una sola fuerza de trabajo.** Omnicanal no tiene colas ni presencia propias: usa las del Contact Center a través de `contactcenter.api.ContactDesk`. El reparto ocurre cuando la bandeja pregunta, igual que con las llamadas.
21. **Envíos.** El mensaje se guarda en la misma transacción que la respuesta y se envía después, fuera de toda transacción y en orden dentro de cada conversación. Se entrega **al menos una vez**: con reserva de 2 minutos, 5 intentos y una referencia estable para que el proveedor pueda descartar repetidos.
22. **Lo que llega de fuera.** Chat web y avisos de proveedores entran sin token de Management. El espacio se deduce del canal con una función que solo devuelve su identificador; después rige RLS como siempre. Los avisos van firmados y son repetibles; del chat web se guarda solo la huella de la clave de cada sesión.
23. **Identidad en los canales.** Un teléfono o un correo sugiere fichas, pero solo una persona dice de quién es. Desde entonces vale para las siguientes conversaciones de esa dirección.
24. **Archivos de instituciones.** El original se guarda en PostgreSQL por partes, con su huella, y la base impide cambiarlo. Así entra en la misma transacción, el mismo respaldo y el mismo aislamiento que el resto. Pasar a un almacén de objetos cuando el volumen lo justifique. Cada lote recuerda la versión de plantilla con que se leyó.
25. **Proceso en segundo plano.** Los lotes se leen por partes, en pocos hilos aparte y con pocas conexiones, para no competir con las llamadas. Un proceso reserva el lote; si cae, otro lo retoma, y el que se quedó atrás no puede escribir. Con `CX_INGESTION_WORKERS=0` un nodo solo atiende peticiones.
26. **Quién entrega un archivo.** La institución sale siempre del canal o de la persona, nunca del archivo. En el correo solo vale lo que comprobó el servidor propio (DMARC o DKIM del dominio del remitente); lo demás va a cuarentena. Si hay antivirus configurado y no responde, el archivo espera.
27. **Portal bancario.** Usa las mismas operaciones que el equipo interno, con un alcance más estricto: quien solo tiene permisos `bank.*` ve lo de sus instituciones y nunca lo propio del espacio.
28. **Páginas públicas.** Son la única entrada sin sesión de personas ajenas: escriben un lead y no leen nada. La dirección lleva al espacio mediante una función que solo devuelve páginas publicadas; el resto pasa por RLS. HTML generado en el servidor, sin scripts, con política de contenido estricta, topes por visitante y por página, y campo trampa. El envío lleva un identificador, así que repetirlo no duplica el lead. Al consentimiento se le guarda la página, su versión y la política aceptada.
29. **Automatización.** Las reglas consumen eventos de negocio y actúan sobre el estado actual del registro. No publican eventos: una regla nunca dispara otra. Cada regla vale para una sola institución. Lo que hacen queda en el recorrido, no en la auditoría, que registra a personas.
30. **Workflow propio, sin motor externo.** Un flujo es una lista de pasos que solo avanza: ninguno da vueltas, así que todos terminan. Lo inician los eventos del outbox, con la versión que regía cuando ocurrió el hecho; lo que está en marcha termina con su versión. Cada avance va en su propia transacción y PostgreSQL impide que dos réplicas tomen la misma ejecución. Un error de datos la deja a la vista para que una persona la reintente; los demás se reintentan solos. Un flujo que inicia otro se corta al sexto encadenado.
31. **Aprobaciones que no se esquivan.** No se guarda un flujo en el que un rechazo o un silencio lleguen al paso que necesitaba aprobación, y nadie decide sobre lo que inició. Si el espacio exige una segunda persona para la configuración, también la exige para publicar flujos.
32. **Contratos entre módulos.** `workflow` crea y escala tareas por `operations.api`; ningún otro módulo conoce los flujos. Un módulo nuevo se conecta publicando sus eventos con sus datos y añadiéndolos al catálogo `Triggers`.
33. **Lo que dice el banco no se interpreta.** Una operación se identifica por su número dentro de cada institución. El texto del estado se guarda tal cual y solo cambia el estado de CX si una persona dijo antes a qué equivale; cada banco tiene sus equivalencias. Lo que llega tarde se anota sin aplicarse, y lo que contradice las reglas, el monto, el producto o el cliente queda como excepción hasta que alguien decide. Lo ya decidido no se vuelve a preguntar.
34. **Unión con las ventas.** Es por el número de operación, llegue antes la venta o el archivo, o la hace una persona. El documento del cliente nunca decide de qué operación se trata. Los datos sensibles de un archivo se quedan en el lote: no se copian a la operación.
35. **Conciliar no corrige.** Una conciliación compara las ventas de un periodo con lo reportado y guarda el resultado. No cambia ventas ni operaciones: cada diferencia se explica y solo entonces se cierra. Una vez cerrada, PostgreSQL impide modificarla.

## Vista
```
KMP (web · Android · iOS · escritorio)
   │ HTTPS, Bearer de Management
Nginx ─► CX API (WebFlux) ─► PostgreSQL (RLS)   ◄─ Instituciones: portal, /intake, SFTP y correo
   │          │        └─ órdenes y eventos ─► Nodo de voz ◄─ SIP y audio ─► Carriers
   │          │ JWKS y /tenant/me                  ▲
   │          ▼                                    │ audio y wss
   │      Management                               │
   └───────────────────────────────────────────────┘
```

## Cuándo pasar de etapa
Medir CPU, RAM, latencia p95, conexiones, IOPS, disco, colas y llamadas simultáneas. Punto de partida para revisar: RAM > 75 % o CPU > 60 % sostenidas, p95 > 500 ms, disco > 70 %. Son umbrales propuestos, no medidos.
