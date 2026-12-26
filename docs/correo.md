# Correo propio de cada cliente

Sin configurar nada, las invitaciones y los avisos al equipo salen por el correo común de STUVVION (`CX_MAIL_*`, hoy Resend). Cada cliente puede conectar el suyo en la sección **Correo**, con el permiso `channels.manage`.

| Clase | Para quién | Cómo entra | Cómo envía y recibe |
|---|---|---|---|
| `MICROSOFT` | Empresas con Microsoft 365 | Con su cuenta, en la página de Microsoft | Microsoft Graph |
| `OUTLOOK` | outlook.com, hotmail.com, live.com | Con su cuenta, en la página de Microsoft | SMTP e IMAP con OAuth |
| `SMTP` | Gmail, Google Workspace y cualquier otro | Usuario y contraseña | SMTP e IMAP |

**Estado:** probado contra servidores simulados. Falta probarlo con una cuenta real de cada clase.

## Qué sale por cada sitio
- **Invitaciones y avisos al equipo:** por la cuenta **principal** del espacio. Si no hay, por el correo común.
- **Conversaciones y envíos a clientes:** nunca por el correo común, siempre por el canal que cree el cliente. Con el adaptador `connected-mail`, el canal usa una cuenta conectada y solo guarda su dirección.
- **Si la cuenta principal falla, no se usa el correo común en su lugar.** El envío se reintenta como cualquier evento, la sección Correo dice qué pasa y se avisa una vez a quienes pueden arreglarlo. Así ningún cliente gasta la cuota común sin saberlo.
- Una cuenta es de todo el espacio o de una institución, y no se cambia después. La de una institución solo la usan sus canales.

## Activar Microsoft
Se registra **una** aplicación de STUVVION y sirve a todos los clientes. En una instalación propia se registra otra, porque la dirección de retorno es distinta. Sin esto, las cuentas con contraseña funcionan igual.

1. En [Microsoft Entra](https://entra.microsoft.com) → Registros de aplicaciones → Nuevo registro. Tipo de cuentas: **cualquier directorio y cuentas personales de Microsoft**.
2. URI de redirección, de tipo **Web**: `CX_PUBLIC_URL` seguido de `/public/mail/callback`.
3. Permisos **delegados**. Microsoft Graph: `Mail.Send`, `Mail.Read`, `User.Read`, `openid`, `email`, `profile` y `offline_access`. Para las cuentas personales se piden además al entrar `SMTP.Send` e `IMAP.AccessAsUser.All` de Outlook.
4. Certificados y secretos → Nuevo secreto. Anota cuándo caduca: el máximo es de 24 meses, y al caducar dejan de funcionar todas las cuentas de Microsoft hasta poner otro.
5. Pon `CX_MICROSOFT_CLIENT_ID` y `CX_MICROSOFT_CLIENT_SECRET` en el servidor y reinicia. Hacen falta también `CX_PUBLIC_URL` y `CX_TELEPHONY_KEY`.
6. Verifica el editor de la aplicación. Sin eso, muchas empresas exigen que su administrador la apruebe antes de que alguien pueda entrar.

## Cómo se conecta con Microsoft
La persona entra en la página de Microsoft y esta la devuelve a CX, que le muestra un código de 6 cifras. La conexión se completa al escribirlo en la sección Correo.
El código evita que alguien envíe a otra persona su enlace para quedarse con su buzón: solo lo ve quien entró y solo sirve a quien empezó. Vale 15 minutos y 5 intentos.

## Límites y mantenimiento
- **Contraseñas:** Gmail, Yahoo e iCloud piden una contraseña de aplicación. Microsoft retira la entrada con contraseña por SMTP a partir de enero de 2027, así que, con la aplicación de Microsoft activada, CX no deja conectar así sus correos.
- **Tamaño:** por Graph, un mensaje con sus adjuntos no puede pasar de unos 2 MB.
- **Cantidad:** cada proveedor pone su tope diario. Para envíos grandes conviene un servicio de envío, que también se conecta por SMTP.
- **Permiso de Microsoft:** caduca a los 90 días sin uso. CX lo renueva solo; si la persona cambia su contraseña o la empresa retira el permiso, la sección Correo pide volver a entrar.
- **Claves:** se guardan cifradas con `CX_TELEPHONY_KEY`, entran en el cambio de clave (`seguridad.md`) y la API no las devuelve.

## API
Todas exigen `channels.manage`.

| Ruta | Cuerpo |
|---|---|
| `GET /api/v1/mail` | Qué admite el servidor y las cuentas que puede ver quien pregunta |
| `POST /api/v1/mail/accounts` | `{plan: {address, name, username, smtp: {host, port}, imap}, password, institutionId, main}`. Comprueba la clave antes de guardar |
| `PUT …/accounts/{id}` | `{plan, password, main, version}`. Sin `password` conserva la guardada, salvo que cambie el servidor o el usuario |
| `PUT …/accounts/{id}/name` | `{name, main, version}` |
| `POST …/accounts/{id}/test` | Escribe a quien lo pide: `{to, problem}` |
| `DELETE …/accounts/{id}` | |
| `POST …/microsoft` | `{kind, reads, institutionId, main, accountId}` → `{id, url}` |
| `POST …/microsoft/{id}/completion` | `{code}` |

Puertos admitidos: 465, 587 y 2525 para enviar, y 993 para recibir.
