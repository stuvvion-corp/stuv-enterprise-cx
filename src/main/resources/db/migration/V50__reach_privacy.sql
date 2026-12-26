-- Lo que las migraciones V40 a V49 guardan de las personas, en el registro de protección de datos (V33) y en el de plazos.

-- El mensaje del buzón se cifra igual que una grabación.
ALTER TABLE telecom_voicemail ADD COLUMN sealed_at timestamptz;
CREATE INDEX telecom_voicemail_unsealed ON telecom_voicemail (tenant_id, created_at) WHERE sealed_at IS NULL AND deleted_at IS NULL;

-- Un caso cerrado sigue sin poder cambiarse, salvo para eliminar a la persona.
CREATE OR REPLACE FUNCTION protect_closed_case() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF erasing(TG_RELID) THEN RETURN coalesce(NEW, OLD); END IF;
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'service_case cannot be deleted'; END IF;
    IF OLD.closed_at IS NOT NULL AND NOT (NEW.closed_at IS NULL AND NEW.reopened = OLD.reopened + 1
        AND to_jsonb(NEW) - ARRAY['closed_at','closed_by','resolution','reopened','work_item_id'] = to_jsonb(OLD) - ARRAY['closed_at','closed_by','resolution','reopened','work_item_id']) THEN
        RAISE EXCEPTION 'service_case is append-only once closed';
    END IF;
    RETURN NEW;
END $$;

-- Teléfonos y correos de la persona, para lo que solo se sabe que es suyo por la dirección. Quien la use va antes que las tablas que lee: con posición mayor.
CREATE FUNCTION person_addresses(customers uuid[], leads uuid[], contacts uuid[]) RETURNS SETOF text LANGUAGE sql STABLE AS $$
    SELECT value FROM customer_contact WHERE tenant_id = current_tenant() AND customer_id = ANY(customers)
    UNION SELECT unnest(ARRAY[email, nullif(phone, '')]) FROM lead WHERE tenant_id = current_tenant() AND id = ANY(leads)
    UNION SELECT unnest(ARRAY[address, '+' || address, email]) FROM channel_contact WHERE tenant_id = current_tenant() AND id = ANY(contacts)
$$;

INSERT INTO privacy_table (position, name, label, match, busy, busy_reason, exports, erase, kept, store) VALUES
(342, 'telecom_voicemail', 'Mensajes en el buzón de voz', $$phone IN (SELECT person_addresses($1, $2, $3)) OR call_id IN (SELECT id FROM telecom_call WHERE interaction_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1)))$$,
    $$seconds IS NULL AND created_at > now() - interval '1 hour'$$, 'Está dejando un mensaje en el buzón de voz.', 'phone AS telefono, created_at AS fecha, seconds AS segundos, note AS nota',
    'phone = erased(phone), note = erased(note), deleted_at = coalesce(deleted_at, now())', NULL, 'RECORDING'),
(344, 'outbound_message', 'Mensajes enviados', 'customer_id = ANY($1) OR address IN (SELECT person_addresses($1, $2, $3))', $$status = 'SENDING'$$, 'Se le está enviando un mensaje. Vuelve a intentarlo en unos minutos.',
    'address AS direccion, subject AS asunto, body AS texto, status AS estado, created_at AS fecha',
    $$address = erased(address), name = erased(name), subject = erased(subject), body = erased(body), html = NULL, template_values = NULL, reason = erased(reason), status = CASE WHEN status = 'PENDING' THEN 'SKIPPED' ELSE status END, next_attempt_at = NULL$$, NULL, NULL),
(346, 'address_block', 'Direcciones a las que no se escribe', 'address IN (SELECT person_addresses($1, $2, $3))', NULL, NULL, 'channel AS canal, address AS direccion, at AS desde', NULL,
    'Se conserva solo la dirección, para no volver a escribirle.', NULL),
