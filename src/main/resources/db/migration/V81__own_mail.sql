-- Correo propio de cada espacio: por él salen sus invitaciones y avisos, y lo que escribe por sus canales de correo.

CREATE TABLE mail_account (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    -- null = de todo el espacio.
    institution_id uuid,
    kind           text NOT NULL CHECK (kind IN ('MICROSOFT','OUTLOOK','SMTP')),
    address        text NOT NULL,
    name           text,
    username       text,
    smtp_host      text,
    smtp_port      int,
    imap_host      text,
    imap_port      int,
    -- También se lee lo que llega.
    reads          boolean NOT NULL,
    -- Por ella salen las invitaciones y los avisos al equipo.
    main           boolean NOT NULL,
    -- Contraseña, o la clave de renovación que dio Microsoft.
    secret         bytea NOT NULL,
    renewed_at     timestamptz NOT NULL,
    -- true = Microsoft ya no acepta la clave: hay que volver a entrar.
    expired        boolean NOT NULL DEFAULT false,
    problem        text,
    failing_since  timestamptz,
    last_ok_at     timestamptz,
    created_by     text NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, address),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    CHECK (NOT main OR institution_id IS NULL),
    CHECK ((kind = 'SMTP') = (smtp_host IS NOT NULL AND smtp_port IS NOT NULL)),
    CHECK ((imap_host IS NULL) = (imap_port IS NULL))
);
CREATE UNIQUE INDEX mail_account_main ON mail_account (tenant_id) WHERE main;
ALTER TABLE mail_account ENABLE ROW LEVEL SECURITY;
ALTER TABLE mail_account FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON mail_account USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant());

-- Una conexión con Microsoft a medias: desde que se abre su página hasta que la persona escribe en CX el código que ve al volver.
CREATE TABLE mail_link (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    member_id      uuid NOT NULL,
    kind           text NOT NULL CHECK (kind IN ('MICROSOFT','OUTLOOK')),
    institution_id uuid,
    reads          boolean NOT NULL,
    main           boolean NOT NULL,
    -- La cuenta que se vuelve a conectar.
    account_id     uuid,
    state_hash     text NOT NULL,
    verifier       text NOT NULL,
    expires_at     timestamptz NOT NULL,
    address        text,
    name           text,
    secret         bytea,
    code_hash      text,
    attempts       int NOT NULL DEFAULT 0,
    UNIQUE (tenant_id, state_hash),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
ALTER TABLE mail_link ENABLE ROW LEVEL SECURITY;
ALTER TABLE mail_link FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON mail_link USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant());

CREATE POLICY schedule_owner ON mail_account FOR SELECT TO CURRENT_USER USING (true);
-- La clave de Microsoft caduca a los 90 días sin usarse: se renueva antes. Solo devuelve identificadores de espacios.
CREATE FUNCTION tenants_with_stale_mail() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM mail_account WHERE kind <> 'SMTP' AND NOT expired AND renewed_at < now() - interval '7 days' $$;
REVOKE ALL ON FUNCTION tenants_with_stale_mail() FROM PUBLIC;
