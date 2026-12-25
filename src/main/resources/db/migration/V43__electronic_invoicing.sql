-- Factura electrónica del SRI por medio de STUVVION Facturación, asientos contables, liquidación del banco y facturas vencidas.

-- Una por espacio. secret: la clave de API del facturador, cifrada por el servidor.
CREATE TABLE invoicing_account (
    tenant_id         uuid PRIMARY KEY REFERENCES tenant,
    id                uuid NOT NULL,
    emission_point_id uuid,
    secret            bytea,
    accounts          jsonb NOT NULL,
    version           bigint NOT NULL DEFAULT 1
);

-- A nombre de quién se factura cada contrato.
CREATE TABLE contract_billing (
    tenant_id   uuid NOT NULL,
    contract_id uuid NOT NULL,
    data        jsonb NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    PRIMARY KEY (tenant_id, contract_id),
    FOREIGN KEY (tenant_id, contract_id) REFERENCES contract (tenant_id, id)
);

-- emission: lo que se envió a autorizar; no cambia. test: lo autorizó el ambiente de pruebas y no tiene validez tributaria.
CREATE TABLE electronic_document (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL,
    batch_id        uuid NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('INVOICE','CREDIT_NOTE')),
    status          text NOT NULL CHECK (status IN ('PENDING','SENT','AUTHORIZED','REJECTED')),
    emission        jsonb NOT NULL,
    created_by      uuid NOT NULL,
    created_email   text NOT NULL,
    created_at      timestamptz NOT NULL,
    external_id     uuid,
    number          text,
    access_key      text,
    authorized_at   timestamptz,
    total           numeric(16,2),
    test            boolean NOT NULL DEFAULT false,
    error           text,
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz,
    FOREIGN KEY (tenant_id, batch_id) REFERENCES billing_batch (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES member (tenant_id, id),
    CHECK ((status IN ('PENDING','SENT')) = (next_attempt_at IS NOT NULL)),
    CHECK (status NOT IN ('SENT','AUTHORIZED') OR external_id IS NOT NULL)
);
CREATE UNIQUE INDEX electronic_document_underway ON electronic_document (tenant_id, batch_id) WHERE status IN ('PENDING','SENT');
CREATE INDEX electronic_document_batch ON electronic_document (tenant_id, batch_id, created_at DESC);
CREATE INDEX electronic_document_due ON electronic_document (next_attempt_at) WHERE status IN ('PENDING','SENT');

-- Lo que el banco dice que paga por un lote. La última carga es la que vale.
CREATE TABLE billing_settlement (
    tenant_id   uuid NOT NULL,
    batch_id    uuid NOT NULL,
    rows        jsonb NOT NULL,
    uploaded_by text NOT NULL,
    uploaded_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, batch_id),
    FOREIGN KEY (tenant_id, batch_id) REFERENCES billing_batch (tenant_id, id)
);

ALTER TABLE billing_batch ADD COLUMN overdue_told boolean NOT NULL DEFAULT false;
CREATE INDEX billing_batch_due ON billing_batch (due_on) WHERE status = 'INVOICED' AND NOT overdue_told;

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['invoicing_account','contract_billing','electronic_document','billing_settlement'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Solo devuelven identificadores de espacios. Las políticas valen únicamente para el rol propietario, con el que la aplicación nunca se conecta.
CREATE POLICY schedule_owner ON electronic_document FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY schedule_owner ON billing_batch FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_electronic_documents() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM electronic_document WHERE status IN ('PENDING','SENT') AND next_attempt_at <= now() $$;
CREATE FUNCTION tenants_with_overdue_batches() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM billing_batch WHERE status = 'INVOICED' AND NOT overdue_told AND due_on <= current_date $$;
REVOKE ALL ON FUNCTION tenants_with_electronic_documents(), tenants_with_overdue_batches() FROM PUBLIC;
