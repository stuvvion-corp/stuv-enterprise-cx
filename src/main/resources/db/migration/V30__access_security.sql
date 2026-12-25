-- Seguridad del acceso: verificación en dos pasos, reglas por atributos e inicio de sesión con el proveedor de cada empresa.

-- ---- Verificación en dos pasos ----
-- secret va cifrado con la clave del servidor. pending = se está activando y todavía no se ha demostrado que la aplicación genera los códigos.
-- last_step: último periodo usado; un código no sirve dos veces.
CREATE TABLE member_second_step (
    tenant_id    uuid NOT NULL,
    member_id    uuid NOT NULL,
    secret       bytea,
    pending      bytea,
    confirmed_at timestamptz,
    last_step    bigint NOT NULL DEFAULT 0,
    failures     int NOT NULL DEFAULT 0,
    locked_until timestamptz,
    PRIMARY KEY (tenant_id, member_id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    CHECK ((secret IS NULL) = (confirmed_at IS NULL))
);
-- Solo la huella. Cada uno sirve una vez.
CREATE TABLE member_recovery_code (
    tenant_id uuid NOT NULL,
    member_id uuid NOT NULL,
    hash      text NOT NULL,
    PRIMARY KEY (tenant_id, member_id, hash),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
-- Sesiones que ya pasaron el segundo paso. session = huella del identificador de la sesión.
CREATE TABLE session_proof (
    tenant_id   uuid NOT NULL,
    member_id   uuid NOT NULL,
    session     text NOT NULL,
    verified_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, member_id, session),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);

-- ---- Reglas de acceso ----
-- Un permiso cubierto por una regla solo vale mientras se cumplen todas sus condiciones. No conceden nada: solo restringen.
CREATE TABLE access_rule (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    plan      jsonb NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX access_rule_name ON access_rule (tenant_id, lower(name));

-- ---- Inicio de sesión con el proveedor de la empresa (OpenID Connect) ----
-- code es lo que escribe la persona para que CX sepa a qué empresa pertenece: único en toda la plataforma.
CREATE TABLE sso_provider (
    tenant_id uuid PRIMARY KEY REFERENCES tenant,
    code      text NOT NULL UNIQUE CHECK (code ~ '^[a-z0-9]([a-z0-9-]{1,38}[a-z0-9])$'),
    plan      jsonb NOT NULL,
    secret    bytea NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1
);
CREATE TABLE security_config_version (
    tenant_id  uuid NOT NULL REFERENCES tenant,
    entity_id  uuid NOT NULL,
    version    bigint NOT NULL,
    kind       text NOT NULL CHECK (kind IN ('RULE','SSO')),
    plan       jsonb NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, entity_id, version)
);
-- Quién es cada persona para el proveedor. Se fija la primera vez que entra: después, su correo ya no decide nada.
CREATE TABLE sso_identity (
    tenant_id uuid NOT NULL,
    issuer    text NOT NULL,
    subject   text NOT NULL,
    member_id uuid NOT NULL,
    linked_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, issuer, subject),
    UNIQUE (tenant_id, issuer, member_id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
-- Una entrada en curso. Dura minutos y se borra al usarla. De state y del código para la aplicación solo se guarda la huella.
CREATE TABLE sso_login (
    state_hash     text PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    nonce          text NOT NULL,
    verifier       text NOT NULL,
    challenge      text NOT NULL,
    return_to      text NOT NULL,
    expires_at     timestamptz NOT NULL,
    ticket_hash    text UNIQUE,
    member_id      uuid,
    strong         boolean NOT NULL DEFAULT false,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    CHECK ((ticket_hash IS NULL) = (member_id IS NULL))
);
CREATE TABLE sso_session (
    id           uuid PRIMARY KEY,
    tenant_id    uuid NOT NULL,
    member_id    uuid NOT NULL,
    strong       boolean NOT NULL,
    refresh_hash text NOT NULL UNIQUE,
    previous_hash text,
    created_at   timestamptz NOT NULL,
    expires_at   timestamptz NOT NULL,
    revoked_at   timestamptz,
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX sso_session_member ON sso_session (tenant_id, member_id) WHERE revoked_at IS NULL;
CREATE INDEX sso_session_previous ON sso_session (tenant_id, previous_hash) WHERE previous_hash IS NOT NULL;

-- true = subject lo puso CX al entrar con el proveedor de la empresa: la persona todavía no ha entrado con una cuenta STUVVION.
ALTER TABLE member ADD COLUMN company_subject boolean NOT NULL DEFAULT false;

DO $$
DECLARE t text;
BEGIN
    EXECUTE 'CREATE TRIGGER security_config_version_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON security_config_version FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()';
    FOREACH t IN ARRAY ARRAY['member_second_step','member_recovery_code','session_proof','access_rule','sso_provider','security_config_version','sso_identity','sso_login','sso_session'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- Quien va a entrar todavía no tiene sesión: esta función solo dice a qué espacio pertenece un código en uso.
CREATE POLICY sso_owner ON sso_provider FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION sso_tenant(wanted text) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM sso_provider WHERE code = wanted AND active $$;
REVOKE ALL ON FUNCTION sso_tenant(text) FROM PUBLIC;
