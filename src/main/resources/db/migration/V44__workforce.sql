-- Fase 9, lo que faltaba: turnos y ausencias de las personas, y evaluación de las tareas terminadas.

CREATE TABLE work_shift (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL REFERENCES tenant,
    member_id  uuid NOT NULL,
    starts_at  timestamptz NOT NULL,
    ends_at    timestamptz NOT NULL,
    note       text,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    CHECK (ends_at > starts_at AND ends_at - starts_at <= interval '16 hours')
);
CREATE INDEX work_shift_time ON work_shift (tenant_id, starts_at);
CREATE INDEX work_shift_member ON work_shift (tenant_id, member_id, starts_at);

-- Días completos en que una persona no trabaja, los dos incluidos.
CREATE TABLE work_absence (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL REFERENCES tenant,
    member_id  uuid NOT NULL,
    first_day  date NOT NULL,
    last_day   date NOT NULL,
    kind       text NOT NULL CHECK (kind IN ('VACATION','SICKNESS','LEAVE','TRAINING','OTHER')),
    note       text,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    CHECK (last_day >= first_day)
);
CREATE INDEX work_absence_member ON work_absence (tenant_id, member_id, last_day);
-- Para comparar los turnos con las tareas que suelen llegar a cada hora.
CREATE INDEX work_item_arrival ON work_item (tenant_id, queue_id, created_at);

-- criteria: [{name, weight, critical}]. Cada evaluación guarda los criterios con los que se hizo.
CREATE TABLE work_scorecard (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    queue_id  uuid,
    name      text NOT NULL,
    criteria  jsonb NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES work_queue (tenant_id, id)
);
CREATE UNIQUE INDEX work_scorecard_name ON work_scorecard (tenant_id, lower(name));

CREATE TABLE work_review (
    tenant_id    uuid NOT NULL,
    item_id      uuid NOT NULL,
    scorecard_id uuid NOT NULL,
    member_id    uuid NOT NULL,
    score        int NOT NULL CHECK (score BETWEEN 0 AND 100),
    answers      jsonb NOT NULL,
    comment      text NOT NULL,
    reviewed_by  text NOT NULL,
    reviewed_at  timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, item_id),
    FOREIGN KEY (tenant_id, item_id) REFERENCES work_item (tenant_id, id),
    FOREIGN KEY (tenant_id, scorecard_id) REFERENCES work_scorecard (tenant_id, id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);

DO $$
DECLARE t text;
BEGIN
    EXECUTE 'CREATE TRIGGER work_review_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON work_review FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()';
    FOREACH t IN ARRAY ARRAY['work_shift','work_absence','work_scorecard','work_review'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;
