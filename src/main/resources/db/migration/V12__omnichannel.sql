-- Fase 6: Omnicanal. Canales, plantillas, conversaciones, mensajes, adjuntos y avisos.
-- Las colas, las habilidades, la presencia y las tipificaciones son las del Contact Center.

-- ---- Configuración ----
-- plan es el contenido completo de la versión vigente. Las columnas repetidas existen para que la base garantice las referencias.
CREATE TABLE channel_account (
    id                  uuid PRIMARY KEY,
    tenant_id           uuid NOT NULL REFERENCES tenant,
    institution_id      uuid,
    kind                text NOT NULL CHECK (kind IN ('WHATSAPP','SMS','EMAIL','WEB_CHAT','SOCIAL','VIDEO')),
    name                text NOT NULL,
    queue_id            uuid,
    escalation_queue_id uuid,
    plan                jsonb NOT NULL,
    active              boolean NOT NULL,
    secret              bytea,
    version             bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES contact_queue (tenant_id, id),
    FOREIGN KEY (tenant_id, escalation_queue_id) REFERENCES contact_queue (tenant_id, id),
    CHECK ((kind = 'VIDEO') = (queue_id IS NULL))
);
CREATE UNIQUE INDEX channel_account_name ON channel_account (tenant_id, lower(name));

CREATE TABLE message_template (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    plan      jsonb NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX message_template_name ON message_template (tenant_id, lower(name));

CREATE TABLE channel_config_version (
    tenant_id  uuid NOT NULL REFERENCES tenant,
    entity_id  uuid NOT NULL,
    version    bigint NOT NULL,
    kind       text NOT NULL CHECK (kind IN ('CHANNEL','TEMPLATE')),
    plan       jsonb NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, entity_id, version)
);

-- ---- Con quién se habla ----
-- Una dirección (teléfono, correo, identificador de la red o sesión del chat) en un canal. customer_id lo decide una persona, nunca el sistema.
-- token_hash = SHA-256 de la clave de la sesión del chat web.
CREATE TABLE channel_contact (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL,
    channel_id   uuid NOT NULL,
    address      text NOT NULL,
    display_name text,
    email        text,
    customer_id  uuid,
    opted_out_at timestamptz,
    token_hash   bytea,
    created_at   timestamptz NOT NULL,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, channel_id, address),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES channel_account (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id)
);

-- ---- Conversaciones ----
-- awaiting_since = desde cuándo espera respuesta la persona; due_at = cuándo vence esa respuesta. seen_seq = último mensaje que vio quien atiende.
CREATE TABLE conversation (
    id                  uuid PRIMARY KEY,
    tenant_id           uuid NOT NULL,
    institution_id      uuid,
    channel_id          uuid NOT NULL,
    contact_id          uuid NOT NULL,
    customer_id         uuid,
    queue_id            uuid NOT NULL,
    origin              text NOT NULL CHECK (origin IN ('INBOUND','OUTBOUND')),
    purpose             text NOT NULL CHECK (purpose IN ('MARKETING','SALES','SERVICE')),
    subject             text,
    status              text NOT NULL CHECK (status IN ('QUEUED','ASSIGNED','CLOSED')),
    priority            int NOT NULL CHECK (priority BETWEEN 1 AND 10),
    agent_id            uuid,
    created_at          timestamptz NOT NULL,
    assigned_at         timestamptz,
    first_due_at        timestamptz,
    first_reply_at      timestamptz,
    awaiting_since      timestamptz,
    due_at              timestamptz,
    escalated_at        timestamptz,
    last_message_at     timestamptz NOT NULL,
    last_inbound_at     timestamptz,
    seen_seq            bigint NOT NULL DEFAULT 0,
    closed_at           timestamptz,
    disposition_id      uuid,
    disposition_version bigint,
    result              text,
    notes               text,
    end_reason          text,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES channel_account (tenant_id, id),
    FOREIGN KEY (tenant_id, contact_id) REFERENCES channel_contact (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES contact_queue (tenant_id, id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, disposition_id) REFERENCES disposition (tenant_id, id),
    CHECK (status <> 'QUEUED' OR agent_id IS NULL),
    CHECK (status <> 'ASSIGNED' OR agent_id IS NOT NULL),
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    CHECK ((awaiting_since IS NULL) = (due_at IS NULL))
);
-- Con cada dirección hay una sola conversación abierta.
CREATE UNIQUE INDEX conversation_one_open ON conversation (tenant_id, contact_id) WHERE status <> 'CLOSED';
CREATE INDEX conversation_queue ON conversation (tenant_id, queue_id, priority DESC, created_at) WHERE status = 'QUEUED';
CREATE INDEX conversation_agent ON conversation (tenant_id, agent_id) WHERE status = 'ASSIGNED';
CREATE INDEX conversation_due ON conversation (tenant_id, due_at) WHERE status <> 'CLOSED' AND due_at IS NOT NULL;
CREATE INDEX conversation_list ON conversation (tenant_id, created_at DESC, id DESC);
CREATE INDEX conversation_customer ON conversation (tenant_id, customer_id) WHERE customer_id IS NOT NULL;
CREATE INDEX conversation_contact ON conversation (tenant_id, contact_id);

-- NOTE = nota interna, nunca sale. OUT sin author_id = mensaje automático.
CREATE TABLE conversation_message (
    seq              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    id               uuid NOT NULL,
    tenant_id        uuid NOT NULL,
    conversation_id  uuid NOT NULL,
    channel_id       uuid NOT NULL,
    direction        text NOT NULL CHECK (direction IN ('IN','OUT','NOTE')),
    author_id        uuid,
    body             text NOT NULL,
    template_id      uuid,
    template_version bigint,
    template_values  jsonb,
    external_id      text,
    status           text NOT NULL CHECK (status IN ('RECEIVED','INTERNAL','PENDING','SENDING','SENT','DELIVERED','READ','FAILED')),
    attempts         int NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz,
    error            text,
    created_at       timestamptz NOT NULL,
    sent_at          timestamptz,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES conversation (tenant_id, id),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES channel_account (tenant_id, id),
    FOREIGN KEY (tenant_id, author_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, template_id) REFERENCES message_template (tenant_id, id),
    CHECK ((direction = 'IN') = (status = 'RECEIVED')),
    CHECK ((direction = 'NOTE') = (status = 'INTERNAL')),
    CHECK ((status IN ('PENDING','SENDING')) = (next_attempt_at IS NOT NULL))
);
CREATE INDEX conversation_message_list ON conversation_message (tenant_id, conversation_id, seq);
CREATE INDEX conversation_message_pending ON conversation_message (tenant_id, next_attempt_at, seq) WHERE status IN ('PENDING','SENDING');
-- El proveedor puede entregar dos veces el mismo aviso.
CREATE UNIQUE INDEX conversation_message_received ON conversation_message (tenant_id, channel_id, external_id) WHERE direction = 'IN' AND external_id IS NOT NULL;
CREATE INDEX conversation_message_external ON conversation_message (tenant_id, channel_id, external_id) WHERE direction = 'OUT' AND external_id IS NOT NULL;

-- message_id vacío = subido y todavía sin enviar.
CREATE TABLE message_attachment (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL,
    conversation_id uuid NOT NULL,
    message_id      uuid,
    file            text NOT NULL,
    name            text NOT NULL,
    content_type    text NOT NULL,
    bytes           bigint NOT NULL,
    uploaded_by     uuid,
    created_at      timestamptz NOT NULL,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES conversation (tenant_id, id),
    FOREIGN KEY (tenant_id, message_id) REFERENCES conversation_message (tenant_id, id),
    FOREIGN KEY (tenant_id, uploaded_by) REFERENCES member (tenant_id, id)
);
CREATE INDEX message_attachment_message ON message_attachment (tenant_id, conversation_id, message_id);
CREATE INDEX message_attachment_unsent ON message_attachment (tenant_id, created_at) WHERE message_id IS NULL;

-- Quién la tuvo, por dónde pasó y por qué.
CREATE TABLE conversation_event (
    seq             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       uuid NOT NULL,
    conversation_id uuid NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('CREATED','ASSIGNED','TRANSFERRED','RETURNED','ESCALATED','IDENTIFIED','OPTED_OUT','CLOSED')),
    detail          text,
    by_email        text NOT NULL,
    at              timestamptz NOT NULL,
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES conversation (tenant_id, id)
);
CREATE INDEX conversation_event_list ON conversation_event (tenant_id, conversation_id, seq);

