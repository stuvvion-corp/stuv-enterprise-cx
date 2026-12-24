-- Fase 2: aprobación de cambios de configuración y responsables de las unidades.

ALTER TABLE org_unit ADD leader_id uuid;
ALTER TABLE org_unit ADD FOREIGN KEY (tenant_id, leader_id) REFERENCES member (tenant_id, id);

ALTER TABLE setting_version ADD approved_by text;

CREATE TABLE config_change (
    id                 uuid PRIMARY KEY,
    tenant_id          uuid NOT NULL REFERENCES tenant,
    key                text NOT NULL,
    value              jsonb NOT NULL,
    base_version       int NOT NULL,
    restored_from      int,
    status             text NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','WITHDRAWN')),
    requested_by       uuid NOT NULL,
    requested_by_email text NOT NULL,
    requested_at       timestamptz NOT NULL,
    decided_by_email   text,
    decided_at         timestamptz,
    note               text,
    FOREIGN KEY (tenant_id, requested_by) REFERENCES member (tenant_id, id)
);
CREATE UNIQUE INDEX config_change_one_pending ON config_change (tenant_id, key) WHERE status = 'PENDING';
CREATE INDEX config_change_list ON config_change (tenant_id, requested_at DESC);

-- Una solicitud resuelta es historia: no se reescribe ni se borra.
CREATE FUNCTION reject_decided_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'config_change is append-only once decided';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER config_change_history BEFORE UPDATE OR DELETE ON config_change FOR EACH ROW EXECUTE FUNCTION reject_decided_change();

ALTER TABLE config_change ENABLE ROW LEVEL SECURITY;
ALTER TABLE config_change FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON config_change USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant());
