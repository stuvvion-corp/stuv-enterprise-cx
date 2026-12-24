-- Fase 3: Customer 360, Growth y eventos de negocio.
-- institution_id delimita el propósito de los datos: NULL = clientes propios del espacio; con valor = datos tratados por encargo
-- de esa institución, visibles solo para las personas autorizadas en ella.

CREATE TABLE institution_member (
    tenant_id      uuid NOT NULL,
    institution_id uuid NOT NULL,
    member_id      uuid NOT NULL,
    PRIMARY KEY (tenant_id, institution_id, member_id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX institution_member_member ON institution_member (tenant_id, member_id);

-- ---- Customer 360 ----
-- Una ficha unida a otra no se borra: apunta a la que sobrevive y sus datos se leen desde ella. Un solo nivel, nunca cadenas.
CREATE TABLE customer (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL REFERENCES tenant,
    institution_id  uuid,
    kind            text NOT NULL CHECK (kind IN ('PERSON','COMPANY')),
    name            text NOT NULL,
    document_type   text CHECK (document_type IN ('CEDULA','RUC','PASSPORT','OTHER')),
    document_number text,
    merged_into     uuid CHECK (merged_into <> id),
    created_at      timestamptz NOT NULL,
    created_by      text NOT NULL,
    version         bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, merged_into) REFERENCES customer (tenant_id, id),
    CHECK ((document_type IS NULL) = (document_number IS NULL))
);
CREATE UNIQUE INDEX customer_document ON customer (tenant_id, institution_id, document_type, document_number) NULLS NOT DISTINCT
    WHERE merged_into IS NULL AND document_number IS NOT NULL;
CREATE INDEX customer_name ON customer (tenant_id, lower(name), id) WHERE merged_into IS NULL;
CREATE INDEX customer_merged ON customer (tenant_id, merged_into) WHERE merged_into IS NOT NULL;

CREATE TABLE customer_contact (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    customer_id uuid NOT NULL,
    type        text NOT NULL CHECK (type IN ('EMAIL','PHONE','ADDRESS')),
    value       text NOT NULL,
    label       text NOT NULL,
    active      boolean NOT NULL,
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    UNIQUE (tenant_id, customer_id, type, value)
);
CREATE INDEX customer_contact_value ON customer_contact (tenant_id, type, value) WHERE active;

-- Cuentas, productos y contratos que el cliente ya tiene. La referencia es texto: conserva los ceros iniciales.
CREATE TABLE customer_product (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    customer_id uuid NOT NULL,
    kind        text NOT NULL CHECK (kind IN ('ACCOUNT','PRODUCT','CONTRACT')),
    name        text NOT NULL,
    reference   text,
    opened_on   date,
    active      boolean NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id)
);
CREATE INDEX customer_product_customer ON customer_product (tenant_id, customer_id);

-- Personas de contacto de una empresa.
CREATE TABLE customer_relation (
    tenant_id  uuid NOT NULL,
    company_id uuid NOT NULL,
    person_id  uuid NOT NULL CHECK (person_id <> company_id),
    title      text NOT NULL,
    PRIMARY KEY (tenant_id, company_id, person_id),
    FOREIGN KEY (tenant_id, company_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, person_id) REFERENCES customer (tenant_id, id)
);
CREATE INDEX customer_relation_person ON customer_relation (tenant_id, person_id);

-- Rige el último registro por canal y finalidad. Sin registro no hay consentimiento.
CREATE TABLE consent_event (
    seq         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    customer_id uuid NOT NULL,
    channel     text NOT NULL CHECK (channel IN ('VOICE','WHATSAPP','SMS','EMAIL')),
    purpose     text NOT NULL CHECK (purpose IN ('MARKETING','SALES','SERVICE','DATA_SHARING')),
    granted     boolean NOT NULL,
    evidence    text NOT NULL,
    occurred_at timestamptz NOT NULL,
    recorded_by text NOT NULL,
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id)
);
CREATE INDEX consent_event_current ON consent_event (tenant_id, customer_id, channel, purpose, occurred_at DESC, seq DESC);

CREATE TABLE customer_timeline (
    seq         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    customer_id uuid NOT NULL,
    type        text NOT NULL,
    text        text NOT NULL,
    occurred_at timestamptz NOT NULL,
    actor_email text NOT NULL,
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id)
);
CREATE INDEX customer_timeline_list ON customer_timeline (tenant_id, customer_id, occurred_at DESC, seq DESC);

