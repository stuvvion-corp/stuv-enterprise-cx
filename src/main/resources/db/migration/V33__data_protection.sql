-- Protección de datos personales (LOPDP): solicitudes de las personas, exportación, eliminación y plazos de conservación.

-- ---- La única puerta para tocar la historia ----
-- La historia sigue sin poder reescribirse, salvo desde las dos funciones de abajo: eliminan lo personal y dejan el hecho.
-- app.erasing lo fija la propia función, y no basta con él: además hay que ser el propietario de la tabla, que la aplicación no es.
CREATE FUNCTION erasing(target oid) RETURNS boolean LANGUAGE sql STABLE AS
    $$ SELECT coalesce(current_setting('app.erasing', true), '') = 'on' AND current_user = (SELECT pg_get_userbyid(relowner)::text FROM pg_class WHERE oid = target) $$;

CREATE OR REPLACE FUNCTION reject_history_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'TRUNCATE' AND erasing(TG_RELID) THEN RETURN NULL; END IF;
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END $$;
CREATE OR REPLACE FUNCTION reject_closed_record() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF erasing(TG_RELID) THEN RETURN coalesce(NEW, OLD); END IF;
    IF TG_OP = 'DELETE' OR to_jsonb(OLD) ->> TG_ARGV[0] IS NOT NULL THEN
        RAISE EXCEPTION '% is append-only once closed', TG_TABLE_NAME;
    END IF;
    RETURN NEW;
END $$;
CREATE OR REPLACE FUNCTION reject_finished_interaction() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF erasing(TG_RELID) THEN RETURN coalesce(NEW, OLD); END IF;
    IF TG_OP = 'DELETE' OR OLD.status IN ('CLOSED','ABANDONED','CANCELLED') THEN
        RAISE EXCEPTION 'interaction is append-only once finished';
    END IF;
    RETURN NEW;
END $$;
CREATE OR REPLACE FUNCTION reject_closed_conversation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF erasing(TG_RELID) THEN RETURN coalesce(NEW, OLD); END IF;
    IF TG_OP = 'DELETE' OR OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'conversation is append-only once closed';
    END IF;
    RETURN NEW;
END $$;
CREATE OR REPLACE FUNCTION reject_ended_lock() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'HELD' AND NOT erasing(TG_RELID) THEN RAISE EXCEPTION 'el bloqueo ya terminó' USING ERRCODE = '55000'; END IF;
    RETURN NEW;
END $$;

-- ---- Solicitudes ----
CREATE TABLE privacy_request (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL REFERENCES tenant,
    number          int NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('ACCESS','PORTABILITY','RECTIFICATION','ERASURE','OPPOSITION')),
    subject_type    text NOT NULL CHECK (subject_type IN ('CUSTOMER','LEAD','CONTACT')),
    subject_id      uuid NOT NULL,
    institution_id  uuid,
    requester       text NOT NULL,
    reply_to        text NOT NULL,
    detail          text,
    received_on     date NOT NULL,
    due_on          date NOT NULL,
    status          text NOT NULL CHECK (status IN ('RECEIVED','VERIFIED','APPROVED','DONE','REJECTED')),
    identity_proof  text,
    verified_by     uuid,
    approved_by     uuid,
    response        text,
    result          jsonb,
    closed_at       timestamptz,
    opened_by       uuid NOT NULL,
    opened_at       timestamptz NOT NULL,
    version         bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, number),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, verified_by) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, approved_by) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, opened_by) REFERENCES member (tenant_id, id),
    CHECK ((status IN ('DONE','REJECTED')) = (closed_at IS NOT NULL)),
    CHECK ((closed_at IS NULL) = (response IS NULL)),
    CHECK (status NOT IN ('VERIFIED','APPROVED','DONE') OR (identity_proof IS NOT NULL AND verified_by IS NOT NULL)),
    CHECK (status <> 'APPROVED' OR approved_by IS NOT NULL)
);
CREATE INDEX privacy_request_open ON privacy_request (tenant_id, due_on) WHERE closed_at IS NULL;
CREATE TRIGGER privacy_request_history BEFORE UPDATE OR DELETE ON privacy_request FOR EACH ROW EXECUTE FUNCTION reject_closed_record('closed_at');
CREATE TABLE privacy_request_entry (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  uuid NOT NULL,
    request_id uuid NOT NULL,
    at         timestamptz NOT NULL,
    by         text NOT NULL,
    text       text NOT NULL,
    FOREIGN KEY (tenant_id, request_id) REFERENCES privacy_request (tenant_id, id)
);
CREATE INDEX privacy_request_entry_request ON privacy_request_entry (tenant_id, request_id, id);
CREATE TRIGGER privacy_request_entry_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON privacy_request_entry FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();

