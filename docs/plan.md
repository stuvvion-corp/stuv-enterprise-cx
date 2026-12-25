# Plan por fases

Se respeta el orden y el alcance de la especificación (`especificacion.md`, sección 24). Cada fase se cierra con backend, cliente KMP, persistencia, permisos, auditoría, pruebas y documentación. No se comprometen fechas hasta medir el ritmo de las Fases 1 y 2.

| Fase | Contenido | Depende de | Estado |
|---|---|---|---|
| 0 | Diagnóstico, arquitectura, plan | — | Hecha (lo desplegado sin verificar) |
| 1 | Núcleo: tenancy, identidad, autorización, organización, configuración, auditoría | Management | Fusionada (CI en verde) |
| 2 | Administración empresarial sin SQL | 1, cliente KMP | Fusionada (CI del backend en verde; la del cliente, sin ejecutar por facturación) |
| 3 | Customer 360 y Growth | 2 | En revisión |
| 4 | Contact Center | 3; decisión de capacidad | En revisión (capacidad medida solo en local: `capacidad.md`) |
| 5 | Telefonía nativa | 4; carrier, puertos | En revisión (probada en laboratorio; sin carrier real) |
| 6 | Omnicanal | 4; proveedores de canal | En revisión (chat web propio; WhatsApp, SMS, correo y redes, solo simulados) |
| 7 | Ingesta de datos y portal bancario | 2; formatos de bancos | En revisión (sin formatos ni canales de un banco real) |
| 8 | Back office y conciliación | 7 | En revisión (sin archivos reales de ningún banco) |
| 9 | Operaciones y workflow | 8 | Fusionada; lo ligado al back office, en revisión con la 8 |
| 10 | Revenue | 8, 9 | En revisión (sin contratos reales; la factura se emite fuera) |
| 11 | Inteligencia e IA | datos de 3–10 | En revisión |
| 12 | Escala empresarial | métricas reales | En revisión (medida solo en local; sin infraestructura nueva) |
| 13 | Nube privada / on-premise | 12 | En revisión (probada en un equipo de ensayo; sin cliente ni servidor real) |

Gestiones que conviene iniciar ya por su plazo externo: carrier SIP, WhatsApp Business y formatos de archivo de los bancos.

## Fase 1: completado y pendiente
Completado: alta del espacio, invitaciones y activación sin SQL, roles y permisos, estructura e instituciones, configuración versionada, auditoría, aislamiento por RLS, pruebas.

Completado después: límite de peticiones por persona (en memoria, para una instancia) y correo de invitación con reenvío (sin probar con un proveedor real).

Pendiente: contratos, colas y campañas (llegan con sus fases); registro de integraciones, notificaciones, feature flags, gestión de archivos y claves de API; límite de peticiones para formularios públicos sin sesión; MFA (en Management); SSO/OIDC externo; despliegue en `stuvvion-infra`; pruebas de carga y de respaldo/restauración.

## Fase 2: completado y pendiente
Completado: renombrar el espacio y a las personas; filtrar personas por estado y rol; mover unidades y asignarles responsable; aprobación opcional de cambios de configuración (quien propone no aprueba); auditoría filtrable y exportable.

Pendiente: alta masiva de personas y aprobación para cambios de roles. El resto de entidades del centro de administración (sección 19) llega con la fase que las introduce.

## Fase 3: completado y pendiente
Completado:
- **Customer 360:** ficha con identificación, contactos, cuentas/productos/contratos, consentimientos con evidencia, personas de cada empresa e historial; revisión humana de duplicados; segmentos; documentos y cuentas enmascarados sin `customers.sensitive`.
- **Growth:** campañas de adquisición con resultados, leads con puntaje configurable y recorrido, conversión a cliente, embudo con etapas propias, oportunidades, ventas (con anulación, sin borrado), actividades y resumen comercial.
- **Páginas web de captación:** creadas y publicadas desde la aplicación, con formulario, política de privacidad obligatoria, consentimientos sin marcar de antemano, datos para buscadores, enlaces por canal (`utm_*`) y resultados (visitas, leads, convertidos). Se sirven en `/p/<dirección>`, sin JavaScript ni cookies.
- **Leads repetidos:** se avisa cuando comparten correo o teléfono y una persona decide. La campaña del repetido cuenta como ayuda si el original se convierte.
- **Automatización:** al entrar o calificarse un lead, perderse una oportunidad o registrarse una venta, asigna responsable por turnos y programa actividades. Sirve también para la retención: por ejemplo, llamar 90 días después de una venta.
- **Separar fichas unidas** por error, con su documento y las que ya tenía unidas. Lo registrado después de unirlas, consentimientos incluidos, se queda en la ficha que se conservó.
- **Eventos:** outbox, inbox, reintentos y eventos fallidos visibles en Auditoría.
- **Autorización por institución** en todo lo anterior.

