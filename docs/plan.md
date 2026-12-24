# Plan por fases

Se respeta el orden y el alcance de la especificación (`especificacion.md`, sección 24). Cada fase se cierra con backend, cliente KMP, persistencia, permisos, auditoría, pruebas y documentación. No se comprometen fechas hasta medir el ritmo de las Fases 1 y 2.

| Fase | Contenido | Depende de | Estado |
|---|---|---|---|
| 0 | Diagnóstico, arquitectura, plan | — | Hecha (lo desplegado sin verificar) |
| 1 | Núcleo: tenancy, identidad, autorización, organización, configuración, auditoría | Management | Fusionada (CI en verde) |
| 2 | Administración empresarial sin SQL | 1, cliente KMP | Fusionada (CI del backend en verde; la del cliente, sin ejecutar por facturación) |
| 3 | Customer 360 y Growth | 2 | Primera entrega fusionada; segunda en revisión |
| 4 | Contact Center | 3; decisión de capacidad | Fusionada (capacidad sin medir) |
| 5 | Telefonía nativa | 4; carrier, puertos | Fusionada (probada en laboratorio; sin carrier real) |
| 6 | Omnicanal | 4; proveedores de canal | Pendiente |
| 7 | Ingesta de datos y portal bancario | 2; formatos de bancos | Pendiente |
| 8 | Back office y conciliación | 7 | Pendiente |
| 9 | Operaciones y workflow | 8 | Pendiente |
| 10 | Revenue | 8, 9 | Pendiente |
| 11 | Inteligencia e IA | datos de 3–10 | Pendiente |
| 12 | Escala empresarial | métricas reales | Pendiente |
| 13 | Nube privada / on-premise | 12 | Pendiente |

Gestiones que conviene iniciar ya por su plazo externo: carrier SIP, WhatsApp Business y formatos de archivo de los bancos.

## Fase 1: completado y pendiente
Completado: alta del espacio, invitaciones y activación sin SQL, roles y permisos, estructura e instituciones, configuración versionada, auditoría, aislamiento por RLS, pruebas.

Pendiente: correo de invitación; contratos, colas y campañas (llegan con sus fases); registro de integraciones, notificaciones, feature flags, gestión de archivos y claves de API; límite de peticiones; MFA (en Management); SSO/OIDC externo; despliegue en `stuvvion-infra`; pruebas de carga y de respaldo/restauración.

## Fase 2: completado y pendiente
Completado: renombrar el espacio y a las personas; filtrar personas por estado y rol; mover unidades y asignarles responsable; aprobación opcional de cambios de configuración (quien propone no aprueba); auditoría filtrable y exportable.

Pendiente: alta masiva de personas, correo de invitación y aprobación para cambios de roles. El resto de entidades del centro de administración (sección 19) llega con la fase que las introduce.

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
- **Para publicar páginas en producción:** el proxy debe dirigir `/p/` a este servicio, fijar `X-Real-IP` y declararlo en `CX_CLIENT_IP_HEADER`. Se hace en `stuvvion-infra`; aquí no se ha tocado. Sin esa cabecera, detrás del proxy el tope por visitante puede contar a todas las visitas como una sola o dejarse engañar.
- El tope de envíos vive en memoria de cada réplica, y un ataque desde muchas direcciones puede agotar el de una página. Si ocurre, hará falta protección en el borde (WAF o CAPTCHA).
- Email marketing y automatizaciones que envían mensajes: necesitan proveedor de correo.
- Imágenes, dominio propio y vista previa de las páginas; mapa del sitio y análisis de buscadores; recorrido visual del cliente; condiciones por tiempo sin actividad.
- Al descartar un lead repetido, sus actividades abiertas siguen en la agenda.
- Importación de bases (Fase 7). Llamadas, mensajes, casos, entregas, activaciones y documentos se suman al historial con sus fases.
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
- Otros canales (Fase 6), importar bases desde archivos (Fase 7), y flujos y casos a partir de una tipificación (Fase 9).
- Archivos adjuntos, base de conocimiento, tipificaciones de más de dos niveles y retención de datos.
- **Prueba de carga** con el número de agentes previsto, para tomar la decisión de capacidad de esta fase.

## Fase 5: completado y pendiente
Completado:
- **Carriers y troncales desde la aplicación:** servidor, puerto, transporte, dominio, credenciales cifradas, registro, IP autorizadas, formato de número, prefijo y límite de llamadas. **Números** y **rutas** por destino, campaña y prioridad. Todo versionado, restaurable, auditado y vigente desde la siguiente llamada.
- **Estado:** vigilancia de cada troncal, historial de caídas, intentos con los códigos del carrier, totales y llamada de prueba.
- **Teléfono** en el navegador, o SIP para las demás plataformas.
- **Llamadas:** marcar, contestar, espera, dígitos, silencio, paso a otra campaña y resultado real de la red. Las de entrada llegan solas a la cola.
- **Marcación power y predictiva**, con máximo de abandono por campaña.
- **Supervisión:** escucha, susurro e intervención; grabación con pausa, reproducción auditada y borrado por plazo.
- **Fallos:** paso a la siguiente troncal, reconexión del teléfono y cierre de llamadas perdidas. Se admiten nodos de reserva, sin probar todavía con dos nodos reales.
- Permisos `telephony.read`, `telephony.manage`, `calls.monitor` y `recordings.listen`.

Comprobado en laboratorio, con la imagen del nodo, un carrier simulado y Chromium: audio en los dos sentidos, espera, grabación y su pausa, escucha (sin medir por separado la voz del agente), susurro (el cliente no lo oye), música de espera, troncal por UDP y por TCP, entrada, transferencia, abandono, ocupado, fallo 503 con paso a la segunda troncal, marcador, teléfono SIP y caída del nodo en plena llamada.

Depende de carriers o servidores reales, y **no está probado**:
- **Contrato con un carrier**, con números y con la IP del nodo autorizada. Cada carrier tiene sus formatos: habrá que ajustar la troncal con llamadas de prueba.
- **Servidor para el nodo** con IP pública fija, los puertos de `telephony/README.md` y `wss://` en Nginx. Se declara en `stuvvion-infra`; aquí no se ha tocado.
- **Capacidad:** cuántas llamadas aguanta un nodo se sabrá con una prueba de carga. Los topes por defecto son una protección, no una promesa.
- **Redes de los agentes:** en algunas, el audio del navegador necesitará un servidor TURN (`CX_TELEPHONY_ICE_SERVERS` hoy admite solo STUN, sin credenciales).
- **Normativa:** aviso de grabación, plazo de conservación y reglas de marcación automática, con asesoría legal.

Pendiente de la sección 10 de la especificación:
- Transferencia a una persona concreta, conferencia, llamadas entre compañeros, buzón de voz, menú de voz (IVR) y horarios por número.
- Detección de contestador: hoy un buzón cuenta como contestada.
- Los avisos de la red («el número no existe») no se oyen; se ve su resultado.
- SIP sobre TLS y audio cifrado (SRTP) con el carrier.
- Alertas de troncal caída por correo o mensaje (hoy se ven en Telefonía) y copia de las grabaciones fuera del servidor.
- Límite de marcación por hora para evitar fraude; hoy limitan las llamadas simultáneas por troncal y los permisos.
- Teléfono integrado en escritorio, Android e iPhone.
