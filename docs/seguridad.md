# Seguridad, bloqueos y protección de datos

## Antes de cargar datos reales
1. Define `CX_TELEPHONY_KEY` (`openssl rand -base64 32`) y guárdala **fuera** de la copia de seguridad y del servidor. Cifra las contraseñas de los carriers, las claves de los canales, el segundo paso, las grabaciones, los adjuntos y los archivos importados. Si se pierde, los archivos no se recuperan. Sin ella, los archivos se guardan sin cifrar.
2. Define `CX_CLIENT_IP_HEADER` con la cabecera que escribe el proxy. Sin ella, las reglas por red ven la dirección del proxy.
3. Define `CX_PUBLIC_URL` si alguna empresa usará su propio inicio de sesión.
4. Cada persona con administración activa su segundo paso; después cambia `security.secondStep` a `privileged` o `all`. Viene en `optional`.
5. Decide los plazos de `privacy.retentionDays`. Viene vacío: nada caduca, salvo las grabaciones (`telephony.recordingDays`, 90 días).

## Acceso
- **Segundo paso:** código de una aplicación (TOTP) y diez códigos de recuperación. Vale para la sesión durante `security.secondStepHours`. Es de CX: no cambia el inicio de sesión de otros productos de STUVVION.
- **Reglas de acceso:** por permiso o rol, limitan redes, días y horas, exigen un segundo paso reciente o entrar con la cuenta de la empresa.
- **Inicio de sesión de la empresa:** OpenID Connect con PKCE. La persona tiene que estar invitada; el proveedor solo confirma quién es. SAML no está incluido.

| Respuesta | Código | Qué hace el cliente |
|---|---|---|
| 403 | `mfa_enrollment_required` | Llevar a activar el segundo paso |
| 403 | `mfa_required` | Pedir el código y repetir la petición |
| 401 | `session_ended` | Volver a iniciar sesión |

`GET /api/v1/me` devuelve `secondStep` (`NONE`, `ENROLL`, `VERIFY`) y `companyCode`.

### Rutas
| Ruta | Cuerpo → respuesta |
|---|---|
| `GET /api/v1/security/second-step` | Estado |
| `POST …/second-step/enrollment` | → `{secret, uri}` |
| `POST …/second-step/confirmation` · `…/recovery-codes` | `{code}` → `{codes}` |
| `POST …/second-step/verification` · `…/removal` | `{code}` |
| `POST /api/v1/members/{id}/second-step-reset` · `…/company-unlink` | 204 |
| `GET·POST /api/v1/security/access-rules`, `PUT …/{id}`, `GET …/{id}/versions` | `{name, plan{permissions, roles, networks, days, from, to, secondStepMinutes, companyOnly}, active, version}` |
| `GET·PUT /api/v1/security/sso`, `GET …/versions` | `{code, plan{issuer, clientId, domains, required, trustSecondStep}, secret, active, version}` |
| `POST /public/sso/start` | `{space, returnTo, challenge}` → `{url}`. `returnTo` vuelve con `?code=` o `?error=denied\|provider\|not_company_email\|not_invited` |
| `POST /public/sso/token` | `{code, verifier}` → `{accessToken, expiresAt, refreshToken, sessionEndsAt}` |
| `POST /public/sso/refresh` · `…/logout` | `{refreshToken}` |

`returnTo` admite los orígenes de CORS, `org.stuvvion.cx://sso` y `http://127.0.0.1:<puerto>/…`.

## Bloqueos
Avisan de que alguien trabaja largo rato en algo e impiden que otra persona lo cambie. Caducan solos, tienen un número creciente (`fence`) y se toman todos o ninguno. No reemplazan a las versiones ni a las transacciones.

Tipos: `customer`, `bank_operation`, `reconciliation`, `contact_campaign`, `campaign`, `import_batch`, `member`, `setting`. Uno nuevo se agrega implementando `LockTarget` en el servicio dueño del dato y llamando a `Locks.requireFree` antes de cada cambio. Un proceso que debe correr en una sola réplica usa `Locks.exclusively`.

| Ruta | Cuerpo |
|---|---|
| `GET /api/v1/locks?kind&memberId&held&limit`, `/totals`, `/state?type&id`, `/{id}` | |
| `POST /api/v1/locks` | `{resources:[{type, id}], reason, minutes}` |
| `POST /api/v1/locks/{id}/renewal` · `/release` · `/forced-release` | `{fence, minutes}` · `{fence}` · `{reason}` |

## Alertas e incidentes
CX abre una alerta ante accesos denegados repetidos, bloqueos quitados a la fuerza y procesos que perdieron su bloqueo. Un incidente guarda su cronología y calcula los plazos de aviso de la LOPDP: 5 días laborables a la autoridad y 3 a las personas si hay riesgo. **CX no envía esos avisos**: registra cuándo se hicieron.