Pendiente de las secciones 7 y 8 de la especificación:
- **Para publicar páginas en producción:** el proxy debe dirigir `/p/` a este servicio, fijar `X-Real-IP` y declararlo en `CX_CLIENT_IP_HEADER`. Ya está preparado en `stuvvion-infra` (`servidor-app/STUVCX-DESPLIEGUE.md`), sin aplicar todavía. Sin esa cabecera, detrás del proxy el tope por visitante puede contar a todas las visitas como una sola o dejarse engañar.
- El tope de envíos vive en memoria de cada réplica, y un ataque desde muchas direcciones puede agotar el de una página. Si ocurre, hará falta protección en el borde (WAF o CAPTCHA).
- Email marketing y automatizaciones que envían mensajes: necesitan proveedor de correo.
- Imágenes, dominio propio y vista previa de las páginas; mapa del sitio y análisis de buscadores; recorrido visual del cliente; condiciones por tiempo sin actividad.
- Al descartar un lead repetido, sus actividades abiertas siguen en la agenda.
- Los documentos se suman al historial con su fase.
- Retención y purga de eventos entregados. Búsqueda por texto sin índice: medir con volumen real antes de cargar bases grandes.

## Fase 4: completado y pendiente
Completado:
- **Escritorio del agente:** presencia, pausas con motivo, llamada ofrecida con cliente y guion, identificación de quien llama, tipificación, formulario, notas, compromisos y métricas del día.
- **Campañas de contacto:** entrada y salida, horario, vigencia, prioridad, intentos y reintentos; base de clientes desde segmentos; vista previa y progresiva.
- **Colas:** nivel de servicio, habilidades y personas que las atienden.
- **Tipificaciones** de dos niveles con resultado, vigencia y formulario propio; **formularios** configurables con validación. Todo versionado y restaurable.
- **Supervisión:** personas y colas en vivo, alertas, liberar a una persona, mover o abandonar llamadas en espera, evaluación de calidad y reporte.
- Permisos `contact.agent`, `contact.supervise` y `contact.manage`, frontera por institución, auditoría e historial del cliente.

Reglas que conviene conocer: un compromiso personal pasa a cualquier agente una hora después de lo prometido; un contacto en vista previa se libera a los 5 minutos; hay una sola evaluación por llamada y nadie evalúa las suyas.

Pendiente de la sección 9 de la especificación:
- Cargar una campaña directamente desde un archivo. Abrir casos solos a partir de una tipificación; hoy los abre una persona, y un flujo puede crear la tarea.
- Archivos adjuntos, base de conocimiento, tipificaciones de más de dos niveles y retención de datos.
- **Prueba de carga en el servidor real** con el número de agentes previsto. En local ya está hecha, con sus límites y cuellos de botella (`capacidad.md`).

## Fase 5: completado y pendiente
Completado:
- **Carriers y troncales desde la aplicación:** servidor, puerto, transporte, dominio, credenciales cifradas, registro, IP autorizadas, formato de número, prefijo y límite de llamadas. **Números** y **rutas** por destino, campaña y prioridad. Todo versionado, restaurable, auditado y vigente desde la siguiente llamada.
- **Estado:** vigilancia de cada troncal, historial de caídas, intentos con los códigos del carrier, totales y llamada de prueba.
- **Teléfono** en el navegador, o SIP para las demás plataformas.
- **Llamadas:** marcar, contestar, espera, dígitos, silencio, paso a otra campaña y resultado real de la red. Las de entrada llegan solas a la cola.
- **Menús de voz y horarios por número:** la tecla lleva a una cola, a otro menú, a un mensaje o cuelga; fuera del horario suena un aviso o se rechaza la llamada. Sin teclas, un menú sirve de aviso previo.
- **Marcación power y predictiva**, con máximo de abandono por campaña.
- **Supervisión:** escucha, susurro e intervención; grabación con pausa, reproducción auditada y borrado por plazo.
- **Fallos:** paso a la siguiente troncal, reconexión del teléfono y cierre de llamadas perdidas. Se admiten nodos de reserva, sin probar todavía con dos nodos reales.
- Permisos `telephony.read`, `telephony.manage`, `calls.monitor` y `recordings.listen`.

