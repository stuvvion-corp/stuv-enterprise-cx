-- Fase 8: back office y conciliación.
-- institution_id NULL = datos propios del espacio, como en el resto. Una operación se reconoce por la clave que le da el banco, nunca por el nombre o el documento del cliente.

-- Para que otras tablas puedan señalar una venta sin salir del espacio.
ALTER TABLE sale ADD UNIQUE (tenant_id, id);

-- ---- Estados ----
-- plan: qué significa el estado para la operación y para la venta, y a cuáles puede pasar. Cada espacio define los suyos.
CREATE TABLE operation_status (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    plan      jsonb NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX operation_status_name ON operation_status (tenant_id, lower(name));

-- Cómo llama cada banco a sus estados. status_id NULL = nunca se había visto: espera a que una persona autorizada diga a qué equivale.
-- code es la forma con la que se compara (sin acentos ni mayúsculas); original, lo que escribió el banco la primera vez.
CREATE TABLE bank_status (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL REFERENCES tenant,
    institution_id  uuid,
    code            text NOT NULL,
    original        text NOT NULL,
    status_id       uuid,
    proposed_id     uuid,
    proposed_by     uuid,
    proposed_email  text,
    decided_email   text,
    decided_at      timestamptz,
    first_seen_at   timestamptz NOT NULL,
    version         bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE NULLS NOT DISTINCT (tenant_id, institution_id, code),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, status_id) REFERENCES operation_status (tenant_id, id),
    FOREIGN KEY (tenant_id, proposed_id) REFERENCES operation_status (tenant_id, id),
    FOREIGN KEY (tenant_id, proposed_by) REFERENCES member (tenant_id, id),
    CHECK ((proposed_id IS NULL) = (proposed_by IS NULL)),
    CHECK (status_id IS NULL OR decided_at IS NOT NULL)
);

-- ---- Operaciones ----
-- bank_text y bank_on: lo último que dijo el banco, tal cual. status_id y status_on: lo último que CX aceptó.
-- waiting_id: la equivalencia que falta para poder aceptar lo que dijo el banco.
CREATE TABLE bank_operation (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    reference      text NOT NULL,
    product        text,
    amount         numeric(14,2),
    customer_id    uuid,
    sale_id        uuid,
    bank_text      text,
    bank_on        date,
    status_id      uuid,
    status_on      date,
    waiting_id     uuid,
    delivered_on   date,
    activated_on   date,
    data           jsonb NOT NULL,
    reported_on    date NOT NULL,
    created_at     timestamptz NOT NULL,
    updated_at     timestamptz NOT NULL,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE NULLS NOT DISTINCT (tenant_id, institution_id, reference),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, sale_id) REFERENCES sale (tenant_id, id),
    FOREIGN KEY (tenant_id, status_id) REFERENCES operation_status (tenant_id, id),
    FOREIGN KEY (tenant_id, waiting_id) REFERENCES bank_status (tenant_id, id)
);
CREATE UNIQUE INDEX bank_operation_sale ON bank_operation (tenant_id, sale_id) WHERE sale_id IS NOT NULL;
CREATE INDEX bank_operation_list ON bank_operation (tenant_id, updated_at DESC, id);
CREATE INDEX bank_operation_reference ON bank_operation (tenant_id, reference text_pattern_ops);
CREATE INDEX bank_operation_customer ON bank_operation (tenant_id, customer_id) WHERE customer_id IS NOT NULL;
CREATE INDEX bank_operation_waiting ON bank_operation (tenant_id, waiting_id) WHERE waiting_id IS NOT NULL;
CREATE INDEX bank_operation_unsold ON bank_operation (tenant_id, reported_on) WHERE sale_id IS NULL;

-- Todo lo que pasó con una operación. applied = false: el banco lo dijo, pero no cambió su estado (y text explica por qué).
CREATE TABLE operation_event (
    seq          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id    uuid NOT NULL,
    operation_id uuid NOT NULL,
    bank_text    text,
    status_id    uuid,
    applied      boolean NOT NULL,
    happened_on  date NOT NULL,
    text         text NOT NULL,
    batch_id     uuid,
    row_number   int,
    at           timestamptz NOT NULL,
    actor        text NOT NULL,
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id),
    FOREIGN KEY (tenant_id, status_id) REFERENCES operation_status (tenant_id, id),
    FOREIGN KEY (tenant_id, batch_id) REFERENCES import_batch (tenant_id, id)
);
CREATE INDEX operation_event_list ON operation_event (tenant_id, operation_id, seq);