-- Posibles duplicados: los resuelve siempre una persona.
CREATE TABLE customer_match (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL,
    customer_a uuid NOT NULL,
    customer_b uuid NOT NULL,
    reasons    text[] NOT NULL,
    status     text NOT NULL CHECK (status IN ('PENDING','MERGED','DISMISSED','SUPERSEDED')),
    created_at timestamptz NOT NULL,
    decided_by text,
    decided_at timestamptz,
    note       text,
    CHECK (customer_a < customer_b),
    UNIQUE (tenant_id, customer_a, customer_b),
    FOREIGN KEY (tenant_id, customer_a) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_b) REFERENCES customer (tenant_id, id)
);
CREATE INDEX customer_match_pending ON customer_match (tenant_id, created_at) WHERE status = 'PENDING';

CREATE TABLE segment (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL REFERENCES tenant,
    name       text NOT NULL,
    criteria   jsonb NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL
);
CREATE UNIQUE INDEX segment_name ON segment (tenant_id, lower(name));

-- ---- Growth ----
CREATE TABLE campaign (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    code           text NOT NULL CHECK (code ~ '^[A-Z0-9_-]{2,30}$'),
    name           text NOT NULL,
    channel        text NOT NULL CHECK (channel IN ('VOICE','WHATSAPP','SMS','EMAIL','WEB','SOCIAL','EVENT','REFERRAL')),
    status         text NOT NULL CHECK (status IN ('DRAFT','ACTIVE','PAUSED','FINISHED')),
    starts_on      date,
    ends_on        date,
    budget         numeric(14,2) NOT NULL CHECK (budget >= 0),
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, code),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    CHECK (ends_on >= starts_on)
);