Comprobado en laboratorio, con la imagen del nodo, un carrier simulado y Chromium: audio en los dos sentidos, espera, grabación y su pausa, escucha (sin medir por separado la voz del agente), susurro (el cliente no lo oye), música de espera, troncal por UDP y por TCP, entrada, transferencia, abandono, ocupado, fallo 503 con paso a la segunda troncal, marcador, teléfono SIP y caída del nodo en plena llamada.

Depende de carriers o servidores reales, y **no está probado**:
- **Contrato con un carrier**, con números y con la IP del nodo autorizada. Cada carrier tiene sus formatos: habrá que ajustar la troncal con llamadas de prueba.
- **Servidor para el nodo** con IP pública fija, los puertos de `telephony/README.md` y `wss://` en Nginx. Se declara en `stuvvion-infra`; aquí no se ha tocado.
- **Capacidad en el servidor real:** en local, un núcleo aguantó 150 llamadas con teléfono SIP o 50 con navegador (`capacidad.md`). Los topes por defecto son una protección, no una promesa.
- **Redes de los agentes:** en algunas, el audio del navegador necesitará un servidor TURN (`CX_TELEPHONY_ICE_SERVERS` hoy admite solo STUN, sin credenciales).
- **Normativa:** aviso de grabación, plazo de conservación y reglas de marcación automática, con asesoría legal.

Pendiente de la sección 10 de la especificación:
- Transferencia a una persona concreta, conferencia, llamadas entre compañeros y buzón de voz.
- Voz sintética para los menús: hoy se suben audios grabados. Informe de qué opciones se eligen.
- Detección de contestador: hoy un buzón cuenta como contestada.
- Los avisos de la red («el número no existe») no se oyen; se ve su resultado.
- SIP sobre TLS y audio cifrado (SRTP) con el carrier.
- Alertas de troncal caída por correo o mensaje (hoy se ven en Telefonía) y copia de las grabaciones fuera del servidor.
- Límite de marcación por hora para evitar fraude; hoy limitan las llamadas simultáneas por troncal y los permisos.
- Teléfono integrado en escritorio, Android e iPhone.

## Fase 6: completado y pendiente
Completado:
- **Canales desde la aplicación:** WhatsApp, SMS, correo, chat web, redes y video, cada uno con su adaptador y su versión, cola, reglas por palabras, horario, plazos, bienvenida, cierre automático y clave cifrada. Todo versionado, restaurable y auditado.
- **Bandeja:** reparto automático a quien está disponible en el Contact Center, hasta un máximo por persona (`omnichannel.conversationsPerAgent`); tomar, transferir, notas internas, adjuntos, plantillas, videollamada, tipificación y cierre.
- **Plazos y escalamiento:** primera respuesta y siguientes, en horario de atención; al vencer se pasa a la cola de escalamiento y se avisa a supervisión. Lo que deja sin contestar quien se desconecta vuelve a la cola.
- **Permiso de la persona:** escribir primero exige consentimiento por canal y finalidad; «BAJA» lo revoca; fuera de 24 horas WhatsApp solo admite plantillas aprobadas.
- **Historial:** la conversación cerrada se suma al del cliente. Identificar a quien escribe lo decide siempre una persona.
- **Supervisión:** canales en vivo, historial de conversaciones y reporte por canal y por persona.
- **Chat web propio**, probado en Chromium, con páginas autorizadas y límite de solicitudes.
- Permiso nuevo `channels.manage`; atender y supervisar usan los del Contact Center.

