-- Fase 7: ingesta de datos y Banking Gateway.
-- institution_id NULL = datos propios del espacio. El portal bancario nunca los ve: solo los de las instituciones de cada persona.

-- ---- Plantillas ----
CREATE TABLE import_template (
    id                uuid PRIMARY KEY,
    tenant_id         uuid NOT NULL REFERENCES tenant,
    institution_id    uuid,
    name              text NOT NULL,
    active            boolean NOT NULL,
    published_version int,
    version           bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id)
);
CREATE UNIQUE INDEX import_template_name ON import_template (tenant_id, institution_id, lower(name)) NULLS NOT DISTINCT;

-- El contenido de una versión no cambia nunca (la aplicación solo puede actualizar su decisión): un lote antiguo se lee siempre igual.
CREATE TABLE import_template_version (
    tenant_id     uuid NOT NULL,
    template_id   uuid NOT NULL,
    number        int NOT NULL CHECK (number > 0),
    plan          jsonb NOT NULL,
    status        text NOT NULL CHECK (status IN ('DRAFT','PUBLISHED','RETIRED','REJECTED')),
    restored_from int,
    created_by    uuid NOT NULL,
    created_email text NOT NULL,
    created_at    timestamptz NOT NULL,
    decided_by    uuid,
    decided_email text,
    decided_at    timestamptz,
    note          text,
    PRIMARY KEY (tenant_id, template_id, number),
    FOREIGN KEY (tenant_id, template_id) REFERENCES import_template (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, decided_by) REFERENCES member (tenant_id, id)
);
CREATE UNIQUE INDEX import_template_one_published ON import_template_version (tenant_id, template_id) WHERE status = 'PUBLISHED';
ALTER TABLE import_template ADD FOREIGN KEY (tenant_id, id, published_version) REFERENCES import_template_version (tenant_id, template_id, number);

-- ---- Canales de recepción ----
-- handle: huella de la clave (API) o usuario (SFTP). secret: contraseña del buzón, cifrada.
CREATE TABLE intake_channel (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid NOT NULL,
    kind           text NOT NULL CHECK (kind IN ('API','SFTP','EMAIL')),
    plan           jsonb NOT NULL,
    active         boolean NOT NULL,
    handle         text UNIQUE,
    secret         bytea,
    owner_id       uuid NOT NULL,
    owner_email    text NOT NULL,
    last_used_at   timestamptz,
    last_error     text,
    next_poll_at   timestamptz,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, owner_id) REFERENCES member (tenant_id, id)
);

-- ---- Archivos ----
-- El original se conserva tal como llegó, por partes, y no se puede modificar ni borrar.
CREATE TABLE import_file (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    name           text NOT NULL,
    size           bigint NOT NULL CHECK (size > 0),
    sha256         text NOT NULL,
    received_at    timestamptz NOT NULL,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id)
);
CREATE INDEX import_file_hash ON import_file (tenant_id, sha256);
CREATE TABLE import_file_chunk (
    tenant_id uuid NOT NULL,
    file_id   uuid NOT NULL,
    position  int NOT NULL,
    data      bytea NOT NULL,
    PRIMARY KEY (tenant_id, file_id, position),
    FOREIGN KEY (tenant_id, file_id) REFERENCES import_file (tenant_id, id)
);
-- Ya viene comprimido o se lee entero: comprimirlo otra vez solo gasta procesador.
ALTER TABLE import_file_chunk ALTER COLUMN data SET STORAGE EXTERNAL;

-- ---- Lotes ----
-- lease_*: un solo proceso trabaja en el lote; lease_token impide que uno que se quedó atrás escriba después de que otro lo tomara.
CREATE TABLE import_batch (
    id                uuid PRIMARY KEY,
    tenant_id         uuid NOT NULL REFERENCES tenant,
    institution_id    uuid,
    file_id           uuid NOT NULL,
    parent_id         uuid,
    channel           text NOT NULL CHECK (channel IN ('WEB','API','SFTP','EMAIL')),
    channel_id        uuid,
    sender            text NOT NULL,
    actor_id          uuid NOT NULL,
    actor_email       text NOT NULL,
    created_at        timestamptz NOT NULL,
    status            text NOT NULL CHECK (status IN ('RECEIVED','QUARANTINED','NEEDS_TEMPLATE','EXTRACTED','VALIDATING','REVIEW','APPLYING','COMPLETED','DISCARDED','FAILED')),
    template_id       uuid,
    template_version  int,
    released          boolean NOT NULL DEFAULT false,
    quarantine        text CHECK (quarantine IN ('INFECTED','DUPLICATE','SUSPICIOUS','UNTRUSTED_SENDER')),
    detail            text,
    scan              text NOT NULL DEFAULT 'PENDING' CHECK (scan IN ('PENDING','CLEAN','INFECTED','NOT_SCANNED')),
    total             int NOT NULL DEFAULT 0,
    valid             int NOT NULL DEFAULT 0,
    rejected          int NOT NULL DEFAULT 0,
    applied           int NOT NULL DEFAULT 0,
    existing          int NOT NULL DEFAULT 0,
    failed            int NOT NULL DEFAULT 0,
    decided_id        uuid,
    decided_email     text,
    finished_at       timestamptz,
    lease_until       timestamptz,
    lease_token       bigint NOT NULL DEFAULT 0,
    attempts          int NOT NULL DEFAULT 0,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, file_id) REFERENCES import_file (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES import_batch (tenant_id, id),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES intake_channel (tenant_id, id),
    FOREIGN KEY (tenant_id, template_id, template_version) REFERENCES import_template_version (tenant_id, template_id, number),
    FOREIGN KEY (tenant_id, template_id) REFERENCES import_template (tenant_id, id),
    FOREIGN KEY (tenant_id, actor_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, decided_id) REFERENCES member (tenant_id, id),
    CHECK ((status = 'QUARANTINED') <= (quarantine IS NOT NULL))
);
CREATE INDEX import_batch_list ON import_batch (tenant_id, created_at DESC, id);
CREATE INDEX import_batch_file ON import_batch (tenant_id, file_id);
CREATE INDEX import_batch_parent ON import_batch (tenant_id, parent_id) WHERE parent_id IS NOT NULL;
CREATE INDEX import_batch_work ON import_batch (tenant_id, created_at) WHERE status IN ('RECEIVED','VALIDATING','APPLYING');

