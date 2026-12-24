-- Núcleo de la plataforma. Toda fila pertenece a un tenant (el org_id de Management) y PostgreSQL lo hace cumplir con RLS.
-- Las claves foráneas incluyen tenant_id: una fila no puede referirse a otra de un tenant distinto aunque el código falle.

CREATE TABLE tenant (
    id         uuid PRIMARY KEY,
    name       text NOT NULL,
    created_at timestamptz NOT NULL
);

-- La persona y su contraseña viven en Management. Aquí solo su pertenencia a CX; subject se conoce al activarse.
CREATE TABLE member (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL REFERENCES tenant,
    email        text NOT NULL CHECK (email = lower(email)),
    display_name text NOT NULL,
    subject      uuid,
    status       text NOT NULL CHECK (status IN ('INVITED','ACTIVE','SUSPENDED')),
    created_at   timestamptz NOT NULL,
    activated_at timestamptz,
    version      bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, email),
    UNIQUE (tenant_id, subject),
    CHECK (status <> 'ACTIVE' OR subject IS NOT NULL)
);

-- system = rol Administrador: tiene siempre todos los permisos del catálogo, incluidos los que se añadan después.
CREATE TABLE role (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL REFERENCES tenant,
    name        text NOT NULL,
    description text NOT NULL,
    system      boolean NOT NULL,
    permissions text[] NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX role_name ON role (tenant_id, lower(name));
CREATE UNIQUE INDEX role_one_system ON role (tenant_id) WHERE system;

CREATE TABLE member_role (
    tenant_id uuid NOT NULL,
    member_id uuid NOT NULL,
    role_id   uuid NOT NULL,
    PRIMARY KEY (tenant_id, member_id, role_id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    FOREIGN KEY (tenant_id, role_id) REFERENCES role (tenant_id, id)
);
CREATE INDEX member_role_role ON member_role (tenant_id, role_id);

CREATE TABLE org_unit (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    parent_id uuid,
    kind      text NOT NULL CHECK (kind IN ('BUSINESS_UNIT','DEPARTMENT','TEAM')),
    name      text NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES org_unit (tenant_id, id)
);
CREATE UNIQUE INDEX org_unit_name ON org_unit (tenant_id, parent_id, lower(name)) NULLS NOT DISTINCT;

CREATE TABLE org_unit_member (
    tenant_id uuid NOT NULL,
    unit_id   uuid NOT NULL,
    member_id uuid NOT NULL,
    PRIMARY KEY (tenant_id, unit_id, member_id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES org_unit (tenant_id, id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX org_unit_member_member ON org_unit_member (tenant_id, member_id);

-- Bancos y otras empresas para las que trabaja el tenant.
CREATE TABLE institution (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    code      text NOT NULL CHECK (code ~ '^[A-Z0-9_-]{2,30}$'),
    name      text NOT NULL,
    kind      text NOT NULL CHECK (kind IN ('BANK','COOPERATIVE','INSURER','COMPANY','PUBLIC')),
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, code)
);

-- Cada cambio de configuración es una fila nueva. La vigente es la de mayor versión; revertir crea otra versión.
CREATE TABLE setting_version (
    tenant_id     uuid NOT NULL REFERENCES tenant,
    key           text NOT NULL,
    version       int NOT NULL CHECK (version > 0),
    value         jsonb NOT NULL,
    restored_from int,
    created_by    text NOT NULL,
    created_at    timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, key, version)
);

CREATE TABLE audit_event (
    seq            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    occurred_at    timestamptz NOT NULL,
    actor_id       uuid NOT NULL,
    actor_email    text NOT NULL,
    action         text NOT NULL,
    outcome        text NOT NULL CHECK (outcome IN ('SUCCESS','DENIED')),
    entity_type    text NOT NULL,
    entity_id      text NOT NULL,
    before         jsonb,
    after          jsonb,
    correlation_id text NOT NULL,
    FOREIGN KEY (tenant_id, actor_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX audit_event_list ON audit_event (tenant_id, seq DESC);

-- La historia no se reescribe, ni siquiera con el rol propietario.
CREATE FUNCTION reject_history_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END $$;
CREATE TRIGGER audit_event_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();
CREATE TRIGGER setting_version_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON setting_version
    FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();

-- Sin app.tenant_id fijado en la transacción, la condición es NULL y no se ve ni se escribe ninguna fila.
CREATE FUNCTION current_tenant() RETURNS uuid LANGUAGE sql STABLE AS
    $$ SELECT nullif(current_setting('app.tenant_id', true), '')::uuid $$;

ALTER TABLE tenant ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON tenant USING (id = current_tenant()) WITH CHECK (id = current_tenant());

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['member','role','member_role','org_unit','org_unit_member','institution','setting_version','audit_event'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;
