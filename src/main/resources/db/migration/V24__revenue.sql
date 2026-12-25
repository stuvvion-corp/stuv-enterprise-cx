-- Fase 10: contratos, elegibilidad, facturación y ajustes. Los importes van en dólares y sin impuestos, salvo los de una factura y sus pagos.
-- institution_id NULL = datos propios del espacio, como en el resto.

-- Qué representaba un estado cuando se aceptó. Cambiar después la definición del estado no cambia lo que ya se cobró.
ALTER TABLE operation_event ADD COLUMN milestone text CHECK (milestone IN ('NONE','APPROVED','DELIVERED','RETURNED','ACTIVATED','REJECTED','CANCELLED'));
ALTER TABLE operation_event NO FORCE ROW LEVEL SECURITY;
ALTER TABLE operation_status NO FORCE ROW LEVEL SECURITY;
ALTER TABLE operation_event DISABLE TRIGGER operation_event_append_only;
UPDATE operation_event e SET milestone = s.plan->>'milestone' FROM operation_status s WHERE s.tenant_id = e.tenant_id AND s.id = e.status_id AND e.applied;
ALTER TABLE operation_event ENABLE TRIGGER operation_event_append_only;
ALTER TABLE operation_status FORCE ROW LEVEL SECURITY;
ALTER TABLE operation_event FORCE ROW LEVEL SECURITY;
ALTER TABLE operation_event ADD CHECK (NOT applied OR status_id IS NULL OR milestone IS NOT NULL);

-- ---- Contratos ----
CREATE TABLE contract (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    code           text NOT NULL,
    name           text NOT NULL,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id)
);
CREATE UNIQUE INDEX contract_code ON contract (tenant_id, institution_id, lower(code)) NULLS NOT DISTINCT;