CREATE TABLE member_notice (
    seq             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       uuid NOT NULL,
    member_id       uuid NOT NULL,
    conversation_id uuid NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('ASSIGNED','ESCALATED','DELIVERY_FAILED')),
    text            text NOT NULL,
    created_at      timestamptz NOT NULL,
    read_at         timestamptz,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES conversation (tenant_id, id)
);
CREATE INDEX member_notice_unread ON member_notice (tenant_id, member_id, seq DESC) WHERE read_at IS NULL;

-- Una conversación cerrada es historia. De un mensaje solo cambia su entrega.
CREATE FUNCTION reject_closed_conversation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'conversation is append-only once closed';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER conversation_history BEFORE UPDATE OR DELETE ON conversation FOR EACH ROW EXECUTE FUNCTION reject_closed_conversation();

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['channel_config_version','conversation_event'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE OR TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()', t || '_append_only', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['channel_account','message_template','channel_config_version','channel_contact','conversation','conversation_message','message_attachment','conversation_event','member_notice'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- ---- Lo único que se consulta fuera de un espacio ----
-- Solo devuelven identificadores: de quién es un canal al que escriben desde fuera y qué espacios tienen trabajo pendiente.
-- Las políticas que las habilitan valen únicamente para el rol propietario, con el que la aplicación nunca se conecta.
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['channel_account','conversation','conversation_message','message_attachment'] LOOP
        EXECUTE format('CREATE POLICY channel_owner ON %I FOR SELECT TO CURRENT_USER USING (true)', t);
    END LOOP;
END $$;
CREATE FUNCTION channel_tenant(channel uuid) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM channel_account WHERE id = channel $$;
-- work: DELIVERY = mensajes por enviar; CARE = conversaciones abiertas o archivos sin enviar.
CREATE FUNCTION conversation_tenants(work text) RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$
    SELECT tenant_id FROM conversation_message WHERE work = 'DELIVERY' AND status IN ('PENDING','SENDING') AND next_attempt_at <= now()
    UNION SELECT tenant_id FROM conversation WHERE work = 'CARE' AND status <> 'CLOSED'
    UNION SELECT tenant_id FROM message_attachment WHERE work = 'CARE' AND message_id IS NULL
$$;
REVOKE ALL ON FUNCTION channel_tenant(uuid), conversation_tenants(text) FROM PUBLIC;