CREATE TABLE lead (
    id               uuid PRIMARY KEY,
    tenant_id        uuid NOT NULL REFERENCES tenant,
    institution_id   uuid,
    name             text NOT NULL,
    email            text,
    phone            text,
    company          text,
    interest         text,
    source           text NOT NULL CHECK (source IN ('CAMPAIGN','WEB','REFERRAL','CALL','EVENT','OTHER')),
    campaign_id      uuid,
    consent_channels text[] NOT NULL,
    status           text NOT NULL CHECK (status IN ('NEW','CONTACTED','QUALIFIED','CONVERTED','DISCARDED')),
    discard_reason   text,
    score            int NOT NULL CHECK (score BETWEEN 0 AND 100),
    score_factors    text[] NOT NULL,
    owner_id         uuid,
    customer_id      uuid,
    created_at       timestamptz NOT NULL,
    version          bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES campaign (tenant_id, id),
    FOREIGN KEY (tenant_id, owner_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    CHECK (email IS NOT NULL OR phone IS NOT NULL),
    CHECK ((source = 'CAMPAIGN') = (campaign_id IS NOT NULL)),
    CHECK ((status = 'CONVERTED') = (customer_id IS NOT NULL)),
    CHECK ((status = 'DISCARDED') = (discard_reason IS NOT NULL))
);
CREATE INDEX lead_list ON lead (tenant_id, created_at DESC, id);
CREATE INDEX lead_campaign ON lead (tenant_id, campaign_id);

CREATE TABLE pipeline_stage (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL REFERENCES tenant,
    name        text NOT NULL,
    position    int NOT NULL CHECK (position BETWEEN 1 AND 100),
    probability int NOT NULL CHECK (probability BETWEEN 0 AND 100),
    active      boolean NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX pipeline_stage_name ON pipeline_stage (tenant_id, lower(name));

CREATE TABLE opportunity (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    customer_id    uuid NOT NULL,
    lead_id        uuid,
    campaign_id    uuid,
    name           text NOT NULL,
    stage_id       uuid NOT NULL,
    amount         numeric(14,2) NOT NULL CHECK (amount >= 0),
    expected_close date,
    owner_id       uuid,
    status         text NOT NULL CHECK (status IN ('OPEN','WON','LOST')),
    lost_reason    text,
    created_at     timestamptz NOT NULL,
    closed_at      timestamptz,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, lead_id) REFERENCES lead (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES campaign (tenant_id, id),
    FOREIGN KEY (tenant_id, stage_id) REFERENCES pipeline_stage (tenant_id, id),
    FOREIGN KEY (tenant_id, owner_id) REFERENCES member (tenant_id, id),
    CHECK ((status = 'OPEN') = (closed_at IS NULL)),
    CHECK ((status = 'LOST') = (lost_reason IS NOT NULL))
);
CREATE INDEX opportunity_list ON opportunity (tenant_id, created_at DESC, id);
CREATE INDEX opportunity_customer ON opportunity (tenant_id, customer_id);
CREATE INDEX opportunity_stage ON opportunity (tenant_id, stage_id) WHERE status = 'OPEN';

-- Venta comercial. No implica que sea facturable: eso lo decide Revenue (Fase 10).
CREATE TABLE sale (
    id                 uuid PRIMARY KEY,
    tenant_id          uuid NOT NULL REFERENCES tenant,
    institution_id     uuid,
    customer_id        uuid NOT NULL,
    opportunity_id     uuid,
    campaign_id        uuid,
    product            text NOT NULL,
    amount             numeric(14,2) NOT NULL CHECK (amount >= 0),
    external_reference text,
    status             text NOT NULL CHECK (status IN ('REGISTERED','CANCELLED')),
    cancel_reason      text,
    sold_at            timestamptz NOT NULL,
    sold_by            text NOT NULL,
    version            bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, opportunity_id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, opportunity_id) REFERENCES opportunity (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES campaign (tenant_id, id),
    CHECK ((status = 'CANCELLED') = (cancel_reason IS NOT NULL))
);
CREATE UNIQUE INDEX sale_reference ON sale (tenant_id, institution_id, external_reference) NULLS NOT DISTINCT WHERE external_reference IS NOT NULL;
CREATE INDEX sale_list ON sale (tenant_id, sold_at DESC, id);
CREATE INDEX sale_customer ON sale (tenant_id, customer_id);

CREATE TABLE sales_activity (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    lead_id        uuid,
    opportunity_id uuid,
    customer_id    uuid,
    type           text NOT NULL CHECK (type IN ('CALL','MEETING','EMAIL','MESSAGE','TASK')),
    subject        text NOT NULL,
    due_on         date,
    owner_id       uuid NOT NULL,
    outcome        text,
    created_at     timestamptz NOT NULL,
    completed_at   timestamptz,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, lead_id) REFERENCES lead (tenant_id, id),
    FOREIGN KEY (tenant_id, opportunity_id) REFERENCES opportunity (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, owner_id) REFERENCES member (tenant_id, id),
    CHECK (num_nonnulls(lead_id, customer_id) = 1),
    CHECK (opportunity_id IS NULL OR customer_id IS NOT NULL),
    CHECK ((outcome IS NULL) = (completed_at IS NULL))
);
CREATE INDEX sales_activity_open ON sales_activity (tenant_id, owner_id, due_on) WHERE completed_at IS NULL;

-- Recorrido de cada lead, oportunidad, venta o campaña desde que nace.
CREATE TABLE growth_history (
    seq         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   uuid NOT NULL REFERENCES tenant,
    entity_id   uuid NOT NULL,
    text        text NOT NULL,
    occurred_at timestamptz NOT NULL,
    actor_email text NOT NULL
);
CREATE INDEX growth_history_list ON growth_history (tenant_id, entity_id, seq);

-- ---- Eventos ----
-- Se escribe en la misma transacción que el cambio; un proceso aparte lo entrega al menos una vez.
CREATE TABLE outbox_event (
    seq             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    id              uuid NOT NULL,
    tenant_id       uuid NOT NULL REFERENCES tenant,
    type            text NOT NULL,
    schema_version  int NOT NULL,
    entity_id       uuid NOT NULL,
    payload         jsonb NOT NULL,
    actor_email     text NOT NULL,
    correlation_id  text NOT NULL,
    causation_id    uuid,
    occurred_at     timestamptz NOT NULL,
    published_at    timestamptz,
    status          text NOT NULL CHECK (status IN ('PENDING','PUBLISHED','DEAD')),
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL,
    last_error      text,
    UNIQUE (tenant_id, id)
);
CREATE INDEX outbox_event_due ON outbox_event (tenant_id, next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX outbox_event_dead ON outbox_event (tenant_id, seq) WHERE status = 'DEAD';

-- Un evento repetido no se aplica dos veces.
CREATE TABLE inbox_event (
    tenant_id   uuid NOT NULL,
    consumer    text NOT NULL,
    event_id    uuid NOT NULL,
    received_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, consumer, event_id),
    FOREIGN KEY (tenant_id, event_id) REFERENCES outbox_event (tenant_id, id)
);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['consent_event','customer_timeline','growth_history','inbox_event'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE OR TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()', t || '_append_only', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['institution_member','customer','customer_contact','customer_product','customer_relation','consent_event','customer_timeline',
        'customer_match','segment','campaign','lead','pipeline_stage','opportunity','sale','sales_activity','growth_history','outbox_event','inbox_event'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Quien entrega eventos necesita saber en qué espacios hay trabajo, y nada más. La función solo devuelve identificadores de tenant;
-- la política que la habilita vale únicamente para el rol propietario, con el que la aplicación nunca se conecta.
CREATE POLICY pending_tenants ON outbox_event FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_pending_events() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM outbox_event WHERE status = 'PENDING' AND next_attempt_at <= now() $$;
REVOKE ALL ON FUNCTION tenants_with_pending_events() FROM PUBLIC;