-- Las condiciones rigen desde effective_on hasta que empieza la siguiente versión publicada. Publicadas o descartadas, no cambian.
CREATE TABLE contract_version (
    tenant_id     uuid NOT NULL,
    contract_id   uuid NOT NULL,
    number        int NOT NULL CHECK (number > 0),
    effective_on  date NOT NULL,
    plan          jsonb NOT NULL,
    status        text NOT NULL CHECK (status IN ('DRAFT','PUBLISHED','DISCARDED')),
    created_by    uuid NOT NULL,
    created_email text NOT NULL,
    created_at    timestamptz NOT NULL,
    decided_email text,
    decided_at    timestamptz,
    PRIMARY KEY (tenant_id, contract_id, number),
    FOREIGN KEY (tenant_id, contract_id) REFERENCES contract (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES member (tenant_id, id),
    CHECK ((status = 'DRAFT') = (decided_at IS NULL) AND (decided_at IS NULL) = (decided_email IS NULL))
);
CREATE UNIQUE INDEX contract_version_draft ON contract_version (tenant_id, contract_id) WHERE status = 'DRAFT';
CREATE TRIGGER contract_version_history BEFORE UPDATE OR DELETE ON contract_version FOR EACH ROW EXECUTE FUNCTION reject_closed_record('decided_at');

-- ---- Lotes de facturación ----
-- invoice_*: lo que se emitió en el sistema contable, que sigue siendo el que factura.
CREATE TABLE billing_batch (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL,
    contract_id    uuid NOT NULL,
    number         bigint NOT NULL,
    last_day       date NOT NULL,
    status         text NOT NULL CHECK (status IN ('DRAFT','APPROVED','INVOICED','PAID','CANCELLED')),
    created_by     uuid NOT NULL,
    created_email  text NOT NULL,
    created_at     timestamptz NOT NULL,
    approved_email text,
    approved_at    timestamptz,
    invoice_number text,
    issued_on      date,
    invoice_total  numeric(16,2),
    due_on         date,
    invoiced_by    text,
    closed_reason  text,
    closed_at      timestamptz,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, number),
    FOREIGN KEY (tenant_id, contract_id) REFERENCES contract (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES member (tenant_id, id),
    CHECK ((approved_at IS NULL) = (approved_email IS NULL)),
    CHECK (status IN ('DRAFT','CANCELLED') OR approved_at IS NOT NULL),
    CHECK ((status IN ('INVOICED','PAID')) = (invoice_number IS NOT NULL)),
    CHECK ((invoice_number IS NULL) = (issued_on IS NULL) AND (invoice_number IS NULL) = (invoice_total IS NULL) AND (invoice_number IS NULL) = (due_on IS NULL) AND (invoice_number IS NULL) = (invoiced_by IS NULL)),
    CHECK ((status = 'CANCELLED') = (closed_at IS NOT NULL) AND (closed_at IS NULL) = (closed_reason IS NULL))
);
CREATE UNIQUE INDEX billing_batch_draft ON billing_batch (tenant_id, contract_id) WHERE status = 'DRAFT';
CREATE UNIQUE INDEX billing_batch_invoice ON billing_batch (tenant_id, lower(invoice_number)) WHERE invoice_number IS NOT NULL;
CREATE TRIGGER billing_batch_history BEFORE UPDATE OR DELETE ON billing_batch FOR EACH ROW EXECUTE FUNCTION reject_closed_record('closed_at');

-- Un pago mal anotado se anula; no se borra ni se corrige.
CREATE TABLE billing_payment (
    id            uuid PRIMARY KEY,
    tenant_id     uuid NOT NULL,
    batch_id      uuid NOT NULL,
    kind          text NOT NULL CHECK (kind IN ('PAYMENT','WITHHOLDING')),
    amount        numeric(16,2) NOT NULL CHECK (amount > 0),
    received_on   date NOT NULL,
    reference     text,
    recorded_at   timestamptz NOT NULL,
    recorded_by   text NOT NULL,
    voided_reason text,
    voided_at     timestamptz,
    voided_by     text,
    FOREIGN KEY (tenant_id, batch_id) REFERENCES billing_batch (tenant_id, id),
    CHECK ((voided_at IS NULL) = (voided_reason IS NULL) AND (voided_at IS NULL) = (voided_by IS NULL))
);
CREATE INDEX billing_payment_batch ON billing_payment (tenant_id, batch_id);
CREATE TRIGGER billing_payment_history BEFORE UPDATE OR DELETE ON billing_payment FOR EACH ROW EXECUTE FUNCTION reject_closed_record('voided_at');

-- ---- Libro de cobros ----
-- Un movimiento no cambia nunca: lo que varía después es otro movimiento. rule_key: el concepto del contrato.
-- waits_since: hace falta una conciliación cerrada calculada desde entonces; NULL = no espera ninguna.
CREATE TABLE revenue_line (
    seq              bigint GENERATED ALWAYS AS IDENTITY,
    id               uuid PRIMARY KEY,
    tenant_id        uuid NOT NULL,
    contract_id      uuid NOT NULL,
    contract_version int NOT NULL,
    rule_key         text,
    operation_id     uuid,
    kind             text NOT NULL CHECK (kind IN ('CHARGE','PENALTY','REVERSAL','CORRECTION','CREDIT','BONUS','ADJUSTMENT')),
    concept          text NOT NULL,
    amount           numeric(16,2) NOT NULL CHECK (amount <> 0),
    happened_on      date NOT NULL,
    waits_since      timestamptz,
    posted_at        timestamptz NOT NULL,
    posted_by        text NOT NULL,
    batch_id         uuid,
    parent_id        uuid,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, contract_id, contract_version) REFERENCES contract_version (tenant_id, contract_id, number),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id),
    FOREIGN KEY (tenant_id, batch_id) REFERENCES billing_batch (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES revenue_line (tenant_id, id),
    CHECK (kind NOT IN ('CHARGE','PENALTY','REVERSAL','CORRECTION') OR (rule_key IS NOT NULL AND operation_id IS NOT NULL)),
    CHECK ((kind = 'CREDIT') = (parent_id IS NOT NULL)),
    CHECK (kind <> 'BONUS' OR batch_id IS NOT NULL)
);
-- Pase lo que pase en la aplicación, una operación no paga dos veces el mismo concepto.
CREATE UNIQUE INDEX revenue_line_once ON revenue_line (tenant_id, operation_id, contract_id, rule_key) WHERE kind IN ('CHARGE','PENALTY');
CREATE INDEX revenue_line_list ON revenue_line (tenant_id, seq DESC);
CREATE INDEX revenue_line_operation ON revenue_line (tenant_id, operation_id) WHERE operation_id IS NOT NULL;
CREATE INDEX revenue_line_batch ON revenue_line (tenant_id, batch_id, seq) WHERE batch_id IS NOT NULL;
CREATE INDEX revenue_line_free ON revenue_line (tenant_id, contract_id, happened_on) WHERE batch_id IS NULL;
CREATE INDEX revenue_line_parent ON revenue_line (tenant_id, parent_id) WHERE parent_id IS NOT NULL;

-- Lo facturado no gana ni pierde movimientos.
CREATE FUNCTION reject_billed_line() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target uuid := CASE WHEN TG_OP = 'INSERT' THEN NEW.batch_id WHEN OLD.batch_id IS NOT NULL THEN OLD.batch_id ELSE NEW.batch_id END;
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'revenue_line is append-only'; END IF;
    IF TG_OP = 'UPDATE' AND OLD.batch_id IS NOT NULL AND NEW.batch_id IS NOT NULL THEN RAISE EXCEPTION 'revenue_line already belongs to a batch'; END IF;
    IF target IS NOT NULL AND NOT EXISTS (SELECT 1 FROM billing_batch b WHERE b.tenant_id = NEW.tenant_id AND b.id = target AND b.contract_id = NEW.contract_id AND b.status IN ('DRAFT','APPROVED')) THEN
        RAISE EXCEPTION 'billing_batch does not accept changes';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER revenue_line_history BEFORE INSERT OR UPDATE OR DELETE ON revenue_line FOR EACH ROW EXECUTE FUNCTION reject_billed_line();

