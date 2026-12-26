-- Claves de API, aprobación de cambios de acceso, empresas autorizadas desde la aplicación y reportes a medida.

-- Una clave actúa como una persona técnica: tiene roles e instituciones, y se suspende igual.
ALTER TABLE member ADD COLUMN machine boolean NOT NULL DEFAULT false;

CREATE TABLE api_key (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL,
    member_id    uuid NOT NULL,
    name         text NOT NULL,
    hash         bytea NOT NULL UNIQUE,
    hint         text NOT NULL,
    created_by   text NOT NULL,
    created_at   timestamptz NOT NULL,
    expires_at   timestamptz NOT NULL,
    last_used_at timestamptz,
    revoked_at   timestamptz,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX api_key_list ON api_key (tenant_id, created_at DESC);

-- before y after: roles de una persona o permisos de un rol.
CREATE TABLE access_change (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL REFERENCES tenant,
    kind            text NOT NULL CHECK (kind IN ('MEMBER_ROLES','ROLE')),
    target_id       uuid NOT NULL,
    target_name     text NOT NULL,
    before          jsonb NOT NULL,
    after           jsonb NOT NULL,
    base_version    bigint NOT NULL,
    status          text NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','WITHDRAWN')),
    requested_by    uuid NOT NULL,
    requested_email text NOT NULL,
    requested_at    timestamptz NOT NULL,
    decided_email   text,
    decided_at      timestamptz,
    note            text,
    FOREIGN KEY (tenant_id, requested_by) REFERENCES member (tenant_id, id),
    CHECK ((status = 'PENDING') = (decided_at IS NULL))
);
CREATE UNIQUE INDEX access_change_once ON access_change (tenant_id, target_id) WHERE status = 'PENDING';

-- tenant_id es la organización de Management a la que se le permite crear su espacio.
CREATE TABLE tenant_access (
    tenant_id  uuid PRIMARY KEY,
    name       text NOT NULL,
    granted_by text NOT NULL,
    granted_at timestamptz NOT NULL,
    revoked_at timestamptz
);

CREATE TABLE saved_report (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL,
    owner_id   uuid NOT NULL,
    name       text NOT NULL,
    shared     boolean NOT NULL,
    plan       jsonb NOT NULL,
    created_at timestamptz NOT NULL,
    version    bigint NOT NULL DEFAULT 1,
    FOREIGN KEY (tenant_id, owner_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX saved_report_list ON saved_report (tenant_id, lower(name));

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['api_key','access_change','tenant_access','saved_report'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Antes de saber de qué espacio es una petición solo se tiene la clave.
CREATE POLICY key_owner ON api_key TO CURRENT_USER USING (true) WITH CHECK (true);
CREATE POLICY key_owner ON member FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION api_key_identity(key_hash bytea) RETURNS TABLE (tenant uuid, subject uuid) LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE k api_key;
BEGIN
    SELECT * INTO k FROM api_key WHERE hash = key_hash AND revoked_at IS NULL AND expires_at > now();
    IF NOT FOUND THEN RETURN; END IF;
    IF k.last_used_at IS NULL OR k.last_used_at < now() - interval '1 minute' THEN UPDATE api_key SET last_used_at = now() WHERE id = k.id; END IF;
    RETURN QUERY SELECT m.tenant_id, m.subject FROM member m WHERE m.tenant_id = k.tenant_id AND m.id = k.member_id;
END $$;

-- Las empresas las autoriza la organización que opera CX, que no ve nada más de ellas.
CREATE POLICY access_owner ON tenant_access TO CURRENT_USER USING (true) WITH CHECK (true);
CREATE POLICY access_owner ON tenant FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenant_access_list() RETURNS TABLE (id uuid, name text, granted_by text, granted_at timestamptz, revoked_at timestamptz, provisioned_at timestamptz)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT a.tenant_id, a.name, a.granted_by, a.granted_at, a.revoked_at, t.created_at FROM tenant_access a LEFT JOIN tenant t ON t.id = a.tenant_id $$;
CREATE FUNCTION tenant_access_set(organization uuid, label text, by_email text, allowed boolean) RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS $$
    INSERT INTO tenant_access (tenant_id, name, granted_by, granted_at, revoked_at) VALUES (organization, label, by_email, now(), CASE WHEN allowed THEN NULL ELSE now() END)
    ON CONFLICT (tenant_id) DO UPDATE SET name = EXCLUDED.name, granted_by = EXCLUDED.granted_by, granted_at = EXCLUDED.granted_at, revoked_at = EXCLUDED.revoked_at
$$;
REVOKE ALL ON FUNCTION api_key_identity(bytea), tenant_access_list(), tenant_access_set(uuid, text, text, boolean) FROM PUBLIC;