Depende de proveedores, y **no está integrado ni probado**:
- **WhatsApp Business, SMS, correo y redes sociales.** Hacen falta contrato, cuenta y su documentación para escribir cada adaptador. Hasta entonces solo existe el simulado, que en producción no aparece.
- **Servicio de video:** basta la dirección de uno que cree la sala al abrir el enlace. No se ha probado con un servidor real.

Pendiente de la sección 11 de la especificación:
- Análisis antivirus de los adjuntos: hoy se comprueba el tipo por contenido, el tamaño, y se entregan siempre como descarga. Imprescindible antes de recibir archivos de proveedores reales.
- Plazo de conservación y borrado de mensajes y adjuntos, con asesoría legal.
- Que quien escribe por el chat web pueda enviar archivos; elegir archivos en Android e iPhone.
- Formularios al cerrar una conversación, envíos masivos y respuestas automáticas (Fase 11).
- WebSocket en lugar de consultas periódicas, cuando la latencia o el volumen lo justifiquen; y límite de solicitudes compartido si hay varias réplicas (hoy es por réplica).
- Prueba de carga.

## Fase 7: completado y pendiente
Completado:
- **Formatos:** Excel (XLSX y XLS), CSV y texto con separador, texto de posiciones fijas, JSON, XML y ZIP. Todo se lee como texto y se conservan los ceros iniciales; un número que Excel ya redondeó se rechaza. Los encabezados vacíos o repetidos se avisan y nunca se inventan.
- **Plantillas por institución:** se empiezan con un archivo de muestra. Definen origen de cada columna, tipo, obligatoriedad, transformaciones y validaciones. Se prueban sin guardar nada, las publica otra persona si la hay, y se puede volver a una versión anterior. Una versión nueva no altera lo ya procesado.
- **Lotes:** el original no se modifica nunca. Revisión, corrección con lo que había antes, aprobación, descarte, nuevo proceso, observaciones, historial y resultado en CSV.
- **Destinos:** fichas de clientes, con los consentimientos que la institución certifique, operaciones del back office (Fase 8), o registros que solo se guardan y se buscan por su número.
- **Canales:** aplicación, API con clave por canal, SFTP con clave pública y carpeta aislada, y buzón IMAP. Cada canal es de una sola institución.
- **Cuarentena:** archivos repetidos, sospechosos, infectados o de un remitente que no demuestra quién es. Lo que llega por correo siempre lo aprueba una persona.
- **Portal bancario:** cada institución ve solo sus archivos, registros, campañas y personas, y puede autorizar a su propia gente con permisos del portal.
- Permisos `ingestion.*` y `bank.*`.

Comprobado con archivos creados para las pruebas, un cliente SFTP real contra el servidor de CX, un buzón IMAP y un antivirus simulados.

Depende de los bancos o de los servidores, y **no está probado**:
- **Formatos reales.** No se conoce ninguno, así que CX no trae plantillas de ningún banco. Hay que crearlas con archivos de muestra.
- **Un buzón real** y su cabecera `Authentication-Results`, y la conexión SFTP o API desde el sistema de un banco.
- **Infraestructura:** antivirus ClamAV, puerto SFTP, publicar `/intake/` en Nginx, permitir ahí y en `/api/v1/ingestion/` cuerpos de 25 MB, y un disco que conserve la clave del servidor SFTP. Se declara en `stuvvion-infra`; aquí no se ha tocado.
- **Volumen:** los topes (25 MB por archivo y 200 000 registros) son una protección, no una medida. Los originales están en PostgreSQL: hay que vigilar su tamaño.

Pendiente de las secciones 12 a 14 de la especificación:
- Que CX recoja archivos del SFTP de un banco; hoy el banco los entrega.
- Crear un segmento con los clientes de un lote.
- Retención y borrado de archivos, y cifrado propio además del que tenga el disco.
- Límite de peticiones por clave en `/intake/`.