-- Resultado de la última evaluación de cada operación. obstacle: por qué no se cobra, o no del todo; NULL = nada lo impide.
CREATE TABLE revenue_operation (
    tenant_id    uuid NOT NULL,
    operation_id uuid NOT NULL,
    obstacle     text CHECK (obstacle IN ('NO_CONTRACT','NO_PRODUCT','OUT_OF_TERM','WAITING','NO_SALE','NO_AMOUNT')),
    rated_at     timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, operation_id),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id)
);
CREATE INDEX revenue_operation_obstacle ON revenue_operation (tenant_id, obstacle, operation_id) WHERE obstacle IS NOT NULL;

-- Operaciones por evaluar. La llena la base con cualquier cambio de una operación, así que ninguno se escapa.
CREATE TABLE revenue_queue (
    tenant_id    uuid NOT NULL,
    operation_id uuid NOT NULL,
    PRIMARY KEY (tenant_id, operation_id),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id)
);
INSERT INTO revenue_queue SELECT tenant_id, id FROM bank_operation;
CREATE FUNCTION queue_operation_rating() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO revenue_queue (tenant_id, operation_id) VALUES (NEW.tenant_id, NEW.id) ON CONFLICT DO NOTHING;
    RETURN NULL;
END $$;
CREATE TRIGGER bank_operation_rating AFTER INSERT OR UPDATE ON bank_operation FOR EACH ROW EXECUTE FUNCTION queue_operation_rating();

-- ¿Qué conciliaciones vieron cada operación?
CREATE INDEX reconciliation_item_operation ON reconciliation_item (tenant_id, operation_id) WHERE operation_id IS NOT NULL;

-- ---- Ajustes y objeciones ----
CREATE TABLE revenue_adjustment (
    id            uuid PRIMARY KEY,
    tenant_id     uuid NOT NULL,
    contract_id   uuid NOT NULL,
    operation_id  uuid,
    amount        numeric(16,2) NOT NULL CHECK (amount <> 0),
    reason        text NOT NULL,
    created_by    uuid NOT NULL,
    created_email text NOT NULL,
    created_at    timestamptz NOT NULL,
    accepted      boolean,
    note          text,
    closed_at     timestamptz,
    closed_by     text,
    FOREIGN KEY (tenant_id, contract_id) REFERENCES contract (tenant_id, id),
    FOREIGN KEY (tenant_id, operation_id) REFERENCES bank_operation (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES member (tenant_id, id),
    CHECK ((closed_at IS NULL) = (accepted IS NULL) AND (closed_at IS NULL) = (closed_by IS NULL))
);
CREATE INDEX revenue_adjustment_list ON revenue_adjustment (tenant_id, created_at DESC, id);

CREATE TABLE revenue_dispute (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL,
    line_id    uuid NOT NULL,
    amount     numeric(16,2) NOT NULL CHECK (amount > 0),
    reason     text NOT NULL,
    by_bank    boolean NOT NULL,
    opened_by  text NOT NULL,
    opened_at  timestamptz NOT NULL,
    credited   numeric(16,2) CHECK (credited BETWEEN 0 AND amount),
    note       text,
    closed_at  timestamptz,
    closed_by  text,
    FOREIGN KEY (tenant_id, line_id) REFERENCES revenue_line (tenant_id, id),
    CHECK ((closed_at IS NULL) = (credited IS NULL) AND (closed_at IS NULL) = (note IS NULL) AND (closed_at IS NULL) = (closed_by IS NULL))
);
CREATE UNIQUE INDEX revenue_dispute_open ON revenue_dispute (tenant_id, line_id) WHERE closed_at IS NULL;
CREATE INDEX revenue_dispute_list ON revenue_dispute (tenant_id, opened_at DESC, id);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['revenue_adjustment','revenue_dispute'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION reject_closed_record(''closed_at'')', t || '_history', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['contract','contract_version','billing_batch','billing_payment','revenue_line','revenue_operation','revenue_queue','revenue_adjustment','revenue_dispute'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['contract_version','revenue_queue'] LOOP
        EXECUTE format('CREATE POLICY schedule_owner ON %I FOR SELECT TO CURRENT_USER USING (true)', t);
    END LOOP;
END $$;

-- Espacios con operaciones por evaluar. Sin ningún contrato publicado no hay nada que evaluar: esperan en la cola.
CREATE FUNCTION tenants_with_unrated_operations() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT c.tenant_id FROM (SELECT DISTINCT tenant_id FROM contract_version WHERE status = 'PUBLISHED') c WHERE EXISTS (SELECT 1 FROM revenue_queue q WHERE q.tenant_id = c.tenant_id) $$;
REVOKE ALL ON FUNCTION tenants_with_unrated_operations() FROM PUBLIC;