-- Lo que el sistema no puede decidir solo. proposal: lo que se aplicaría si la persona lo acepta.
CREATE TABLE operation_exception (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL,
    operation_id uuid NOT NULL,
    kind         text NOT NULL CHECK (kind IN ('UNEXPECTED_STATUS','DATA_CHANGED','OTHER_CUSTOMER')),
    detail       text NOT NULL,
    proposal     jsonb NOT NULL,
    opened_at    timestamptz NOT NULL,
    accepted     boolean,
    note         text,
    closed_at    timestamptz,
    closed_by    text,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id),
    CHECK ((closed_at IS NULL) = (accepted IS NULL) AND (closed_at IS NULL) = (note IS NULL) AND (closed_at IS NULL) = (closed_by IS NULL))
);
CREATE UNIQUE INDEX operation_exception_open ON operation_exception (tenant_id, operation_id, kind) WHERE closed_at IS NULL;
CREATE INDEX operation_exception_list ON operation_exception (tenant_id, opened_at, id) WHERE closed_at IS NULL;

-- ---- Entregas ----
-- Una fila por visita: volver a coordinar crea otra. Lo que ya terminó no cambia.
CREATE TABLE delivery (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL,
    operation_id uuid NOT NULL,
    attempt      int NOT NULL CHECK (attempt > 0),
    plan         jsonb NOT NULL,
    planned_on   date NOT NULL,
    status       text NOT NULL CHECK (status IN ('SCHEDULED','DISPATCHED','DELIVERED','FAILED','CANCELLED')),
    result       text,
    created_at   timestamptz NOT NULL,
    created_by   text NOT NULL,
    dispatched_at timestamptz,
    closed_at    timestamptz,
    closed_by    text,
    version      bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, operation_id, attempt),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id),
    CHECK ((status IN ('DELIVERED','FAILED','CANCELLED')) = (closed_at IS NOT NULL)),
    CHECK ((closed_at IS NULL) = (result IS NULL) AND (closed_at IS NULL) = (closed_by IS NULL))
);
CREATE UNIQUE INDEX delivery_open ON delivery (tenant_id, operation_id) WHERE closed_at IS NULL;
CREATE INDEX delivery_agenda ON delivery (tenant_id, planned_on, id);
CREATE TRIGGER delivery_history BEFORE UPDATE OR DELETE ON delivery FOR EACH ROW EXECUTE FUNCTION reject_closed_record('closed_at');

-- ---- Casos ----
CREATE TABLE service_case (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    number         bigint NOT NULL,
    customer_id    uuid NOT NULL,
    operation_id   uuid,
    kind           text NOT NULL CHECK (kind IN ('CLAIM','REQUEST','QUESTION','OTHER')),
    title          text NOT NULL,
    detail         text,
    priority       text NOT NULL CHECK (priority IN ('LOW','NORMAL','HIGH','URGENT')),
    work_item_id   uuid,
    opened_at      timestamptz NOT NULL,
    opened_by      text NOT NULL,
    resolution     text,
    closed_at      timestamptz,
    closed_by      text,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, number),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id),
    FOREIGN KEY (tenant_id, work_item_id) REFERENCES work_item (tenant_id, id),
    CHECK ((closed_at IS NULL) = (resolution IS NULL) AND (closed_at IS NULL) = (closed_by IS NULL))
);
CREATE INDEX service_case_customer ON service_case (tenant_id, customer_id);
CREATE INDEX service_case_operation ON service_case (tenant_id, operation_id) WHERE operation_id IS NOT NULL;

CREATE TABLE service_case_entry (
    seq       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id uuid NOT NULL,
    case_id   uuid NOT NULL,
    text      text NOT NULL,
    at        timestamptz NOT NULL,
    actor     text NOT NULL,
    FOREIGN KEY (tenant_id, case_id) REFERENCES service_case (tenant_id, id)
);
CREATE INDEX service_case_entry_list ON service_case_entry (tenant_id, case_id, seq);

