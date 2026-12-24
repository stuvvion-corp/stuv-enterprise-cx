-- Fase 9: Operations (tareas, colas de trabajo, SLA) y motor de workflow y reglas.
-- Lo que depende de operaciones bancarias llega con la Fase 8: aquí una tarea ya puede apuntar a cualquier registro (subject_type, subject_id).

-- ---- Operations ----
-- plan: reparto, personas, plazo y horario. Se valida al guardar y cada versión queda en work_queue_version.
CREATE TABLE work_queue (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    plan      jsonb NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX work_queue_name ON work_queue (tenant_id, lower(name));

CREATE TABLE work_queue_version (
    tenant_id  uuid NOT NULL,
    queue_id   uuid NOT NULL,
    version    bigint NOT NULL,
    plan       jsonb NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, queue_id, version),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES work_queue (tenant_id, id)
);

-- Días sin atención: no cuentan para los plazos de las colas con horario.
CREATE TABLE work_holiday (
    tenant_id uuid NOT NULL REFERENCES tenant,
    day       date NOT NULL,
    name      text NOT NULL,
    PRIMARY KEY (tenant_id, day)
);

-- due_at NULL = sin plazo, o detenido mientras espera (entonces sla_left guarda los minutos que quedaban).
CREATE TABLE work_item (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    queue_id       uuid NOT NULL,
    title          text NOT NULL,
    detail         text,
    priority       text NOT NULL CHECK (priority IN ('LOW','NORMAL','HIGH','URGENT')),
    status         text NOT NULL CHECK (status IN ('OPEN','IN_PROGRESS','WAITING','DONE','CANCELLED')),
    assignee_id    uuid,
    assigned_at    timestamptz,
    customer_id    uuid,
    subject_type   text,
    subject_id     uuid,
    run_id         uuid,
    due_at         timestamptz,
    sla_left       int CHECK (sla_left >= 0),
    overdue_at     timestamptz,
    result         text,
    created_at     timestamptz NOT NULL,
    created_by     text NOT NULL,
    closed_at      timestamptz,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES work_queue (tenant_id, id),
    FOREIGN KEY (tenant_id, assignee_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    CHECK ((subject_type IS NULL) = (subject_id IS NULL)),
    CHECK ((assignee_id IS NULL) = (assigned_at IS NULL)),
    CHECK (status NOT IN ('IN_PROGRESS','WAITING') OR assignee_id IS NOT NULL),
    CHECK (sla_left IS NULL OR status = 'WAITING'),
    CHECK ((status IN ('DONE','CANCELLED')) = (closed_at IS NOT NULL)),
    CHECK ((status IN ('DONE','CANCELLED')) = (result IS NOT NULL))
);
CREATE INDEX work_item_open ON work_item (tenant_id, queue_id, assignee_id) WHERE closed_at IS NULL;
CREATE INDEX work_item_assignee ON work_item (tenant_id, assignee_id) WHERE closed_at IS NULL;
CREATE INDEX work_item_due ON work_item (tenant_id, due_at) WHERE closed_at IS NULL AND overdue_at IS NULL;
CREATE INDEX work_item_customer ON work_item (tenant_id, customer_id) WHERE customer_id IS NOT NULL;
CREATE INDEX work_item_closed ON work_item (tenant_id, closed_at) WHERE closed_at IS NOT NULL;

CREATE TABLE work_item_entry (
    seq       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id uuid NOT NULL,
    item_id   uuid NOT NULL,
    kind      text NOT NULL CHECK (kind IN ('CHANGE','NOTE','EVIDENCE')),
    text      text NOT NULL,
    at        timestamptz NOT NULL,
    actor     text NOT NULL,
    FOREIGN KEY (tenant_id, item_id) REFERENCES work_item (tenant_id, id)
);
CREATE INDEX work_item_entry_list ON work_item_entry (tenant_id, item_id, seq);

-- ---- Workflow ----
-- draft es lo que se está editando; lo que rige es siempre una versión publicada.
CREATE TABLE workflow (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    name           text NOT NULL,
    draft          jsonb NOT NULL,
    drafted_by     text NOT NULL,
    published      int,
    active         boolean NOT NULL DEFAULT false,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    CHECK (published IS NOT NULL OR NOT active)
);
CREATE UNIQUE INDEX workflow_name ON workflow (tenant_id, lower(name));

CREATE TABLE workflow_version (
    tenant_id     uuid NOT NULL,
    workflow_id   uuid NOT NULL,
    number        int NOT NULL,
    plan          jsonb NOT NULL,
    drafted_by    text NOT NULL,
    published_by  text NOT NULL,
    published_at  timestamptz NOT NULL,
    note          text NOT NULL,
    PRIMARY KEY (tenant_id, workflow_id, number),
    FOREIGN KEY (tenant_id, workflow_id) REFERENCES workflow (tenant_id, id)
);
ALTER TABLE workflow ADD FOREIGN KEY (tenant_id, id, published) REFERENCES workflow_version (tenant_id, workflow_id, number);

-- wake_at = cuándo hay que seguir; NULL si solo la despierta una tarea o una aprobación. signal = cómo terminó lo que esperaba.
CREATE TABLE workflow_run (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL,
    workflow_id    uuid NOT NULL,
    number         int NOT NULL,
    institution_id uuid,
    customer_id    uuid,
    event_id       uuid,
    entity_type    text NOT NULL,
    entity_id      uuid NOT NULL,
    facts          jsonb NOT NULL,
    depth          int NOT NULL,
    started_by     text NOT NULL,
    started_at     timestamptz NOT NULL,
    status         text NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED','CANCELLED')),
    step           text,
    work_item_id   uuid,
    signal         text,
    wake_at        timestamptz,
    attempts       int NOT NULL DEFAULT 0,
    error          text,
    ended_at       timestamptz,
    UNIQUE (tenant_id, id),
    -- Un evento repetido no inicia dos veces el mismo flujo.
    UNIQUE (tenant_id, workflow_id, event_id),
    FOREIGN KEY (tenant_id, workflow_id, number) REFERENCES workflow_version (tenant_id, workflow_id, number),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    CHECK ((status = 'RUNNING') = (ended_at IS NULL)),
    CHECK ((status = 'FAILED') = (error IS NOT NULL)),
    CHECK (status = 'RUNNING' OR wake_at IS NULL)
);
CREATE INDEX workflow_run_due ON workflow_run (tenant_id, wake_at) WHERE status = 'RUNNING' AND wake_at IS NOT NULL;
CREATE INDEX workflow_run_item ON workflow_run (tenant_id, work_item_id) WHERE status = 'RUNNING' AND work_item_id IS NOT NULL;
CREATE INDEX workflow_run_list ON workflow_run (tenant_id, started_at DESC, id DESC);

CREATE TABLE workflow_run_entry (
    seq       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id uuid NOT NULL,
    run_id    uuid NOT NULL,
    step      text,
    text      text NOT NULL,
    at        timestamptz NOT NULL,
    actor     text NOT NULL,
    FOREIGN KEY (tenant_id, run_id) REFERENCES workflow_run (tenant_id, id)
);
CREATE INDEX workflow_run_entry_list ON workflow_run_entry (tenant_id, run_id, seq);

-- approver_ids vacío = cualquiera con permiso para aprobar.
CREATE TABLE workflow_approval (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL,
    run_id         uuid NOT NULL,
    institution_id uuid,
    title          text NOT NULL,
    text           text,
    approver_ids   uuid[] NOT NULL,
    status         text NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','EXPIRED','CANCELLED')),
    requested_at   timestamptz NOT NULL,
    due_at         timestamptz,
    decided_at     timestamptz,
    decided_by     text,
    note           text,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, run_id) REFERENCES workflow_run (tenant_id, id),
    CHECK ((status = 'PENDING') = (decided_at IS NULL)),
    CHECK ((status IN ('APPROVED','REJECTED')) = (decided_by IS NOT NULL)),
    CHECK (status <> 'REJECTED' OR note IS NOT NULL)
);
CREATE UNIQUE INDEX workflow_approval_one ON workflow_approval (tenant_id, run_id) WHERE status = 'PENDING';
CREATE INDEX workflow_approval_list ON workflow_approval (tenant_id, status, requested_at);

