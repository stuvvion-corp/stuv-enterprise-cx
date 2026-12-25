-- Contact Center: metas de campaña, motivo propio en la tipificación y formularios al cerrar una conversación.
ALTER TABLE contact_campaign ADD COLUMN goal_total int CHECK (goal_total BETWEEN 1 AND 10000000), ADD COLUMN goal_daily int CHECK (goal_daily BETWEEN 1 AND 1000000);
ALTER TABLE disposition ADD COLUMN asks_reason boolean NOT NULL DEFAULT false;
ALTER TABLE interaction ADD COLUMN close_reason text;
ALTER TABLE conversation ADD COLUMN close_reason text, ADD COLUMN form_id uuid, ADD COLUMN form_version bigint, ADD COLUMN answers jsonb,
    ADD FOREIGN KEY (tenant_id, form_id) REFERENCES contact_form (tenant_id, id);
CREATE INDEX interaction_success ON interaction (tenant_id, campaign_id, closed_at) WHERE result = 'SUCCESS';

-- Back office. rejected_sale_id: la venta de la que una persona separó la operación; los archivos del banco no la vuelven a unir solos.
ALTER TABLE bank_operation ADD COLUMN rejected_sale_id uuid, ADD FOREIGN KEY (tenant_id, rejected_sale_id) REFERENCES sale (tenant_id, id);

-- Un caso resuelto solo admite un cambio: volver a abrirse. Lo que se respondió queda en su historial, que no se puede tocar.
ALTER TABLE service_case ADD COLUMN reopened int NOT NULL DEFAULT 0;
CREATE FUNCTION protect_closed_case() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'service_case cannot be deleted'; END IF;
    IF OLD.closed_at IS NOT NULL AND NOT (NEW.closed_at IS NULL AND NEW.reopened = OLD.reopened + 1
        AND to_jsonb(NEW) - ARRAY['closed_at','closed_by','resolution','reopened','work_item_id'] = to_jsonb(OLD) - ARRAY['closed_at','closed_by','resolution','reopened','work_item_id']) THEN
        RAISE EXCEPTION 'service_case is append-only once closed';
    END IF;
    RETURN NEW;
END $$;
DROP TRIGGER service_case_history ON service_case;
CREATE TRIGGER service_case_history BEFORE UPDATE OR DELETE ON service_case FOR EACH ROW EXECUTE FUNCTION protect_closed_case();

-- Una conciliación abierta por error se descarta; una cerrada no se toca.
CREATE FUNCTION protect_closed_reconciliation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.closed_at IS NOT NULL THEN RAISE EXCEPTION 'reconciliation is append-only once closed'; END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END $$;
DROP TRIGGER reconciliation_history ON reconciliation;
CREATE TRIGGER reconciliation_history BEFORE UPDATE OR DELETE ON reconciliation FOR EACH ROW EXECUTE FUNCTION protect_closed_reconciliation();

-- Ingesta. SFTP_PULL: CX entra al servidor SFTP del banco y se lleva los archivos.
ALTER TABLE intake_channel DROP CONSTRAINT intake_channel_kind_check, ADD CONSTRAINT intake_channel_kind_check CHECK (kind IN ('API','SFTP','EMAIL','SFTP_PULL'));
ALTER TABLE import_batch DROP CONSTRAINT import_batch_channel_check, ADD CONSTRAINT import_batch_channel_check CHECK (channel IN ('WEB','API','SFTP','EMAIL','SFTP_PULL'));
CREATE TABLE intake_fetched (
    tenant_id   uuid NOT NULL,
    channel_id  uuid NOT NULL,
    name        text NOT NULL,
    size        bigint NOT NULL,
    modified_at timestamptz NOT NULL,
    fetched_at  timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, channel_id, name, size, modified_at),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES intake_channel (tenant_id, id)
);
ALTER TABLE intake_fetched ENABLE ROW LEVEL SECURITY;
ALTER TABLE intake_fetched FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON intake_fetched USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant());
CREATE OR REPLACE FUNCTION ingestion_tenants(work text) RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$
    SELECT tenant_id FROM import_batch WHERE work = 'BATCHES' AND status IN ('RECEIVED','VALIDATING','APPLYING') AND (lease_until IS NULL OR lease_until < now())
    UNION SELECT tenant_id FROM intake_channel WHERE kind = CASE work WHEN 'MAIL' THEN 'EMAIL' WHEN 'PULL' THEN 'SFTP_PULL' END AND active AND secret IS NOT NULL AND next_poll_at <= now()
$$;
