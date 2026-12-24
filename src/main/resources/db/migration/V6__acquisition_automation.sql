-- Fase 3, segunda entrega: páginas web de captación, leads repetidos, automatización y separación de fichas unidas.

-- ---- Páginas web ----
-- slug es la dirección pública: única entre todos los espacios. Su final aleatorio evita choques que revelen páginas ajenas.
CREATE TABLE landing_page (
    id               uuid PRIMARY KEY,
    tenant_id        uuid NOT NULL REFERENCES tenant,
    institution_id   uuid,
    campaign_id      uuid,
    slug             text NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    status           text NOT NULL CHECK (status IN ('DRAFT','PUBLISHED','ARCHIVED')),
    title            text NOT NULL,
    body             text NOT NULL,
    button           text NOT NULL,
    thanks           text NOT NULL,
    seo_title        text,
    seo_description  text,
    indexable        boolean NOT NULL,
    ask_company      boolean NOT NULL,
    ask_interest     boolean NOT NULL,
    consent_channels text[] NOT NULL,
    policy_url       text NOT NULL,
    created_at       timestamptz NOT NULL,
    version          bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES campaign (tenant_id, id)
);

-- Solo un total por día: no se guarda quién visita.
CREATE TABLE landing_visit (
    tenant_id uuid NOT NULL,
    page_id   uuid NOT NULL,
    day       date NOT NULL,
    visits    bigint NOT NULL,
    PRIMARY KEY (tenant_id, page_id, day),
    FOREIGN KEY (tenant_id, page_id) REFERENCES landing_page (tenant_id, id)
);

-- Origen detallado del lead y con qué palabras aceptó. duplicate_of: era otra entrada de la misma persona.
ALTER TABLE lead
    ADD COLUMN page_id uuid,
    ADD COLUMN utm_source text,
    ADD COLUMN utm_medium text,
    ADD COLUMN utm_campaign text,
    ADD COLUMN consent_evidence text,
    ADD COLUMN duplicate_of uuid,
    ADD FOREIGN KEY (tenant_id, page_id) REFERENCES landing_page (tenant_id, id),
    ADD FOREIGN KEY (tenant_id, duplicate_of) REFERENCES lead (tenant_id, id),
    ADD CHECK (duplicate_of IS NULL OR (status = 'DISCARDED' AND duplicate_of <> id));
CREATE INDEX lead_page ON lead (tenant_id, page_id) WHERE page_id IS NOT NULL;
CREATE INDEX lead_email ON lead (tenant_id, email) WHERE email IS NOT NULL;
CREATE INDEX lead_phone ON lead (tenant_id, phone) WHERE phone IS NOT NULL;
CREATE INDEX lead_duplicates ON lead (tenant_id, duplicate_of) WHERE duplicate_of IS NOT NULL;

-- ---- Automatización ----
-- Una regla vale solo para los datos de su institución; NULL = los propios del espacio.
CREATE TABLE automation_rule (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    name           text NOT NULL,
    trigger        text NOT NULL CHECK (trigger IN ('LEAD_CREATED','LEAD_QUALIFIED','OPPORTUNITY_LOST','SALE_REGISTERED')),
    campaign_id    uuid,
    min_score      int CHECK (min_score BETWEEN 0 AND 100),
    assignees      uuid[] NOT NULL,
    assign_owner   boolean NOT NULL,
    task_type      text CHECK (task_type IN ('CALL','MEETING','EMAIL','MESSAGE','TASK')),
    task_subject   text,
    task_days      int CHECK (task_days BETWEEN 0 AND 730),
    active         boolean NOT NULL,
    turn           bigint NOT NULL DEFAULT 0,
    runs           bigint NOT NULL DEFAULT 0,
    created_at     timestamptz NOT NULL,
    version        bigint NOT NULL DEFAULT 1,
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES campaign (tenant_id, id),
    CHECK (num_nonnulls(task_type, task_subject, task_days) IN (0, 3)),
    CHECK (assign_owner OR task_type IS NOT NULL)
);
CREATE INDEX automation_rule_trigger ON automation_rule (tenant_id, trigger) WHERE active;

-- ---- Separar fichas unidas ----
-- Lo que hizo falta cambiar al unir, para poder deshacerlo. Las uniones anteriores no lo tienen y no se pueden deshacer.
ALTER TABLE customer_match
    ADD COLUMN survivor_id uuid,
    ADD COLUMN moved uuid[],
    ADD COLUMN document_taken boolean,
    DROP CONSTRAINT customer_match_status_check,
    ADD CONSTRAINT customer_match_status_check CHECK (status IN ('PENDING','MERGED','DISMISSED','SUPERSEDED','SEPARATED'));
CREATE INDEX customer_match_merged ON customer_match (tenant_id, decided_at DESC) WHERE status = 'MERGED';

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['landing_page','landing_visit','automation_rule'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Una visita llega sin sesión: esta función solo dice a qué espacio pertenece una página ya publicada.
CREATE POLICY published_pages ON landing_page FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION landing_page_tenant(address text) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM landing_page WHERE slug = address AND status = 'PUBLISHED' $$;
REVOKE ALL ON FUNCTION landing_page_tenant(text) FROM PUBLIC;