-- ---- Historia inmutable y aislamiento ----
CREATE FUNCTION reject_closed_record() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR to_jsonb(OLD) ->> TG_ARGV[0] IS NOT NULL THEN
        RAISE EXCEPTION '% is append-only once closed', TG_TABLE_NAME;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER work_item_history BEFORE UPDATE OR DELETE ON work_item FOR EACH ROW EXECUTE FUNCTION reject_closed_record('closed_at');
CREATE TRIGGER workflow_approval_history BEFORE UPDATE OR DELETE ON workflow_approval FOR EACH ROW EXECUTE FUNCTION reject_closed_record('decided_at');

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['work_queue_version','work_item_entry','workflow_version','workflow_run_entry'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE OR TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()', t || '_append_only', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['work_queue','work_queue_version','work_holiday','work_item','work_item_entry','workflow','workflow_version','workflow_run','workflow_run_entry','workflow_approval'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Las tareas periódicas necesitan saber en qué espacios hay trabajo, y nada más (igual que tenants_with_pending_events).
CREATE POLICY schedule_owner ON work_item FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY schedule_owner ON workflow_run FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_open_work() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM work_item WHERE closed_at IS NULL $$;
CREATE FUNCTION tenants_with_due_runs() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM workflow_run WHERE status = 'RUNNING' AND wake_at <= now() $$;
REVOKE ALL ON FUNCTION tenants_with_open_work(), tenants_with_due_runs() FROM PUBLIC;