| Ruta | Cuerpo |
|---|---|
| `GET /api/v1/security/alerts?open`, `POST …/alerts/{id}/closing` | `{note}` |
| `GET·POST /api/v1/security/incidents`, `GET·PUT …/{id}` | `{plan, alertIds}` · `{plan, version}` |
| `POST …/incidents/{id}/containment` · `/closing` · `/entries` | `{text, version}` |
| `POST …/incidents/{id}/notices` | `{authorityAt, peopleAt, version}` |

## Derechos de las personas (LOPDP)
Permiso `privacy.manage`. El plazo de respuesta es de 15 días desde que se recibió. Pasos: registrar, comprobar la identidad, aprobar (solo eliminación, por otra persona si la hay) y cumplir con la respuesta, o rechazar con el motivo.

| Ruta | Cuerpo |
|---|---|
| `GET /api/v1/privacy-requests?open`, `GET …/{id}` | El detalle trae el inventario: qué hay, qué impide eliminar y qué se conserva |
| `POST /api/v1/privacy-requests` | `{kind: ACCESS\|PORTABILITY\|RECTIFICATION\|ERASURE\|OPPOSITION, subjectType: CUSTOMER\|LEAD\|CONTACT, subjectId, requester, replyTo, detail, receivedOn}` |
| `POST …/{id}/verification` · `/approval` | `{proof, version}` · `{version}` |
| `GET …/{id}/export` | JSON para descargar |
| `POST …/{id}/fulfilment` · `/rejection` · `/entries` | `{text, version}` |

- **Eliminar** quita lo que identifica a la persona y deja el hecho: la venta cuenta, sin decir de quién fue. No se puede con atenciones, tareas, casos o entregas abiertas.
- **Límites:** el archivo original que envió un banco tiene datos de muchas personas y se elimina entero al cumplir su plazo (`files`). Lo eliminado sigue en las copias de seguridad hasta que caducan. Los motivos escritos en ajustes y objeciones de facturación se conservan. La rectificación se hace en la ficha.
- **Oposición** retira los permisos comerciales de todos los canales; no cancela atenciones de servicio.
- Los plazos legales y lo que se conserva deben revisarlos con asesoría legal antes de producción.

### Una tabla nueva con datos de personas
Regístrala en su propia migración; `PrivacyIT` falla si apunta a una tabla registrada y no lo está.
```sql
INSERT INTO privacy_table (position, name, label, match, exports, erase) VALUES
(125, 'nota', 'Notas', 'customer_id = ANY($1)', 'text AS texto', 'text = erased(text)');
```
`$1` son las fichas, `$2` los leads y `$3` los contactos de canal. `erase` es `DELETE` o lo que va tras `SET`. `retention_table` hace lo mismo con los plazos. Si tiene un disparador que protege la historia, el que rechaza debe consultar `erasing(TG_RELID)`.

## Cifrado y cambio de clave
Cada espacio tiene su clave de archivos, guardada cifrada con la del servidor. Las grabaciones están sin cifrar mientras las escribe el nodo de voz y se cifran en el minuto siguiente al final de la llamada. Los datos de la base (nombres, mensajes, documentos) dependen del cifrado del disco del servidor.

Para cambiar la clave del servidor:
1. Pon la nueva en `CX_TELEPHONY_KEY` y la anterior en `CX_PREVIOUS_KEYS`, y reinicia todas las réplicas a la vez. Las sesiones abiertas con cuenta de empresa se renuevan solas.
2. Espera a que el registro diga `the previous key can be retired` (como mucho, un par de horas).
3. Vacía `CX_PREVIOUS_KEYS`. Conserva la anterior mientras existan copias de seguridad hechas con ella.

Un archivo guardado antes de tener clave se sigue leyendo, pero no se cifra solo; las grabaciones sí.

## Prueba de intrusión
Las pruebas automáticas no la reemplazan: la hace un tercero contra un ensayo, nunca contra producción. Alcance mínimo:
- [ ] Aislamiento: identificadores de otro espacio y de otra institución en todas las rutas.
- [ ] Permisos: cada rol contra cada ruta, y elevación por roles, invitaciones y portal bancario.
- [ ] Sesiones: segundo paso (fuerza bruta, repetición), inicio de sesión de la empresa (redirecciones, `state`, `nonce`, vínculo de cuentas), revocación.
- [ ] Entradas sin sesión: páginas públicas, chat web, avisos de canales, `/intake`, SFTP y correo.
- [ ] Archivos: ZIP anidados, tipos falsos, fórmulas en CSV exportados, límites de tamaño.
- [ ] Voz: SIP, WebSocket del nodo, claves de línea, llamadas fuera de ruta.
- [ ] Peticiones del servidor hacia dentro: dirección del proveedor de identidad y servidores de correo.
- [ ] Datos personales en registros, errores y auditoría.