-- Archivos cuyo registro ya se eliminó y que el servidor debe borrar del disco.
CREATE TABLE erased_file (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  uuid NOT NULL REFERENCES tenant,
    store      text NOT NULL CHECK (store IN ('RECORDING','ATTACHMENT')),
    file       text NOT NULL
);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['privacy_request','privacy_request_entry','erased_file'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- ---- Dónde hay datos personales ----
-- Solo la llenan las migraciones: la aplicación no puede escribir aquí, porque su contenido se ejecuta con el rol propietario.
-- Toda tabla nueva que cuelgue de un cliente, un lead, una interacción o una conversación añade su fila; una prueba falla si falta.
--   match   qué filas son de la persona. $1 = sus fichas de cliente, $2 = sus leads, $3 = sus contactos de mensajería. El tenant se añade siempre.
--   busy    filas en curso que impiden eliminar todavía, con su motivo.
--   exports columnas que se entregan a la persona. NULL = no se entregan.
--   erase   DELETE, o lo que va tras SET. NULL = se conserva, y kept dice por qué (artículo 18 de la LOPDP).
--   store   si la fila tiene un archivo en disco (columna file), en qué almacén.
CREATE TABLE privacy_table (
    name        text PRIMARY KEY,
    position    int NOT NULL UNIQUE,
    label       text NOT NULL,
    match       text NOT NULL,
    busy        text,
    busy_reason text,
    exports     text,
    erase       text,
    kept        text,
    store       text CHECK (store IN ('RECORDING','ATTACHMENT')),
    CHECK ((busy IS NULL) = (busy_reason IS NULL)),
    CHECK (erase IS NOT NULL OR kept IS NOT NULL)
);
-- Lo que caduca con el tiempo, por clase. $1 = antes de cuándo. minimum: días que se conserva como mínimo.
CREATE TABLE retention_table (
    class     text NOT NULL,
    name      text NOT NULL,
    position  int NOT NULL,
    match     text NOT NULL,
    erase     text NOT NULL,
    minimum   int NOT NULL DEFAULT 30,
    store     text CHECK (store IN ('RECORDING','ATTACHMENT')),
    PRIMARY KEY (class, name)
);

-- NULL sigue siendo NULL: así se respetan las restricciones que dependen de ello.
CREATE FUNCTION erased(value text) RETURNS text LANGUAGE sql IMMUTABLE AS $$ SELECT CASE WHEN value IS NOT NULL THEN '(eliminado)' END $$;

-- Todo lo que trata de la persona, para encontrar su rastro en eventos, historiales y auditoría.
CREATE FUNCTION person_entities(customers uuid[], leads uuid[], contacts uuid[]) RETURNS SETOF uuid LANGUAGE sql STABLE AS $$
    WITH op AS (SELECT id FROM bank_operation WHERE tenant_id = current_tenant() AND customer_id = ANY(customers))
    SELECT unnest(customers || leads || contacts)
    UNION SELECT id FROM opportunity WHERE tenant_id = current_tenant() AND (customer_id = ANY(customers) OR lead_id = ANY(leads))
    UNION SELECT id FROM sale WHERE tenant_id = current_tenant() AND customer_id = ANY(customers)
    UNION SELECT id FROM sales_activity WHERE tenant_id = current_tenant() AND (customer_id = ANY(customers) OR lead_id = ANY(leads))
    UNION SELECT id FROM interaction WHERE tenant_id = current_tenant() AND customer_id = ANY(customers)
    UNION SELECT id FROM conversation WHERE tenant_id = current_tenant() AND (customer_id = ANY(customers) OR contact_id = ANY(contacts))
    UNION SELECT id FROM work_item WHERE tenant_id = current_tenant() AND customer_id = ANY(customers)
    UNION SELECT id FROM workflow_run WHERE tenant_id = current_tenant() AND customer_id = ANY(customers)
    UNION SELECT id FROM op
    UNION SELECT d.id FROM delivery d JOIN op ON op.id = d.operation_id WHERE d.tenant_id = current_tenant()
    UNION SELECT x.id FROM operation_exception x JOIN op ON op.id = x.operation_id WHERE x.tenant_id = current_tenant()
    UNION SELECT id FROM service_case WHERE tenant_id = current_tenant() AND customer_id = ANY(customers)
    UNION SELECT id FROM customer_match WHERE tenant_id = current_tenant() AND (customer_a = ANY(customers) OR customer_b = ANY(customers))
$$;

INSERT INTO privacy_table (position, name, label, match, busy, busy_reason, exports, erase, kept, store) VALUES
(10, 'customer', 'Ficha', 'id = ANY($1)', NULL, NULL, 'name AS nombre, document_type AS tipo_documento, document_number AS documento, created_at AS creado', $$name = 'Persona eliminada', document_type = NULL, document_number = NULL, version = version + 1$$, NULL, NULL),
(20, 'customer_contact', 'Datos de contacto', 'customer_id = ANY($1)', NULL, NULL, 'type AS tipo, value AS valor, label AS etiqueta, active AS vigente', 'DELETE', NULL, NULL),
(30, 'customer_product', 'Productos y cuentas', 'customer_id = ANY($1)', NULL, NULL, 'kind AS tipo, name AS nombre, reference AS referencia, opened_on AS desde, active AS vigente', 'reference = NULL', NULL, NULL),
(40, 'customer_relation', 'Relación con empresas', 'company_id = ANY($1) OR person_id = ANY($1)', NULL, NULL, 'title AS cargo', 'DELETE', NULL, NULL),
(50, 'consent_event', 'Consentimientos', 'customer_id = ANY($1)', NULL, NULL, 'channel AS canal, purpose AS finalidad, granted AS concedido, evidence AS evidencia, occurred_at AS fecha', 'evidence = erased(evidence)', NULL, NULL),
(60, 'customer_timeline', 'Historial', 'customer_id = ANY($1)', NULL, NULL, 'type AS tipo, text AS texto, occurred_at AS fecha', 'text = erased(text)', NULL, NULL),
(70, 'customer_match', 'Posibles duplicados', 'customer_a = ANY($1) OR customer_b = ANY($1)', NULL, NULL, NULL, 'note = erased(note)', NULL, NULL),
(80, 'lead', 'Leads', 'id = ANY($2)', NULL, NULL, 'name AS nombre, email AS correo, phone AS telefono, company AS empresa, interest AS interes, source AS origen, status AS estado, score AS puntaje, created_at AS creado',
    $$name = 'Persona eliminada', email = NULL, phone = '', company = NULL, interest = NULL, consent_channels = '{}', discard_reason = erased(discard_reason), version = version + 1$$, NULL, NULL),
(90, 'opportunity', 'Oportunidades', 'customer_id = ANY($1) OR lead_id = ANY($2)', NULL, NULL, 'name AS nombre, amount AS monto, status AS estado, created_at AS creada', 'name = erased(name), lost_reason = erased(lost_reason)', NULL, NULL),
(100, 'sale', 'Ventas', 'customer_id = ANY($1)', NULL, NULL, 'product AS producto, amount AS monto, external_reference AS referencia, status AS estado, sold_at AS fecha', 'cancel_reason = erased(cancel_reason)', 'El importe, el producto y la referencia se conservan sin identificar a la persona, por obligación contable y contractual.', NULL),
(110, 'sales_activity', 'Actividades', 'customer_id = ANY($1) OR lead_id = ANY($2)', NULL, NULL, 'type AS tipo, subject AS asunto, due_on AS para, outcome AS resultado, created_at AS creada', 'subject = erased(subject), outcome = erased(outcome)', NULL, NULL),
(120, 'growth_history', 'Historial comercial', 'entity_id IN (SELECT person_entities($1, $2, $3))', NULL, NULL, 'text AS texto, occurred_at AS fecha', 'text = erased(text)', NULL, NULL),
(200, 'telecom_recording', 'Grabaciones', 'deleted_at IS NULL AND call_id IN (SELECT id FROM telecom_call WHERE interaction_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1)))', NULL, NULL, 'started_at AS inicio, seconds AS segundos', 'deleted_at = now()', NULL, 'RECORDING'),
(210, 'telecom_call', 'Llamadas', 'interaction_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1))', $$status <> 'ENDED'$$, 'Tiene una llamada en curso.', 'direction AS sentido, phone AS telefono, created_at AS inicio, ended_at AS fin', 'phone = erased(phone)', NULL, NULL),
(220, 'quality_review', 'Evaluaciones de calidad', 'interaction_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1))', NULL, NULL, NULL, 'comment = erased(comment)', NULL, NULL),
(230, 'interaction', 'Atenciones', 'customer_id = ANY($1)', $$status IN ('WAITING','OFFERED','ACTIVE','WRAP_UP')$$, 'Tiene una atención sin cerrar.', 'direction AS sentido, phone AS telefono, created_at AS fecha, result AS resultado, answers AS respuestas, notes AS notas', 'phone = erased(phone), answers = NULL, notes = erased(notes)', NULL, NULL),
(240, 'campaign_contact', 'Campañas de contacto', 'customer_id = ANY($1)', NULL, NULL, 'status AS estado, attempts AS intentos, note AS nota', $$note = erased(note), status = 'EXCLUDED', callback = false, agent_id = NULL$$, NULL, NULL),
(300, 'message_attachment', 'Archivos de conversaciones', 'conversation_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3))', NULL, NULL, 'name AS nombre, content_type AS tipo, bytes, created_at AS fecha', 'DELETE', NULL, 'ATTACHMENT'),
(310, 'conversation_message', 'Mensajes', 'conversation_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3))', NULL, NULL, 'direction AS sentido, body AS texto, created_at AS fecha', 'body = erased(body), template_values = NULL, error = erased(error)', NULL, NULL),
(320, 'conversation_event', 'Historial de conversaciones', 'conversation_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3))', NULL, NULL, NULL, 'detail = erased(detail)', NULL, NULL),
(330, 'conversation', 'Conversaciones', 'customer_id = ANY($1) OR contact_id = ANY($3)', $$status <> 'CLOSED'$$, 'Tiene una conversación abierta.', 'subject AS asunto, created_at AS inicio, closed_at AS fin, result AS resultado', 'subject = erased(subject), notes = erased(notes)', NULL, NULL),
(340, 'channel_contact', 'Identidad en canales', 'id = ANY($3)', NULL, NULL, 'address AS direccion, display_name AS nombre, email AS correo, created_at AS desde', $$address = 'eliminado-' || id, display_name = NULL, email = NULL, token_hash = NULL, opted_out_at = coalesce(opted_out_at, now())$$, NULL, NULL),
(350, 'member_notice', 'Avisos internos', 'conversation_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3))', NULL, NULL, NULL, 'DELETE', NULL, NULL),
(400, 'work_item_entry', 'Historial de tareas', 'item_id IN (SELECT id FROM work_item WHERE customer_id = ANY($1))', NULL, NULL, NULL, 'text = erased(text)', NULL, NULL),
(410, 'work_item', 'Tareas', 'customer_id = ANY($1)', 'closed_at IS NULL', 'Tiene tareas sin cerrar.', 'title AS titulo, detail AS detalle, result AS resultado, created_at AS creada', 'title = erased(title), detail = erased(detail), result = erased(result)', NULL, NULL),
(420, 'workflow_approval', 'Aprobaciones', 'run_id IN (SELECT id FROM workflow_run WHERE customer_id = ANY($1))', NULL, NULL, NULL, 'title = erased(title), text = erased(text), note = erased(note)', NULL, NULL),
(430, 'workflow_run_entry', 'Historial de flujos', 'run_id IN (SELECT id FROM workflow_run WHERE customer_id = ANY($1))', NULL, NULL, NULL, 'text = erased(text)', NULL, NULL),
(440, 'workflow_run', 'Flujos', 'customer_id = ANY($1)', 'ended_at IS NULL', 'Tiene flujos en ejecución.', NULL, $$facts = '{}', error = erased(error)$$, NULL, NULL),
(500, 'operation_event', 'Historial de operaciones', 'operation_id IN (SELECT id FROM bank_operation WHERE customer_id = ANY($1))', NULL, NULL, 'bank_text AS estado_del_banco, happened_on AS fecha, text AS texto', 'text = erased(text)', NULL, NULL),
(510, 'operation_exception', 'Excepciones', 'operation_id IN (SELECT id FROM bank_operation WHERE customer_id = ANY($1))', 'closed_at IS NULL', 'Tiene excepciones sin resolver en una operación.', NULL, $$detail = erased(detail), proposal = '{}', note = erased(note)$$, NULL, NULL),
(520, 'delivery', 'Entregas', 'operation_id IN (SELECT id FROM bank_operation WHERE customer_id = ANY($1))', 'closed_at IS NULL', 'Tiene una entrega pendiente.', 'planned_on AS dia, plan AS plan, status AS estado, result AS resultado', $$plan = plan - 'phone' - 'notes' || '{"address":"(eliminado)","recipient":"(eliminado)"}', result = erased(result)$$, NULL, NULL),
(530, 'service_case_entry', 'Historial de casos', 'case_id IN (SELECT id FROM service_case WHERE customer_id = ANY($1))', NULL, NULL, 'text AS texto, at AS fecha', 'text = erased(text)', NULL, NULL),
(540, 'service_case', 'Casos', 'customer_id = ANY($1)', 'closed_at IS NULL', 'Tiene casos sin resolver.', 'number AS numero, kind AS tipo, title AS titulo, detail AS detalle, opened_at AS abierto, resolution AS resolucion', 'title = erased(title), detail = erased(detail), resolution = erased(resolution)', NULL, NULL),
(550, 'bank_operation', 'Operaciones bancarias', 'customer_id = ANY($1)', NULL, NULL, 'reference AS referencia, product AS producto, amount AS monto, bank_text AS estado_del_banco, bank_on AS fecha_estado, data AS datos', $$data = '{}'$$, 'La referencia, el producto, el monto y las fechas se conservan sin identificar a la persona: respaldan lo facturado a la institución.', NULL),
(600, 'import_row_change', 'Correcciones de archivos', '(batch_id, number) IN (SELECT batch_id, number FROM import_row WHERE customer_id = ANY($1))', NULL, NULL, NULL, $$before = '{}', after = '{}'$$, NULL, NULL),
(610, 'import_row', 'Registros recibidos en archivos', 'customer_id = ANY($1)', NULL, NULL, 'data AS datos', $$raw = '{}', fixes = '{}', data = '{}', key = NULL, issues = '[]'$$, 'El archivo original tiene datos de muchas personas: se elimina entero al cumplir su plazo de conservación.', NULL),
(700, 'outbox_event', 'Eventos internos', 'entity_id IN (SELECT person_entities($1, $2, $3))', $$status = 'PENDING'$$, 'Hay avisos internos por entregar. Vuelve a intentarlo en un minuto.', NULL, $$payload = '{}'$$, NULL, NULL),
(710, 'audit_event', 'Auditoría', 'entity_id IN (SELECT person_entities($1, $2, $3)::text)', NULL, NULL, NULL, 'before = NULL, after = NULL', 'Queda quién hizo qué y cuándo, sin los datos de la persona.', NULL),
(715, 'lock_event', 'Historial de bloqueos', 'lock_id IN (SELECT id FROM resource_lock WHERE resource_id IN (SELECT person_entities($1, $2, $3)::text))', NULL, NULL, NULL, 'detail = erased(detail)', NULL, NULL),
(720, 'resource_lock', 'Bloqueos', 'resource_id IN (SELECT person_entities($1, $2, $3)::text)', NULL, NULL, NULL, 'label = erased(label), reason = erased(reason)', NULL, NULL);

INSERT INTO retention_table (class, position, name, match, erase, minimum, store) VALUES
('files', 10, 'import_file_chunk', 'file_id IN (SELECT f.id FROM import_file f WHERE f.received_at < $1 AND NOT EXISTS (SELECT 1 FROM import_batch b WHERE b.tenant_id = f.tenant_id AND b.file_id = f.id AND b.finished_at IS NULL))', 'DELETE', 30, NULL),
('files', 20, 'import_row_change', $$before <> '{}' AND batch_id IN (SELECT id FROM import_batch WHERE finished_at < $1)$$, $$before = '{}', after = '{}'$$, 30, NULL),
('files', 30, 'import_row', $$raw::text <> '{}' AND batch_id IN (SELECT id FROM import_batch WHERE finished_at < $1)$$, $$raw = '{}', fixes = '{}', data = '{}', issues = '[]'$$, 30, NULL),
('conversations', 10, 'message_attachment', 'conversation_id IN (SELECT id FROM conversation WHERE closed_at < $1)', 'DELETE', 30, 'ATTACHMENT'),
('conversations', 20, 'conversation_message', $$body <> '(eliminado)' AND conversation_id IN (SELECT id FROM conversation WHERE closed_at < $1)$$, 'body = erased(body), template_values = NULL, error = erased(error)', 30, NULL),
('conversations', 30, 'conversation', $$closed_at < $1 AND (coalesce(subject, '(eliminado)') <> '(eliminado)' OR coalesce(notes, '(eliminado)') <> '(eliminado)')$$, 'subject = erased(subject), notes = erased(notes)', 30, NULL),
('calls', 10, 'telecom_call', $$ended_at < $1 AND phone <> '(eliminado)'$$, 'phone = erased(phone)', 30, NULL),
('calls', 20, 'interaction', $$created_at < $1 AND status IN ('CLOSED','ABANDONED','CANCELLED') AND (coalesce(phone, '(eliminado)') <> '(eliminado)' OR answers IS NOT NULL OR coalesce(notes, '(eliminado)') <> '(eliminado)')$$, 'phone = erased(phone), answers = NULL, notes = erased(notes)', 30, NULL),
('leads', 10, 'growth_history', $$text <> '(eliminado)' AND entity_id IN (SELECT id FROM lead WHERE status = 'DISCARDED' AND created_at < $1)$$, 'text = erased(text)', 30, NULL),
('leads', 20, 'sales_activity', $$subject <> '(eliminado)' AND lead_id IN (SELECT id FROM lead WHERE status = 'DISCARDED' AND created_at < $1)$$, 'subject = erased(subject), outcome = erased(outcome)', 30, NULL),
('leads', 24, 'outbox_event', $$payload <> '{}' AND status = 'PUBLISHED' AND entity_id IN (SELECT id FROM lead WHERE status = 'DISCARDED' AND created_at < $1)$$, $$payload = '{}'$$, 30, NULL),
('leads', 26, 'audit_event', $$(before IS NOT NULL OR after IS NOT NULL) AND entity_id IN (SELECT id::text FROM lead WHERE status = 'DISCARDED' AND created_at < $1)$$, 'before = NULL, after = NULL', 30, NULL),
('leads', 30, 'lead', $$status = 'DISCARDED' AND created_at < $1 AND name <> 'Persona eliminada'$$, $$name = 'Persona eliminada', email = NULL, phone = '', company = NULL, interest = NULL, consent_channels = '{}', discard_reason = erased(discard_reason), version = version + 1$$, 30, NULL),
('workflows', 10, 'workflow_run_entry', $$text <> '(eliminado)' AND run_id IN (SELECT id FROM workflow_run WHERE ended_at < $1)$$, 'text = erased(text)', 30, NULL),
('workflows', 20, 'workflow_run', $$ended_at < $1 AND facts <> '{}'$$, $$facts = '{}', error = erased(error)$$, 30, NULL),
('events', 10, 'outbox_event', $$occurred_at < $1 AND status = 'PUBLISHED' AND payload <> '{}'$$, $$payload = '{}'$$, 30, NULL),
('audit', 10, 'audit_event', 'occurred_at < $1', 'DELETE', 365, NULL);

-- A quién se refiere una solicitud: todas las fichas que se unieron en una, sus leads y sus contactos.
CREATE FUNCTION privacy_subject(wanted text, who uuid, OUT customers uuid[], OUT leads uuid[], OUT contacts uuid[]) LANGUAGE sql STABLE AS $$
    WITH RECURSIVE root AS (
        SELECT c.id, c.merged_into FROM customer c WHERE c.tenant_id = current_tenant() AND wanted = 'CUSTOMER' AND c.id = who
        UNION SELECT c.id, c.merged_into FROM customer c JOIN root r ON c.id = r.merged_into WHERE c.tenant_id = current_tenant()
    ), family AS (
        SELECT id FROM root WHERE merged_into IS NULL
        UNION SELECT c.id FROM customer c JOIN family f ON c.merged_into = f.id WHERE c.tenant_id = current_tenant()
    )
    SELECT ARRAY(SELECT id FROM family),
           ARRAY(SELECT l.id FROM lead l WHERE l.tenant_id = current_tenant() AND ((wanted = 'LEAD' AND l.id = who) OR l.customer_id IN (SELECT id FROM family))),
           ARRAY(SELECT k.id FROM channel_contact k WHERE k.tenant_id = current_tenant() AND ((wanted = 'CONTACT' AND k.id = who) OR k.customer_id IN (SELECT id FROM family)))
$$;

-- Qué hay de la persona. Corre con los permisos de quien llama.
CREATE FUNCTION privacy_inventory(kind text, subject uuid) RETURNS TABLE (name text, label text, total bigint, waiting bigint, busy_reason text, treatment text, kept text) LANGUAGE plpgsql STABLE AS $$
DECLARE s record; t privacy_table;
BEGIN
    SELECT * INTO s FROM privacy_subject(kind, subject);
    FOR t IN SELECT * FROM privacy_table p ORDER BY p.position LOOP
        EXECUTE format('SELECT count(*), count(*) FILTER (WHERE %s) FROM %I WHERE tenant_id = current_tenant() AND (%s)', coalesce(t.busy, 'false'), t.name, t.match) INTO total, waiting USING s.customers, s.leads, s.contacts;
        CONTINUE WHEN total = 0;
        name := t.name; label := t.label; busy_reason := t.busy_reason; kept := t.kept;
        treatment := CASE WHEN t.erase = 'DELETE' THEN 'DELETE' WHEN t.erase IS NOT NULL THEN 'ANONYMIZE' ELSE 'KEEP' END;
        RETURN NEXT;
    END LOOP;
END $$;

CREATE FUNCTION privacy_export(kind text, subject uuid) RETURNS TABLE (label text, data jsonb) LANGUAGE plpgsql STABLE AS $$
DECLARE s record; t privacy_table;
BEGIN
    SELECT * INTO s FROM privacy_subject(kind, subject);
    FOR t IN SELECT * FROM privacy_table p WHERE p.exports IS NOT NULL ORDER BY p.position LOOP
        EXECUTE format('SELECT jsonb_agg(to_jsonb(x)) FROM (SELECT %s FROM %I WHERE tenant_id = current_tenant() AND (%s)) x', t.exports, t.name, t.match) INTO data USING s.customers, s.leads, s.contacts;
        CONTINUE WHEN data IS NULL;
        label := t.label;
        RETURN NEXT;
    END LOOP;
END $$;

-- Elimina a la persona de una solicitud de eliminación ya aprobada. No recibe a quién: lo lee de la solicitud.
CREATE FUNCTION erase_person(request uuid) RETURNS TABLE (label text, affected bigint) LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE s record; r privacy_request; t privacy_table; waiting bigint;
BEGIN
    PERFORM set_config('app.erasing', 'on', true);
    SELECT * INTO r FROM privacy_request p WHERE p.tenant_id = current_tenant() AND p.id = request FOR UPDATE;
    IF r.id IS NULL OR r.kind <> 'ERASURE' OR r.status <> 'APPROVED' THEN RAISE EXCEPTION 'la solicitud no está aprobada'; END IF;
    SELECT * INTO s FROM privacy_subject(r.subject_type, r.subject_id);
    PERFORM 1 FROM customer c WHERE c.tenant_id = current_tenant() AND c.id = ANY(s.customers) ORDER BY c.id FOR UPDATE;
    FOR t IN SELECT * FROM privacy_table p WHERE p.busy IS NOT NULL LOOP
        EXECUTE format('SELECT count(*) FROM %I WHERE tenant_id = current_tenant() AND (%s) AND (%s)', t.name, t.match, t.busy) INTO waiting USING s.customers, s.leads, s.contacts;
        IF waiting > 0 THEN RAISE EXCEPTION '%', t.busy_reason; END IF;
    END LOOP;
    -- Primero lo que cuelga de algo y al final la ficha.
    FOR t IN SELECT * FROM privacy_table p WHERE p.erase IS NOT NULL ORDER BY p.position DESC LOOP
        IF t.store IS NOT NULL THEN
            EXECUTE format('INSERT INTO erased_file (tenant_id, store, file) SELECT current_tenant(), %L, file FROM %I WHERE tenant_id = current_tenant() AND (%s)', t.store, t.name, t.match) USING s.customers, s.leads, s.contacts;
        END IF;
        EXECUTE format(CASE WHEN t.erase = 'DELETE' THEN 'DELETE FROM %1$I' ELSE 'UPDATE %1$I SET %3$s' END || ' WHERE tenant_id = current_tenant() AND (%2$s)', t.name, t.match, t.erase) USING s.customers, s.leads, s.contacts;
        GET DIAGNOSTICS affected = ROW_COUNT;
        CONTINUE WHEN affected = 0;
        label := t.label;
        RETURN NEXT;
    END LOOP;
    PERFORM set_config('app.erasing', '', true);
END $$;

-- Aplica el plazo que el espacio configuró para una clase, hasta [batch] filas por tabla. Lee el plazo por sí misma: quien llama no puede pedir otro.
CREATE FUNCTION purge_expired(wanted text, batch int) RETURNS bigint LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE t retention_table; days int; done bigint; total bigint := 0; cutoff timestamptz;
BEGIN
    SELECT split_part(item, '=', 2)::int INTO days
    FROM (SELECT value FROM setting_version WHERE tenant_id = current_tenant() AND key = 'privacy.retentionDays' ORDER BY version DESC LIMIT 1) v, jsonb_array_elements_text(v.value) item
    WHERE split_part(item, '=', 1) = wanted;
    IF days IS NULL THEN RETURN 0; END IF;
    PERFORM set_config('app.erasing', 'on', true);
    FOR t IN SELECT * FROM retention_table q WHERE q.class = wanted ORDER BY q.position LOOP
        cutoff := now() - make_interval(days => greatest(days, t.minimum));
        IF t.store IS NOT NULL THEN
            EXECUTE format(
                'WITH gone AS (DELETE FROM %1$I WHERE ctid = ANY(ARRAY(SELECT ctid FROM %1$I WHERE tenant_id = current_tenant() AND (%2$s) LIMIT $2)) RETURNING file) INSERT INTO erased_file (tenant_id, store, file) SELECT current_tenant(), %3$L, file FROM gone',
                t.name, t.match, t.store) USING cutoff, batch;
        ELSE
            EXECUTE format(CASE WHEN t.erase = 'DELETE' THEN 'DELETE FROM %1$I' ELSE 'UPDATE %1$I SET %3$s' END || ' WHERE ctid = ANY(ARRAY(SELECT ctid FROM %1$I WHERE tenant_id = current_tenant() AND (%2$s) LIMIT $2))', t.name, t.match, t.erase) USING cutoff, batch;
        END IF;
        GET DIAGNOSTICS done = ROW_COUNT;
        total := total + done;
    END LOOP;
    PERFORM set_config('app.erasing', '', true);
    RETURN total;
END $$;
REVOKE ALL ON FUNCTION erase_person(uuid), purge_expired(text, int) FROM PUBLIC;

-- La tarea periódica recorre todos los espacios: solo sabe cuáles tienen algo que hacer.
CREATE POLICY erased_file_owner ON erased_file FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY setting_owner ON setting_version FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_retention() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM setting_version WHERE key = 'privacy.retentionDays' UNION SELECT DISTINCT tenant_id FROM erased_file $$;
REVOKE ALL ON FUNCTION tenants_with_retention() FROM PUBLIC;
