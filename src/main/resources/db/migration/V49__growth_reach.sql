-- Growth: imágenes y dominio propio de las páginas, recorrido y atribución, y reglas para leads que nadie atiende.

-- Se guardan en la base: son pocas y pequeñas, y cualquier réplica las puede servir. La primera es la portada.
CREATE TABLE landing_image (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL,
    page_id      uuid NOT NULL,
    position     int NOT NULL CHECK (position BETWEEN 0 AND 5),
    alt          text NOT NULL,
    content_type text NOT NULL CHECK (content_type IN ('image/jpeg','image/png','image/webp','image/gif')),
    content      bytea NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 2097152),
    created_at   timestamptz NOT NULL,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, page_id) REFERENCES landing_page (tenant_id, id)
);
CREATE INDEX landing_image_page ON landing_image (tenant_id, page_id, position);

-- proof = lo que la empresa escribe en su DNS para demostrar que el dominio es suyo.
CREATE TABLE landing_domain (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    host           text NOT NULL CHECK (host = lower(host) AND length(host) <= 253),
    proof          text NOT NULL,
    home_page_id   uuid,
    verified_at    timestamptz,
    created_at     timestamptz NOT NULL,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, host),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, home_page_id) REFERENCES landing_page (tenant_id, id),
    CHECK (home_page_id IS NULL OR verified_at IS NOT NULL)
);
-- Varios espacios pueden pedirlo, pero solo uno lo tiene: así nadie bloquea un dominio ajeno.
CREATE UNIQUE INDEX landing_domain_owner ON landing_domain (host) WHERE verified_at IS NOT NULL;

ALTER TABLE landing_page
    ADD COLUMN domain_id uuid,
    ADD FOREIGN KEY (tenant_id, domain_id) REFERENCES landing_domain (tenant_id, id);

-- Cuándo llegó a cada paso. El historial lo cuenta con palabras; esto permite medirlo.
ALTER TABLE lead
    ADD COLUMN contacted_at timestamptz,
    ADD COLUMN qualified_at timestamptz,
    ADD COLUMN converted_at timestamptz,
    ADD COLUMN discarded_at timestamptz;
CREATE INDEX lead_customer ON lead (tenant_id, customer_id) WHERE customer_id IS NOT NULL;
ALTER TABLE lead NO FORCE ROW LEVEL SECURITY;
ALTER TABLE growth_history NO FORCE ROW LEVEL SECURITY;
UPDATE lead l SET
    contacted_at = CASE WHEN l.status <> 'NEW' THEN (SELECT max(h.occurred_at) FROM growth_history h WHERE h.tenant_id = l.tenant_id AND h.entity_id = l.id AND h.text = 'Se le contactó') END,
    qualified_at = CASE WHEN l.status <> 'NEW' THEN (SELECT max(h.occurred_at) FROM growth_history h WHERE h.tenant_id = l.tenant_id AND h.entity_id = l.id AND h.text = 'Se calificó') END,
    converted_at = CASE WHEN l.status = 'CONVERTED' THEN (SELECT max(h.occurred_at) FROM growth_history h WHERE h.tenant_id = l.tenant_id AND h.entity_id = l.id AND h.text = 'Se convirtió en cliente') END,
    discarded_at = CASE WHEN l.status = 'DISCARDED' THEN (SELECT max(h.occurred_at) FROM growth_history h WHERE h.tenant_id = l.tenant_id AND h.entity_id = l.id AND h.text LIKE 'Se descartó%') END;
ALTER TABLE growth_history FORCE ROW LEVEL SECURITY;
ALTER TABLE lead FORCE ROW LEVEL SECURITY;

-- LEAD_IDLE: nadie ha hecho nada con el lead en idle_days días.
ALTER TABLE automation_rule DROP CONSTRAINT automation_rule_trigger_check;
ALTER TABLE automation_rule
    ADD UNIQUE (tenant_id, id),
    ADD COLUMN idle_days int CHECK (idle_days BETWEEN 1 AND 365),
    ADD CONSTRAINT automation_rule_trigger_check CHECK (trigger IN ('LEAD_CREATED','LEAD_QUALIFIED','LEAD_IDLE','OPPORTUNITY_LOST','SALE_REGISTERED')),
    ADD CHECK ((trigger = 'LEAD_IDLE') = (idle_days IS NOT NULL));

-- Última vez que una regla de inactividad actuó sobre un lead: no insiste hasta que alguien lo mueva y se vuelva a quedar quieto.
CREATE TABLE automation_mark (
    tenant_id uuid NOT NULL,
    rule_id   uuid NOT NULL,
    lead_id   uuid NOT NULL,
    at        timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, rule_id, lead_id),
    FOREIGN KEY (tenant_id, rule_id) REFERENCES automation_rule (tenant_id, id),
    FOREIGN KEY (tenant_id, lead_id) REFERENCES lead (tenant_id, id)
);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['landing_image','landing_domain','automation_mark'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Una visita llega por el nombre del dominio, sin sesión: solo se dice a qué espacio pertenece.
CREATE POLICY verified_domains ON landing_domain FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION landing_domain_tenant(name text) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM landing_domain WHERE host = name AND verified_at IS NOT NULL $$;
CREATE POLICY idle_rules ON automation_rule FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_idle_rules() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM automation_rule WHERE active AND trigger = 'LEAD_IDLE' $$;
REVOKE ALL ON FUNCTION landing_domain_tenant(text), tenants_with_idle_rules() FROM PUBLIC;
