-- Gestión de bloqueos: quién tiene reservado qué, hasta cuándo y por qué. Son reservas de trabajo, no sustituyen a las transacciones ni a las versiones.

CREATE SEQUENCE lock_fence;

-- fence crece con cada adquisición: quien perdió su bloqueo sin enterarse presenta un número viejo y se le rechaza.
CREATE TABLE resource_lock (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL REFERENCES tenant,
    kind        text NOT NULL CHECK (kind IN ('RECORD','OPERATION','CAMPAIGN','IMPORT','RECONCILIATION','USER','RESOURCE','DISTRIBUTED')),
    type        text NOT NULL,
    resource_id text NOT NULL,
    label       text NOT NULL,
    service     text NOT NULL,
    process     text NOT NULL,
    member_id   uuid,
    requester   text NOT NULL,
    reason      text NOT NULL,
    fence       bigint NOT NULL DEFAULT nextval('lock_fence'),
    acquired_at timestamptz NOT NULL,
    expires_at  timestamptz NOT NULL,
    renewals    int NOT NULL DEFAULT 0,
    status      text NOT NULL DEFAULT 'HELD' CHECK (status IN ('HELD','RELEASED','EXPIRED','FORCED')),
    ended_at    timestamptz,
    ended_by    text,
    end_reason  text,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    UNIQUE (tenant_id, id),
    CHECK ((status = 'HELD') = (ended_at IS NULL)),
    CHECK ((kind = 'DISTRIBUTED') = (member_id IS NULL))
);
-- La garantía de que un recurso tiene un solo dueño.
CREATE UNIQUE INDEX resource_lock_held ON resource_lock (tenant_id, type, resource_id) WHERE status = 'HELD';
CREATE INDEX resource_lock_expiring ON resource_lock (expires_at) WHERE status = 'HELD';
CREATE INDEX resource_lock_recent ON resource_lock (tenant_id, acquired_at DESC);

CREATE TABLE lock_event (
    id        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id uuid NOT NULL,
    lock_id   uuid NOT NULL,
    action    text NOT NULL CHECK (action IN ('ACQUIRED','RENEWED','RELEASED','EXPIRED','FORCED')),
    at        timestamptz NOT NULL,
    by        text NOT NULL,
    detail    text,
    FOREIGN KEY (tenant_id, lock_id) REFERENCES resource_lock (tenant_id, id)
);
CREATE INDEX lock_event_lock ON lock_event (tenant_id, lock_id, id);
CREATE TRIGGER lock_event_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON lock_event FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();
-- Un bloqueo terminado es historia.
CREATE FUNCTION reject_ended_lock() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'HELD' THEN RAISE EXCEPTION 'el bloqueo ya terminó' USING ERRCODE = '55000'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER resource_lock_ended BEFORE UPDATE ON resource_lock FOR EACH ROW EXECUTE FUNCTION reject_ended_lock();

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['resource_lock','lock_event'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- La vigilancia recorre todos los espacios: solo sabe en cuáles hay algo caducado.
CREATE POLICY lock_owner ON resource_lock FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_expired_locks() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM resource_lock WHERE status = 'HELD' AND expires_at <= now() $$;
REVOKE ALL ON FUNCTION tenants_with_expired_locks() FROM PUBLIC;