## Fase 8: completado y pendiente
Completado:
- **Operaciones:** se crean y actualizan con los archivos del banco, con todo su recorrido, el texto original de cada estado y su unión con la venta y el cliente.
- **Estados:** propios de cada espacio, con lo que representan y a cuáles pueden pasar, y equivalencias por banco. Si la configuración exige una segunda persona, también para las equivalencias.
- **Excepciones:** cambio de estado no previsto, producto o monto distinto y documento de otra persona. Se aceptan o se descartan con un motivo.
- **Entregas:** programar, coordinar de nuevo, salida, resultado, motivo si falla y agenda. El estado de la operación lo sigue diciendo el banco.
- **Casos:** reclamos, pedidos y consultas de un cliente, ligados a una operación y con su tarea.
- **Conciliación** por institución y periodo: coincidencias, diferencias explicadas, cierre y resultado en CSV.
- **Tareas** desde una operación o un caso, y nueve inicios de flujo: operación recibida, cambio de estado, entrega, activación, entrega fallida, excepción, estado sin reconocer, y caso abierto o resuelto.
- **Portal bancario:** operaciones y conciliaciones cerradas de su institución, sin nombres del equipo ni excepciones.
- Permisos `backoffice.*` y `cases.work`.

Comprobado con archivos creados para las pruebas. **No está probado** con archivos reales, ni con volumen: una conciliación admite hasta 50 000 ventas u operaciones como protección, no como medida.

Pendiente:
- Abrir casos desde un flujo y reabrir uno resuelto.
- Adjuntar archivos a entregas y casos; avisar al cliente o a quien entrega.
- Acciones sobre muchas operaciones a la vez, separar una operación unida por error y descartar una conciliación abierta.
- Lo que cambie después de cerrar un periodo no lo reabre ni lo avisa.

## Fase 9: completado y pendiente
Completado:
- **Colas de trabajo:** reparto manual, por turnos o a quien tiene menos, máximo por persona, plazo que corre en el horario de atención y salta feriados, escalado al vencer y evidencia obligatoria. Versionadas y restaurables.
- **Tareas:** tomar, empezar, poner en espera (detiene el plazo), completar, cancelar, reasignar, notas y evidencias. Lo de quien pierde el acceso vuelve a la cola.
- **Supervisión:** abiertas, sin responsable, vencidas, cumplimiento del plazo y tiempo medio, por cola y por persona.
- **Flujos:** 29 inicios (leads, oportunidades, ventas, tipificaciones, operaciones del banco, entregas, casos, ingresos, tareas o a mano), condiciones, decisiones, tareas, aprobaciones con plazo, esperas, notas y escalado. Borrador, publicación, versiones, restauración, prueba sin ejecutar y recorrido de cada ejecución.

Pendiente:
- Adjuntar archivos como evidencia (hoy, texto o enlace): falta el almacenamiento de archivos.
- Avisos por correo, webhooks y otras acciones externas; inicios por calendario.
- Planificación de turnos y evaluación de calidad de las tareas.
- Constructor con arrastrar y soltar, y **prueba de carga**.

## Fase 10: completado y pendiente
Completado:
- **Contratos** por institución, con condiciones versionadas: borrador, prueba con lo ya ocurrido, publicación (con segunda persona si el espacio la exige) e historial. Cobros y descuentos por hito o estado propio, por producto, con montos, porcentajes, niveles, mínimo y máximo; anulación por devolución, rechazo o cancelación; bonificaciones por volumen.
- **Elegibilidad:** cada operación se evalúa sola. Lo que no se cobra aparece con su motivo.
- **Libro de cobros** que solo crece: anulaciones, correcciones, créditos y ajustes son movimientos nuevos. PostgreSQL impide cobrar dos veces el mismo concepto y cambiar lo anotado.
- **Lotes:** borrador, exclusiones, aprobación, factura, pagos y retenciones, con sus anulaciones. Lo que exige conciliación espera a que se cierre una que ya haya visto el hecho.
- **Ajustes y objeciones** con propuesta y decisión. El banco objeta desde su portal.
- **Portal bancario:** contratos publicados y lotes aprobados de su institución, sin nombres del equipo ni notas internas.
- **Resumen** por periodo, exportación a CSV y seis inicios nuevos para los flujos.

Pendiente:
- **Sistema contable y facturación electrónica del SRI:** no hay integración. Se factura fuera y se registra a mano; el detalle sale en CSV o por la API.
- Leer los archivos de liquidación de los bancos y compararlos con los lotes. Hoy la diferencia entra como objeción o ajuste.
- Adjuntar el contrato firmado. Avisar de facturas vencidas: se ven en el resumen, pero no inician un flujo.
- Ajustes que el sistema proponga, y repartir ingresos por campaña o persona.
- Probar con un contrato real y medir con volumen real.