-- raw es json, no jsonb: conserva el orden de las columnas y el texto exacto. Lo corregido va aparte, en fixes.
CREATE TABLE import_row (
    tenant_id   uuid NOT NULL,
    batch_id    uuid NOT NULL,
    number      int NOT NULL,
    raw         json NOT NULL,
    fixes       jsonb NOT NULL DEFAULT '{}',
    data        jsonb NOT NULL,
    key         text,
    status      text NOT NULL CHECK (status IN ('VALID','REJECTED','APPLIED','EXISTING','FAILED')),
    issues      jsonb NOT NULL,
    customer_id uuid,
    version     bigint NOT NULL DEFAULT 1,
    PRIMARY KEY (tenant_id, batch_id, number),
    FOREIGN KEY (tenant_id, batch_id) REFERENCES import_batch (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id)
);
CREATE INDEX import_row_status ON import_row (tenant_id, batch_id, status, number);
CREATE INDEX import_row_key ON import_row (tenant_id, batch_id, key) WHERE key IS NOT NULL;
CREATE INDEX import_row_record ON import_row (tenant_id, key text_pattern_ops) WHERE status = 'APPLIED';

-- Cada corrección, con lo que había antes.
CREATE TABLE import_row_change (
    seq         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    batch_id    uuid NOT NULL,
    number      int NOT NULL,
    before      jsonb NOT NULL,
    after       jsonb NOT NULL,
    occurred_at timestamptz NOT NULL,
    actor_email text NOT NULL,
    FOREIGN KEY (tenant_id, batch_id, number) REFERENCES import_row (tenant_id, batch_id, number)
);

-- Lo que le pasó al lote y las observaciones de las personas.
CREATE TABLE import_log (
    seq         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    batch_id    uuid NOT NULL,
    note        boolean NOT NULL,
    text        text NOT NULL,
    occurred_at timestamptz NOT NULL,
    actor_email text NOT NULL,
    FOREIGN KEY (tenant_id, batch_id) REFERENCES import_batch (tenant_id, id)
);
CREATE INDEX import_log_list ON import_log (tenant_id, batch_id, seq);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['import_file','import_file_chunk','import_row_change','import_log'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE OR TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()', t || '_append_only', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['import_template','import_template_version','intake_channel','import_file','import_file_chunk','import_batch','import_row','import_row_change','import_log'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
    -- Solo para el rol propietario, con el que la aplicación nunca se conecta: lo usan las dos funciones de abajo.
    FOREACH t IN ARRAY ARRAY['intake_channel','import_batch'] LOOP
        EXECUTE format('CREATE POLICY ingestion_owner ON %I FOR SELECT TO CURRENT_USER USING (true)', t);
    END LOOP;
END $$;

-- work: BATCHES = lotes por procesar; MAIL = buzones que toca revisar.
CREATE FUNCTION ingestion_tenants(work text) RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$
    SELECT tenant_id FROM import_batch WHERE work = 'BATCHES' AND status IN ('RECEIVED','VALIDATING','APPLYING') AND (lease_until IS NULL OR lease_until < now())
    UNION SELECT tenant_id FROM intake_channel WHERE work = 'MAIL' AND kind = 'EMAIL' AND active AND secret IS NOT NULL AND next_poll_at <= now()
$$;
-- Quien envía por API o SFTP se identifica con una clave o un usuario, no con un espacio.
CREATE FUNCTION ingestion_channel(wanted_kind text, wanted_handle text) RETURNS TABLE (tenant_id uuid, id uuid) LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT c.tenant_id, c.id FROM intake_channel c WHERE c.kind = wanted_kind AND c.handle = wanted_handle AND c.active $$;
REVOKE ALL ON FUNCTION ingestion_tenants(text), ingestion_channel(text, text) FROM PUBLIC;