(405, 'work_review', 'Evaluaciones de tareas', 'item_id IN (SELECT id FROM work_item WHERE customer_id = ANY($1))', NULL, NULL, NULL, 'comment = erased(comment)', NULL, NULL),
(560, 'document', 'Documentos', 'customer_id = ANY($1)', NULL, NULL, 'name AS nombre, note AS nota, content_type AS tipo, bytes, uploaded_at AS fecha', 'DELETE', NULL, 'ATTACHMENT'),
(704, 'person_notice', 'Avisos al equipo', 'subject_id IN (SELECT person_entities($1, $2, $3))', NULL, NULL, NULL, 'DELETE', NULL, NULL),
(706, 'integration_delivery', 'Avisos a otros sistemas', $$(body::jsonb ->> 'entityId') IN (SELECT person_entities($1, $2, $3)::text)$$, NULL, NULL, NULL,
    $$body = '{}', error = erased(error), status = CASE WHEN status = 'PENDING' THEN 'FAILED' ELSE status END, next_attempt_at = NULL, finished_at = coalesce(finished_at, now())$$, NULL, NULL);

-- Columnas nuevas de tablas que ya estaban.
UPDATE privacy_table SET erase = erase || ', close_reason = erased(close_reason)' WHERE name = 'interaction';
UPDATE privacy_table SET erase = erase || ', close_reason = erased(close_reason), answers = NULL', exports = exports || ', answers AS respuestas' WHERE name = 'conversation';
UPDATE privacy_table SET erase = erase || ', alias = NULL' WHERE name = 'channel_contact';
-- Quien llamó y colgó en el menú o dejó un mensaje no tiene atención: su llamada se reconoce por el teléfono.
UPDATE privacy_table SET match = match || $$ OR (interaction_id IS NULL AND phone IN (SELECT person_addresses($1, $2, '{}')))$$ WHERE name = 'telecom_call';
-- La auditoría y los avisos de estos registros hablan de la persona.
UPDATE privacy_table SET match = match || $$ OR (entity_type = 'document' AND entity_id IN (SELECT id::text FROM document WHERE customer_id = ANY($1)))
    OR (entity_type = 'voicemail' AND entity_id IN (SELECT id::text FROM telecom_voicemail WHERE phone IN (SELECT person_addresses($1, $2, $3))))$$ WHERE name = 'audit_event';

UPDATE retention_table SET match = $$closed_at < $1 AND (coalesce(subject, '(eliminado)') <> '(eliminado)' OR coalesce(notes, '(eliminado)') <> '(eliminado)' OR coalesce(close_reason, '(eliminado)') <> '(eliminado)' OR answers IS NOT NULL)$$,
    erase = erase || ', close_reason = erased(close_reason), answers = NULL' WHERE class = 'conversations' AND name = 'conversation';
UPDATE retention_table SET match = $$created_at < $1 AND status IN ('CLOSED','ABANDONED','CANCELLED') AND (coalesce(phone, '(eliminado)') <> '(eliminado)' OR answers IS NOT NULL OR coalesce(notes, '(eliminado)') <> '(eliminado)' OR coalesce(close_reason, '(eliminado)') <> '(eliminado)')$$,
    erase = erase || ', close_reason = erased(close_reason)' WHERE class = 'calls' AND name = 'interaction';
INSERT INTO retention_table (class, position, name, match, erase, minimum, store) VALUES
('conversations', 40, 'outbound_message', $$created_at < $1 AND status NOT IN ('PENDING','SENDING') AND address <> '(eliminado)'$$,
    'address = erased(address), name = erased(name), subject = erased(subject), body = erased(body), html = NULL, template_values = NULL, reason = erased(reason)', 30, NULL),
-- El audio se va antes, con el plazo de las grabaciones.
('calls', 15, 'telecom_voicemail', $$created_at < $1 AND deleted_at IS NOT NULL AND phone <> '(eliminado)'$$, 'phone = erased(phone), note = erased(note)', 30, NULL),
('events', 20, 'integration_delivery', $$finished_at < $1 AND body <> '{}'$$, $$body = '{}', error = erased(error)$$, 30, NULL);
