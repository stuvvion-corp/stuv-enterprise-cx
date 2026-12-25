-- Fase 11: indicadores diarios, hallazgos y probabilidad de conversión de los leads.
-- institution_id NULL = datos propios del espacio, como en el resto. Nada de aquí mezcla instituciones: cada una tiene sus sumas, sus hallazgos y su modelo.

-- Sumas por día, para que un tablero nunca recorra las tablas de operación. Se rehacen desde los datos originales: borrar esta tabla no pierde nada.
-- entity: el registro por el que se separa (un uuid, o el nombre de un producto); NULL en el total.
CREATE TABLE metric_day (
    tenant_id      uuid NOT NULL REFERENCES tenant,
    day            date NOT NULL,
    institution_id uuid,
    metric         text NOT NULL,
    dimension      text NOT NULL,
    entity         text,
    value          numeric(20,2) NOT NULL,
    UNIQUE NULLS NOT DISTINCT (tenant_id, dimension, metric, day, institution_id, entity),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    CHECK ((dimension = 'TOTAL') = (entity IS NULL))
);

-- Hasta qué día se repasó todo por última vez y cuándo se actualizó lo de hoy.
CREATE TABLE metric_refresh (
    tenant_id    uuid PRIMARY KEY REFERENCES tenant,
    reviewed_on  date NOT NULL,
    refreshed_at timestamptz NOT NULL
);

-- key identifica lo mismo mientras siga abierto. Lo que decidió una persona no cambia después.
CREATE TABLE finding (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    kind           text NOT NULL,
    key            text NOT NULL,
    severity       text NOT NULL CHECK (severity IN ('LOW','MEDIUM','HIGH')),
    title          text NOT NULL,
    detail         text NOT NULL,
    advice         text NOT NULL,
    method         text NOT NULL,
    evidence       jsonb NOT NULL,
    subject_id     uuid,
    first_seen_at  timestamptz NOT NULL,
    last_seen_at   timestamptz NOT NULL,
    status         text NOT NULL CHECK (status IN ('OPEN','ACCEPTED','DISMISSED','EXPIRED')),
    note           text,
    task_id        uuid,
    closed_at      timestamptz,
    closed_by      text,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, task_id) REFERENCES work_item (tenant_id, id),
    CHECK ((status = 'OPEN') = (closed_at IS NULL) AND (closed_at IS NULL) = (closed_by IS NULL)),
    CHECK (status <> 'DISMISSED' OR note IS NOT NULL)
);
CREATE UNIQUE INDEX finding_open ON finding (tenant_id, institution_id, key) NULLS NOT DISTINCT WHERE status = 'OPEN';
CREATE INDEX finding_list ON finding (tenant_id, last_seen_at DESC, id);
CREATE INDEX finding_silenced ON finding (tenant_id, closed_at) WHERE status IN ('ACCEPTED','DISMISSED');
CREATE TRIGGER finding_history BEFORE UPDATE OR DELETE ON finding FOR EACH ROW EXECUTE FUNCTION reject_closed_record('closed_at');

-- Cada entrenamiento, también los que no sirvieron. plan NULL = no se usa, y verdict dice por qué.
CREATE TABLE lead_model (
    tenant_id      uuid NOT NULL REFERENCES tenant,
    number         int NOT NULL CHECK (number > 0),
    institution_id uuid,
    trained_at     timestamptz NOT NULL,
    samples        int NOT NULL,
    conversions    int NOT NULL,
    auc            numeric(5,4),
    plan           jsonb,
    verdict        text NOT NULL,
    PRIMARY KEY (tenant_id, number),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id)
);
CREATE INDEX lead_model_current ON lead_model (tenant_id, institution_id, number DESC);

-- La última probabilidad de cada lead abierto, con el modelo y los motivos con que se calculó. No sustituye al puntaje por reglas.
CREATE TABLE lead_prediction (
    tenant_id    uuid NOT NULL,
    lead_id      uuid NOT NULL,
    model        int NOT NULL,
    lead_version bigint NOT NULL,
    probability  numeric(5,4) NOT NULL CHECK (probability BETWEEN 0 AND 1),
    reasons      text[] NOT NULL,
    computed_at  timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, lead_id),
    FOREIGN KEY (tenant_id, lead_id) REFERENCES lead (tenant_id, id),
    FOREIGN KEY (tenant_id, model) REFERENCES lead_model (tenant_id, number)
);

-- Lo que se suma por una fecha que hasta ahora nadie buscaba.
CREATE INDEX opportunity_closed ON opportunity (tenant_id, closed_at) WHERE closed_at IS NOT NULL;
CREATE INDEX work_item_created ON work_item (tenant_id, created_at);
CREATE INDEX bank_operation_reported ON bank_operation (tenant_id, reported_on);
CREATE INDEX bank_operation_delivered ON bank_operation (tenant_id, delivered_on) WHERE delivered_on IS NOT NULL;
CREATE INDEX bank_operation_activated ON bank_operation (tenant_id, activated_on) WHERE activated_on IS NOT NULL;
CREATE INDEX delivery_closed ON delivery (tenant_id, closed_at) WHERE closed_at IS NOT NULL;
CREATE INDEX service_case_opened ON service_case (tenant_id, opened_at);
CREATE INDEX operation_exception_opened ON operation_exception (tenant_id, opened_at);
CREATE INDEX revenue_line_day ON revenue_line (tenant_id, happened_on);
CREATE INDEX billing_batch_issued ON billing_batch (tenant_id, issued_on) WHERE issued_on IS NOT NULL;
CREATE INDEX billing_payment_received ON billing_payment (tenant_id, received_on);

DO $$
DECLARE t text;
BEGIN
    CREATE TRIGGER lead_model_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON lead_model FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();
    FOREACH t IN ARRAY ARRAY['metric_day','metric_refresh','finding','lead_model','lead_prediction'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- El análisis recorre todos los espacios: solo recibe sus identificadores.
CREATE POLICY intelligence_owner ON tenant FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION intelligence_tenants() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$ SELECT id FROM tenant $$;
REVOKE ALL ON FUNCTION intelligence_tenants() FROM PUBLIC;