## Fase 11: completado y pendiente
Completado (métodos y rutas en `inteligencia.md`):
- **Tableros:** ejecutivo, Contact Center, marketing, ventas, operaciones, ingresos y calidad de datos, comparados con el periodo anterior y con exportación a CSV.
- **Pronósticos** con su error medido y **personal necesario** por cola y media hora.
- **Hallazgos:** anomalías, optimización de campañas, cuellos de botella, conciliación, ingresos sin cobrar y calidad de datos, con su evidencia y la decisión de una persona.
- **Probabilidad de conversión de los leads**, por institución y con motivos.
- **Asistencia al agente:** plantillas sugeridas sin IA; respuesta sugerida y resumen con Claude.
- **Transcripción** de las llamadas con Whisper, **temas** y ritmo de la conversación.
- **Calidad automática:** pautas con reglas, nota propuesta para cada atención y confirmación de una persona.
- Permisos `intelligence.read` e `intelligence.decide`, y un inicio nuevo para los flujos.

**No está probado** con la API de Claude ni con un Whisper reales, porque no hay claves ni servidor: las pruebas usan imitaciones que hablan sus protocolos. La grabación en dos canales sí se probó con FreeSWITCH 1.10.12.
Tampoco está probado con datos reales ni con volumen: los umbrales son un punto de partida y hay que ajustarlos con los primeros meses de operación.

Pendiente:
- Ayuda durante la llamada, mientras se habla: necesita transcripción en directo.
- Incluir las transcripciones, los borradores de la IA y las probabilidades en la exportación y el borrado de datos de una persona (LOPDP).
- La nota de las conversaciones escritas no suma todavía en el indicador «Calidad» del tablero, que es de llamadas.
- Metas por indicador, tableros que cada persona arme y envío programado de reportes.
- Feriados y campañas futuras en el pronóstico.
- Medir el repaso diario con millones de llamadas.

## Fase 12: completado y pendiente
Completado (guía en `escala.md`):
- **Procesos separados** para atender, llamar, trabajo de segundo plano y archivos, con varias réplicas de cada uno.
- **Base de datos propia para un espacio**, y su mudanza con comprobación de cada tabla y cada relación. Si cae, los demás siguen.
- **Proceso de segundo plano propio** para un espacio.
- **Consultas** que recorrían todos los clientes en Customer 360, Growth, conversaciones y back office, y la pantalla de supervisión.
- **Medición** con varios procesos (`capacidad.md`).

Pendiente:
- **Demostrar los 10.000 agentes.** Hace falta un entorno parecido al real, con el generador de carga en otras máquinas. Aquí no se ha medido ni se promete.
- **Infraestructura:** nada se ha creado ni cambiado. Más servidores, PostgreSQL gestionado o varias zonas son una decisión con costo.
- Alta disponibilidad de PostgreSQL y lecturas en réplicas.
- Volver de una base propia a la compartida, y borrar los datos antiguos tras mudar.
- Topes por página de captación y por canal de chat compartidos entre réplicas.

## Fase 13: completado y pendiente
Completado (guía en `onpremise/LEEME.md`):
- **Paquete** con todas las imágenes, que se instala sin descargar nada, para AMD64 o ARM64.
- **Instalación, actualización con vuelta atrás automática, copia cifrada, prueba de la copia, restauración, cambio de contraseñas, estado y diagnóstico** con una sola orden, `cx.sh`.
- **Seguridad:** HTTPS, claves generadas en el servidor, base sin salida a internet, contenedores sin privilegios.
- **Prueba automática** de todo el recorrido (`onpremise/test/run.sh`), con el MVP y dos réplicas.

Pendiente:
- **Management en el servidor del cliente.** CX lo necesita para que las personas entren. Sin conexión a internet hay que instalarlo también, y eso es de su propio repositorio.
- Probar en un servidor real, con ARM64, con el nodo de voz y con la aplicación web definitiva.
- Publicar los paquetes al sacar una versión: hoy se arman a mano con `onpremise/package.sh`.
- Firmar los paquetes: la huella detecta daños, no demuestra quién lo hizo.
- Más de un servidor.
