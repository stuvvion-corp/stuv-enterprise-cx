-- Fase 4: Contact Center. Configuración, base de contactos, interacciones y estados de los agentes.
-- Nada de lo configurado se borra: se desactiva, para que ninguna interacción quede sin su tipificación en los reportes.

-- ---- Configuración ----
CREATE TABLE contact_queue (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL REFERENCES tenant,
    name        text NOT NULL,
    sla_seconds int NOT NULL CHECK (sla_seconds BETWEEN 5 AND 3600),
    sla_target  int NOT NULL CHECK (sla_target BETWEEN 1 AND 100),
    skills      text[] NOT NULL,
    active      boolean NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX contact_queue_name ON contact_queue (tenant_id, lower(name));

CREATE TABLE contact_queue_agent (
    tenant_id uuid NOT NULL,
    queue_id  uuid NOT NULL,
    member_id uuid NOT NULL,
    PRIMARY KEY (tenant_id, queue_id, member_id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES contact_queue (tenant_id, id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX contact_queue_agent_member ON contact_queue_agent (tenant_id, member_id);

CREATE TABLE contact_form (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    fields    jsonb NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX contact_form_name ON contact_form (tenant_id, lower(name));

-- parent_id = subtipificación. Un solo nivel.
CREATE TABLE disposition (
    id            uuid PRIMARY KEY,
    tenant_id     uuid NOT NULL REFERENCES tenant,
    parent_id     uuid CHECK (parent_id <> id),
    name          text NOT NULL,
    category      text,
    result        text NOT NULL CHECK (result IN ('SUCCESS','CALLBACK','NOT_REACHED','REFUSED','WRONG_NUMBER','DO_NOT_CALL','OTHER')),
    retry_minutes int CHECK (retry_minutes BETWEEN 1 AND 43200),
    form_id       uuid,
    valid_from    date,
    valid_until   date,
    active        boolean NOT NULL,
    version       bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES disposition (tenant_id, id),
    FOREIGN KEY (tenant_id, form_id) REFERENCES contact_form (tenant_id, id),
    CHECK (retry_minutes IS NULL OR result = 'NOT_REACHED'),
    CHECK (valid_until >= valid_from)
);
CREATE UNIQUE INDEX disposition_name ON disposition (tenant_id, parent_id, lower(name)) NULLS NOT DISTINCT;

CREATE TABLE pause_reason (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL REFERENCES tenant,
    name        text NOT NULL,
    max_minutes int CHECK (max_minutes BETWEEN 1 AND 1440),
    active      boolean NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX pause_reason_name ON pause_reason (tenant_id, lower(name));

CREATE TABLE contact_campaign (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    code           text NOT NULL CHECK (code ~ '^[A-Z0-9_-]{2,30}$'),
    status         text NOT NULL CHECK (status IN ('DRAFT','ACTIVE','PAUSED','FINISHED')),
    name           text NOT NULL,
    product        text,
    direction      text NOT NULL CHECK (direction IN ('INBOUND','OUTBOUND')),
    purpose        text NOT NULL CHECK (purpose IN ('MARKETING','SALES','SERVICE')),
    queue_id       uuid NOT NULL,
    script         text,
    strategy       text NOT NULL CHECK (strategy IN ('PREVIEW','PROGRESSIVE','POWER','PREDICTIVE')),
    priority       int NOT NULL CHECK (priority BETWEEN 1 AND 10),
    max_attempts   int NOT NULL CHECK (max_attempts BETWEEN 1 AND 50),
    retry_minutes  int NOT NULL CHECK (retry_minutes BETWEEN 1 AND 43200),
    days           int[] NOT NULL,
    opens_at       time NOT NULL,
    closes_at      time NOT NULL,
    starts_on      date,
    ends_on        date,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, code),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES contact_queue (tenant_id, id),
    CHECK (closes_at > opens_at),
    CHECK (ends_on >= starts_on)
);

CREATE TABLE contact_campaign_disposition (
    tenant_id      uuid NOT NULL,
    campaign_id    uuid NOT NULL,
    disposition_id uuid NOT NULL,
    PRIMARY KEY (tenant_id, campaign_id, disposition_id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES contact_campaign (tenant_id, id),
    FOREIGN KEY (tenant_id, disposition_id) REFERENCES disposition (tenant_id, id)
);

-- Cada versión de cola, formulario, tipificación, pausa o campaña, completa. Restaurar crea una versión nueva.
CREATE TABLE contact_config_version (
    tenant_id  uuid NOT NULL REFERENCES tenant,
    entity_id  uuid NOT NULL,
    version    bigint NOT NULL,
    kind       text NOT NULL CHECK (kind IN ('QUEUE','FORM','DISPOSITION','PAUSE','CAMPAIGN')),
    plan       jsonb NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, entity_id, version)
);

-- ---- Agentes ----
CREATE TABLE contact_agent (
    tenant_id uuid NOT NULL,
    member_id uuid NOT NULL,
    skills    text[] NOT NULL DEFAULT '{}',
    state     text NOT NULL DEFAULT 'OFFLINE' CHECK (state IN ('OFFLINE','AVAILABLE','RINGING','ON_CALL','WRAP_UP','PAUSED')),
    pause_id  uuid,
    since     timestamptz NOT NULL,
    seen_at   timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, member_id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, pause_id) REFERENCES pause_reason (tenant_id, id),
    CHECK ((state = 'PAUSED') = (pause_id IS NOT NULL))
);

CREATE TABLE contact_agent_log (
    seq        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  uuid NOT NULL,
    member_id  uuid NOT NULL,
    state      text NOT NULL,
    pause_id   uuid,
    changed_by text NOT NULL,
    at         timestamptz NOT NULL,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX contact_agent_log_list ON contact_agent_log (tenant_id, member_id, at);

-- ---- Base de una campaña ----
-- agent_id = a quién se le prometió la devolución de la llamada.
CREATE TABLE campaign_contact (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL,
    campaign_id     uuid NOT NULL,
    customer_id     uuid NOT NULL,
    status          text NOT NULL CHECK (status IN ('PENDING','TAKEN','DONE','EXHAUSTED','EXCLUDED')),
    priority        int NOT NULL CHECK (priority BETWEEN 1 AND 10),
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL,
    callback        boolean NOT NULL DEFAULT false,
    agent_id        uuid,
    note            text,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, campaign_id, customer_id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES contact_campaign (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES member (tenant_id, id),
    CHECK (agent_id IS NULL OR callback)
);
CREATE INDEX campaign_contact_next ON campaign_contact (tenant_id, campaign_id, priority DESC, next_attempt_at, id) WHERE status = 'PENDING' AND NOT callback;
CREATE INDEX campaign_contact_promise ON campaign_contact (tenant_id, next_attempt_at) WHERE status = 'PENDING' AND callback;
CREATE INDEX campaign_contact_agent ON campaign_contact (tenant_id, agent_id) WHERE agent_id IS NOT NULL;

-- ---- Interacciones ----
CREATE TABLE interaction (
    id                  uuid PRIMARY KEY,
    tenant_id           uuid NOT NULL,
    institution_id      uuid,
    campaign_id         uuid NOT NULL,
    queue_id            uuid NOT NULL,
    direction           text NOT NULL CHECK (direction IN ('INBOUND','OUTBOUND')),
    contact_id          uuid,
    customer_id         uuid,
    phone               text NOT NULL,
    status              text NOT NULL CHECK (status IN ('WAITING','OFFERED','ACTIVE','WRAP_UP','CLOSED','ABANDONED','CANCELLED')),
    agent_id            uuid,
    created_at          timestamptz NOT NULL,
    queued              boolean NOT NULL,
    offered_at          timestamptz,
    started_at          timestamptz,
    ended_at            timestamptz,
    closed_at           timestamptz,
    disposition_id      uuid,
    disposition_version bigint,
    result              text,
    form_id             uuid,
    form_version        bigint,
    answers             jsonb,
    notes               text,
    end_reason          text,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES contact_campaign (tenant_id, id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES contact_queue (tenant_id, id),
    FOREIGN KEY (tenant_id, contact_id) REFERENCES campaign_contact (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, disposition_id) REFERENCES disposition (tenant_id, id),
    CHECK ((status = 'WAITING') <= (agent_id IS NULL)),
    CHECK ((status IN ('OFFERED','ACTIVE','WRAP_UP','CLOSED')) <= (agent_id IS NOT NULL)),
    CHECK ((status = 'CLOSED') = (disposition_id IS NOT NULL)),
    CHECK ((status IN ('ABANDONED','CANCELLED')) = (end_reason IS NOT NULL))
);
-- Una persona atiende una sola cosa a la vez, y a un contacto lo llama una sola persona.
CREATE UNIQUE INDEX interaction_one_per_agent ON interaction (tenant_id, agent_id) WHERE status IN ('OFFERED','ACTIVE','WRAP_UP');
CREATE UNIQUE INDEX interaction_one_per_contact ON interaction (tenant_id, contact_id) WHERE status IN ('OFFERED','ACTIVE','WRAP_UP');
CREATE INDEX interaction_waiting ON interaction (tenant_id, queue_id, created_at) WHERE status = 'WAITING';
CREATE INDEX interaction_open_customer ON interaction (tenant_id, customer_id) WHERE status IN ('WAITING','OFFERED','ACTIVE','WRAP_UP');
CREATE INDEX interaction_list ON interaction (tenant_id, created_at DESC, id DESC);
CREATE INDEX interaction_agent ON interaction (tenant_id, agent_id, closed_at) WHERE status = 'CLOSED';

CREATE TABLE quality_review (
    tenant_id      uuid NOT NULL,
    interaction_id uuid NOT NULL,
    score          int NOT NULL CHECK (score BETWEEN 0 AND 100),
    comment        text NOT NULL,
    reviewed_by    text NOT NULL,
    reviewed_at    timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, interaction_id),
    FOREIGN KEY (tenant_id, interaction_id) REFERENCES interaction (tenant_id, id)
);

-- Una interacción terminada es historia.
CREATE FUNCTION reject_finished_interaction() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.status IN ('CLOSED','ABANDONED','CANCELLED') THEN
        RAISE EXCEPTION 'interaction is append-only once finished';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER interaction_history BEFORE UPDATE OR DELETE ON interaction FOR EACH ROW EXECUTE FUNCTION reject_finished_interaction();

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['contact_config_version','contact_agent_log','quality_review'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE OR TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()', t || '_append_only', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['contact_queue','contact_queue_agent','contact_form','disposition','pause_reason','contact_campaign','contact_campaign_disposition',
        'contact_config_version','contact_agent','contact_agent_log','campaign_contact','interaction','quality_review'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;
