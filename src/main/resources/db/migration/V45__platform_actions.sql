-- Avisos a las personas del equipo, integraciones con otros sistemas y flujos que empiezan por calendario.

CREATE TABLE person_notice (
    seq            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id      uuid NOT NULL,
    member_id      uuid NOT NULL,
    text           text NOT NULL,
    subject_type   text,
    subject_id     uuid,
    created_at     timestamptz NOT NULL,
    read_at        timestamptz,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    CHECK ((subject_type IS NULL) = (subject_id IS NULL))
);
CREATE INDEX person_notice_list ON person_notice (tenant_id, member_id, seq DESC);

-- Sin fila: solo se avisa dentro de la aplicación.
CREATE TABLE notice_preference (
    tenant_id uuid NOT NULL,
    member_id uuid NOT NULL,
    email     boolean NOT NULL,
    PRIMARY KEY (tenant_id, member_id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);

-- secret: firma lo que se envía; va cifrado. failing_since: desde cuándo no responde.
CREATE TABLE integration (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    name           text NOT NULL,
    url            text NOT NULL,
    events         text[] NOT NULL,
    secret         bytea NOT NULL,
    active         boolean NOT NULL,
    failing_since  timestamptz,
    last_ok_at     timestamptz,
    created_by     text NOT NULL,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id)
);
CREATE UNIQUE INDEX integration_name ON integration (tenant_id, lower(name));

CREATE TABLE integration_delivery (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL,
    integration_id  uuid NOT NULL,
    type            text NOT NULL,
    body            text NOT NULL,
    status          text NOT NULL CHECK (status IN ('PENDING','SENT','FAILED')),
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz,
    response        int,
    error           text,
    created_at      timestamptz NOT NULL,
    finished_at     timestamptz,
    FOREIGN KEY (tenant_id, integration_id) REFERENCES integration (tenant_id, id),
    CHECK ((status = 'PENDING') = (next_attempt_at IS NOT NULL))
);
CREATE INDEX integration_delivery_due ON integration_delivery (tenant_id, next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX integration_delivery_list ON integration_delivery (tenant_id, integration_id, created_at DESC);

-- Próxima vez que toca iniciar un flujo de calendario.
CREATE TABLE workflow_timer (
    tenant_id   uuid NOT NULL,
    workflow_id uuid NOT NULL,
    next_at     timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, workflow_id),
    FOREIGN KEY (tenant_id, workflow_id) REFERENCES workflow (tenant_id, id)
);
CREATE INDEX workflow_timer_due ON workflow_timer (next_at);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['person_notice','notice_preference','integration','integration_delivery','workflow_timer'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

CREATE POLICY schedule_owner ON integration_delivery FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY schedule_owner ON workflow_timer FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_due_deliveries() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM integration_delivery WHERE status = 'PENDING' AND next_attempt_at <= now() $$;
CREATE FUNCTION tenants_with_due_timers() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM workflow_timer WHERE next_at <= now() $$;
REVOKE ALL ON FUNCTION tenants_with_due_deliveries(), tenants_with_due_timers() FROM PUBLIC;
