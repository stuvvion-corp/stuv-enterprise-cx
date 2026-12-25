-- Envíos masivos, mensajes individuales y avisos automáticos a clientes.

-- ---- Envíos masivos ----
-- plan: a quién, por dónde y qué. cursor = último cliente revisado al preparar la lista.
CREATE TABLE broadcast (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    channel_id     uuid NOT NULL,
    campaign_id    uuid,
    plan           jsonb NOT NULL,
    status         text NOT NULL CHECK (status IN ('DRAFT','SCHEDULED','PREPARING','SENDING','PAUSED','DONE','CANCELLED')),
    scheduled_at   timestamptz,
    cursor         uuid,
    excluded       bigint NOT NULL DEFAULT 0,
    edited_by      uuid NOT NULL,
    edited_email   text NOT NULL,
    launched_by    text,
    created_at     timestamptz NOT NULL,
    started_at     timestamptz,
    finished_at    timestamptz,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES channel_account (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES campaign (tenant_id, id),
    FOREIGN KEY (tenant_id, edited_by) REFERENCES member (tenant_id, id),
    CHECK (status <> 'SCHEDULED' OR scheduled_at IS NOT NULL),
    CHECK (status = 'DRAFT' OR launched_by IS NOT NULL)
);
CREATE INDEX broadcast_working ON broadcast (tenant_id) WHERE status IN ('SCHEDULED','PREPARING','SENDING');

-- ---- Mensajes ----
-- El texto de un envío masivo está en su plan; aquí, el de los individuales.
-- key: lo que evita enviar dos veces lo mismo (un aviso por evento, una regla por lead).
CREATE TABLE outbound_message (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL REFERENCES tenant,
    seq             bigint GENERATED ALWAYS AS IDENTITY,
    broadcast_id    uuid,
    institution_id  uuid,
    channel_id      uuid NOT NULL,
    customer_id     uuid,
    address         text NOT NULL,
    name            text,
    purpose         text NOT NULL CHECK (purpose IN ('MARKETING','SALES','SERVICE')),
    source          text NOT NULL,
    key             text,
    subject         text,
    body            text,
    html            text,
    template_id     uuid,
    template_values jsonb,
    status          text NOT NULL CHECK (status IN ('PENDING','SENDING','SENT','DELIVERED','READ','FAILED','SKIPPED')),
    reason          text,
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz,
    external_id     text,
    created_at      timestamptz NOT NULL,
    sent_at         timestamptz,
    clicks          int NOT NULL DEFAULT 0,
    unsubscribed_at timestamptz,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, broadcast_id, customer_id),
    UNIQUE (tenant_id, key),
    FOREIGN KEY (tenant_id, broadcast_id) REFERENCES broadcast (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES channel_account (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    CHECK ((status IN ('PENDING','SENDING')) = (next_attempt_at IS NOT NULL))
);
CREATE INDEX outbound_message_due ON outbound_message (tenant_id, next_attempt_at) WHERE status IN ('PENDING','SENDING');
CREATE INDEX outbound_message_customer ON outbound_message (tenant_id, customer_id, seq DESC) WHERE customer_id IS NOT NULL;
CREATE INDEX outbound_message_broadcast ON outbound_message (tenant_id, broadcast_id, status) WHERE broadcast_id IS NOT NULL;
CREATE INDEX outbound_message_external ON outbound_message (tenant_id, channel_id, external_id) WHERE external_id IS NOT NULL;

CREATE TABLE outbound_click (
    tenant_id  uuid NOT NULL,
    message_id uuid NOT NULL,
    link       int NOT NULL,
    at         timestamptz NOT NULL,
    FOREIGN KEY (tenant_id, message_id) REFERENCES outbound_message (tenant_id, id)
);
CREATE INDEX outbound_click_message ON outbound_click (tenant_id, message_id);

-- Direcciones a las que no se escribe, sean o no de un cliente. OPTOUT = lo pidió; BOUNCE = el correo se devuelve.
CREATE TABLE address_block (
    tenant_id uuid NOT NULL REFERENCES tenant,
    channel   text NOT NULL CHECK (channel IN ('WHATSAPP','SMS','EMAIL')),
    address   text NOT NULL,
    reason    text NOT NULL CHECK (reason IN ('OPTOUT','BOUNCE')),
    at        timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, channel, address)
);

-- ---- Avisos automáticos ----
CREATE TABLE customer_notice (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    event          text NOT NULL,
    status         text,
    channel_id     uuid NOT NULL,
    template_id    uuid NOT NULL,
    active         boolean NOT NULL,
    version        bigint NOT NULL DEFAULT 1,
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES channel_account (tenant_id, id),
    FOREIGN KEY (tenant_id, template_id) REFERENCES message_template (tenant_id, id)
);
CREATE INDEX customer_notice_event ON customer_notice (tenant_id, event) WHERE active;

-- ---- Automatizaciones que escriben ----
ALTER TABLE automation_rule
    ADD COLUMN message_channel_id  uuid,
    ADD COLUMN message_template_id uuid,
    ADD COLUMN message_purpose     text CHECK (message_purpose IN ('MARKETING','SALES','SERVICE')),
    ADD CONSTRAINT automation_rule_message CHECK (num_nonnulls(message_channel_id, message_template_id, message_purpose) IN (0, 3)),
    ADD FOREIGN KEY (tenant_id, message_channel_id) REFERENCES channel_account (tenant_id, id),
    ADD FOREIGN KEY (tenant_id, message_template_id) REFERENCES message_template (tenant_id, id);
DO $$
DECLARE c text;
BEGIN
    SELECT conname INTO STRICT c FROM pg_constraint WHERE conrelid = 'automation_rule'::regclass AND contype = 'c' AND pg_get_constraintdef(oid) LIKE '%assign_owner%';
    EXECUTE format('ALTER TABLE automation_rule DROP CONSTRAINT %I', c);
END $$;
ALTER TABLE automation_rule ADD CONSTRAINT automation_rule_does CHECK (assign_owner OR task_type IS NOT NULL OR message_channel_id IS NOT NULL);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['broadcast','outbound_message','outbound_click','address_block','customer_notice'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Solo devuelven identificadores de espacios. Las políticas valen únicamente para el rol propietario, con el que la aplicación nunca se conecta.
CREATE POLICY outreach_owner ON broadcast FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY outreach_owner ON outbound_message FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION outreach_tenants() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM broadcast WHERE status IN ('PREPARING','SENDING') OR (status = 'SCHEDULED' AND scheduled_at <= now())
       UNION SELECT tenant_id FROM outbound_message WHERE status IN ('PENDING','SENDING') AND broadcast_id IS NULL AND next_attempt_at <= now() $$;
CREATE FUNCTION outbound_message_tenant(message uuid) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM outbound_message WHERE id = message $$;
REVOKE ALL ON FUNCTION outreach_tenants(), outbound_message_tenant(uuid) FROM PUBLIC;