-- ---- Conciliación ----
-- Una foto de las ventas de un periodo frente a lo que reportó el banco. Cerrada, no cambia.
CREATE TABLE reconciliation (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    first_day      date NOT NULL,
    last_day       date NOT NULL,
    calculated_at  timestamptz NOT NULL,
    created_by     text NOT NULL,
    note           text,
    closed_at      timestamptz,
    closed_by      text,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    CHECK (first_day <= last_day),
    CHECK ((closed_at IS NULL) = (closed_by IS NULL) AND (closed_at IS NULL) = (note IS NULL))
);
CREATE INDEX reconciliation_list ON reconciliation (tenant_id, last_day DESC, id);
CREATE TRIGGER reconciliation_history BEFORE UPDATE OR DELETE ON reconciliation FOR EACH ROW EXECUTE FUNCTION reject_closed_record('closed_at');

-- item_key: la venta o, si no hay, la operación. Así, al volver a calcular se conservan las explicaciones que siguen valiendo.
CREATE TABLE reconciliation_item (
    tenant_id         uuid NOT NULL,
    reconciliation_id uuid NOT NULL,
    item_key          uuid NOT NULL,
    result            text NOT NULL CHECK (result IN ('MATCHED','PENDING','NOT_REPORTED','NOT_SOLD','AMOUNT_DIFFERS','STATUS_DIFFERS')),
    reference         text,
    sale_id           uuid,
    operation_id      uuid,
    sale_amount       numeric(14,2),
    bank_amount       numeric(14,2),
    detail            text,
    explanation       text,
    explained_by      text,
    explained_at      timestamptz,
    PRIMARY KEY (tenant_id, reconciliation_id, item_key),
    FOREIGN KEY (tenant_id, reconciliation_id) REFERENCES reconciliation (tenant_id, id),
    FOREIGN KEY (tenant_id, sale_id) REFERENCES sale (tenant_id, id),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id),
    CHECK (sale_id IS NOT NULL OR operation_id IS NOT NULL),
    CHECK ((explanation IS NULL) = (explained_by IS NULL) AND (explanation IS NULL) = (explained_at IS NULL))
);

-- Con la conciliación cerrada, tampoco cambia su detalle.
CREATE FUNCTION reject_closed_reconciliation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM reconciliation r WHERE r.tenant_id = coalesce(NEW.tenant_id, OLD.tenant_id) AND r.id = coalesce(NEW.reconciliation_id, OLD.reconciliation_id) AND r.closed_at IS NOT NULL) THEN
        RAISE EXCEPTION 'reconciliation is closed';
    END IF;
    RETURN coalesce(NEW, OLD);
END $$;
CREATE TRIGGER reconciliation_item_history BEFORE INSERT OR UPDATE OR DELETE ON reconciliation_item FOR EACH ROW EXECUTE FUNCTION reject_closed_reconciliation();

-- ---- Historia inmutable y aislamiento ----
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['operation_event','service_case_entry'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE OR TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()', t || '_append_only', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['operation_exception','service_case'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION reject_closed_record(''closed_at'')', t || '_history', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['operation_status','bank_status','bank_operation','operation_event','operation_exception','delivery','service_case','service_case_entry','reconciliation','reconciliation_item'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['bank_operation','bank_status'] LOOP
        EXECUTE format('CREATE POLICY schedule_owner ON %I FOR SELECT TO CURRENT_USER USING (true)', t);
    END LOOP;
END $$;

-- Espacios con operaciones cuya equivalencia ya se decidió y falta aplicar.
CREATE FUNCTION tenants_with_decided_statuses() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT o.tenant_id FROM bank_operation o JOIN bank_status s ON s.tenant_id = o.tenant_id AND s.id = o.waiting_id WHERE s.status_id IS NOT NULL $$;
REVOKE ALL ON FUNCTION tenants_with_decided_statuses() FROM PUBLIC;

-- Las tareas de una operación o de un caso.
CREATE INDEX work_item_subject ON work_item (tenant_id, subject_id) WHERE subject_id IS NOT NULL;
