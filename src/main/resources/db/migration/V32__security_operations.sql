-- Alertas e incidentes de seguridad.

-- Lo mismo repetido suma en la alerta abierta en lugar de crear otra.
CREATE TABLE security_alert (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL REFERENCES tenant,
    kind       text NOT NULL,
    subject    text NOT NULL,
    severity   text NOT NULL CHECK (severity IN ('INFO','WARNING','CRITICAL')),
    title      text NOT NULL,
    detail     text,
    first_at   timestamptz NOT NULL,
    last_at    timestamptz NOT NULL,
    times      int NOT NULL DEFAULT 1,
    closed_at  timestamptz,
    closed_by  text,
    note       text,
    incident_id uuid,
    UNIQUE (tenant_id, id),
    CHECK ((closed_at IS NULL) = (closed_by IS NULL))
);
CREATE UNIQUE INDEX security_alert_open ON security_alert (tenant_id, kind, subject) WHERE closed_at IS NULL;
CREATE INDEX security_alert_recent ON security_alert (tenant_id, last_at DESC);

-- known_at: cuándo se supo de una vulneración de datos personales; desde ahí cuentan los plazos de la LOPDP.
CREATE TABLE security_incident (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    number         int NOT NULL,
    title          text NOT NULL,
    description    text NOT NULL,
    severity       text NOT NULL CHECK (severity IN ('LOW','MEDIUM','HIGH','CRITICAL')),
    status         text NOT NULL CHECK (status IN ('OPEN','CONTAINED','CLOSED')),
    occurred_at    timestamptz,
    known_at       timestamptz NOT NULL,
    personal_data  boolean NOT NULL,
    risk_to_people boolean NOT NULL,
    affected       int,
    authority_notified_at timestamptz,
    people_notified_at    timestamptz,
    owner_id       uuid,
    opened_by      text NOT NULL,
    opened_at      timestamptz NOT NULL,
    closed_at      timestamptz,
    root_cause     text,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, number),
    FOREIGN KEY (tenant_id, owner_id) REFERENCES member (tenant_id, id),
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    CHECK (status <> 'CLOSED' OR root_cause IS NOT NULL),
    CHECK (personal_data OR NOT risk_to_people)
);
ALTER TABLE security_alert ADD FOREIGN KEY (tenant_id, incident_id) REFERENCES security_incident (tenant_id, id);
CREATE TABLE security_incident_entry (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    incident_id uuid NOT NULL,
    at          timestamptz NOT NULL,
    by          text NOT NULL,
    text        text NOT NULL,
    FOREIGN KEY (tenant_id, incident_id) REFERENCES security_incident (tenant_id, id)
);
CREATE INDEX security_incident_entry_incident ON security_incident_entry (tenant_id, incident_id, id);
CREATE TRIGGER security_incident_entry_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON security_incident_entry FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();
CREATE TRIGGER security_incident_closed BEFORE UPDATE OR DELETE ON security_incident FOR EACH ROW EXECUTE FUNCTION reject_closed_record('closed_at');

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['security_alert','security_incident','security_incident_entry'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Quien acumula rechazos en poco tiempo está probando a qué puede llegar. Recorre todos los espacios, así que solo devuelve la cuenta.
CREATE INDEX audit_event_denied ON audit_event (occurred_at) WHERE outcome = 'DENIED';
CREATE POLICY audit_watch ON audit_event FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION frequent_denials(since timestamptz, threshold int) RETURNS TABLE (tenant_id uuid, actor_id uuid, actor_email text, times int) LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT a.tenant_id, a.actor_id, max(a.actor_email), count(*)::int FROM audit_event a WHERE a.outcome = 'DENIED' AND a.occurred_at >= since GROUP BY a.tenant_id, a.actor_id HAVING count(*) >= threshold $$;
REVOKE ALL ON FUNCTION frequent_denials(timestamptz, int) FROM PUBLIC;
