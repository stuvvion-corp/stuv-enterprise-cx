-- Fase 5: telefonía propia. Carriers, troncales, números, rutas, líneas de las personas, llamadas y grabaciones.
-- Lo configurado se versiona y no se borra, igual que en el Contact Center.

-- ---- Contact Center ----
ALTER TABLE contact_campaign
    ADD COLUMN lines_per_agent     int NOT NULL DEFAULT 1 CHECK (lines_per_agent BETWEEN 1 AND 5),
    ADD COLUMN max_abandon_percent int NOT NULL DEFAULT 3 CHECK (max_abandon_percent BETWEEN 1 AND 20),
    ADD COLUMN recorded            boolean NOT NULL DEFAULT false;

-- DIALING = se marca al cliente y todavía nadie la atiende. node = nodo propio por el que pasa la voz; vacío = teléfono externo.
ALTER TABLE interaction ADD COLUMN node text;
ALTER TABLE interaction DROP CONSTRAINT interaction_status_check;
ALTER TABLE interaction ADD CONSTRAINT interaction_status_check CHECK (status IN ('DIALING','WAITING','OFFERED','ACTIVE','WRAP_UP','CLOSED','ABANDONED','CANCELLED'));
ALTER TABLE interaction ADD CONSTRAINT interaction_dialing CHECK (status <> 'DIALING' OR (agent_id IS NULL AND node IS NOT NULL));
DROP INDEX interaction_one_per_contact;
CREATE UNIQUE INDEX interaction_one_per_contact ON interaction (tenant_id, contact_id) WHERE status IN ('DIALING','OFFERED','ACTIVE','WRAP_UP');
DROP INDEX interaction_open_customer;
CREATE INDEX interaction_open_customer ON interaction (tenant_id, customer_id) WHERE status IN ('DIALING','WAITING','OFFERED','ACTIVE','WRAP_UP');
CREATE INDEX interaction_dialing_list ON interaction (tenant_id, campaign_id) WHERE status = 'DIALING';
CREATE INDEX interaction_campaign_recent ON interaction (tenant_id, campaign_id, created_at DESC);

-- ---- Configuración ----
CREATE TABLE telecom_carrier (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    notes     text,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX telecom_carrier_name ON telecom_carrier (tenant_id, lower(name));

-- Cada extremo de un carrier es una troncal: varias del mismo carrier dan redundancia. secret va cifrada por la aplicación.
CREATE TABLE telecom_trunk (
    id            uuid PRIMARY KEY,
    tenant_id     uuid NOT NULL,
    carrier_id    uuid NOT NULL,
    name          text NOT NULL,
    host          text NOT NULL,
    port          int NOT NULL CHECK (port BETWEEN 1 AND 65535),
    transport     text NOT NULL CHECK (transport IN ('UDP','TCP','TLS')),
    domain        text,
    username      text,
    secret        bytea,
    registers     boolean NOT NULL,
    source_ips    text[] NOT NULL,
    number_format text NOT NULL CHECK (number_format IN ('E164','DIGITS','NATIONAL')),
    prefix        text,
    max_calls     int NOT NULL CHECK (max_calls BETWEEN 1 AND 10000),
    active        boolean NOT NULL,
    version       bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, carrier_id) REFERENCES telecom_carrier (tenant_id, id)
);
CREATE UNIQUE INDEX telecom_trunk_name ON telecom_trunk (tenant_id, lower(name));

-- Un número es de un solo espacio en toda la plataforma: por él se sabe a quién llaman. campaign_id = quién contesta.
CREATE TABLE telecom_number (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    phone       text NOT NULL UNIQUE,
    label       text,
    trunk_id    uuid NOT NULL,
    campaign_id uuid,
    active      boolean NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, trunk_id) REFERENCES telecom_trunk (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES contact_campaign (tenant_id, id)
);

-- prefixes: a qué destinos sirve. campaign_id vacío = cualquier campaña.
CREATE TABLE telecom_route (
    id          uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    name        text NOT NULL,
    prefixes    text[] NOT NULL,
    number_id   uuid NOT NULL,
    campaign_id uuid,
    priority    int NOT NULL CHECK (priority BETWEEN 1 AND 100),
    active      boolean NOT NULL,
    version     bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, number_id) REFERENCES telecom_number (tenant_id, id),
    FOREIGN KEY (tenant_id, campaign_id) REFERENCES contact_campaign (tenant_id, id)
);
CREATE UNIQUE INDEX telecom_route_name ON telecom_route (tenant_id, lower(name));

-- position = orden en que se intentan.
CREATE TABLE telecom_route_trunk (
    tenant_id uuid NOT NULL,
    route_id  uuid NOT NULL,
    position  int NOT NULL,
    trunk_id  uuid NOT NULL,
    PRIMARY KEY (tenant_id, route_id, position),
    UNIQUE (tenant_id, route_id, trunk_id),
    FOREIGN KEY (tenant_id, route_id) REFERENCES telecom_route (tenant_id, id),
    FOREIGN KEY (tenant_id, trunk_id) REFERENCES telecom_trunk (tenant_id, id)
);

CREATE TABLE telecom_config_version (
    tenant_id  uuid NOT NULL REFERENCES tenant,
    entity_id  uuid NOT NULL,
    version    bigint NOT NULL,
    kind       text NOT NULL CHECK (kind IN ('CARRIER','TRUNK','NUMBER','ROUTE')),
    plan       jsonb NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, entity_id, version)
);

-- ---- Salud de las troncales, vista desde cada nodo ----
CREATE TABLE telecom_trunk_health (
    tenant_id uuid NOT NULL,
    trunk_id  uuid NOT NULL,
    node      text NOT NULL,
    up        boolean NOT NULL,
    since     timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, trunk_id, node),
    FOREIGN KEY (tenant_id, trunk_id) REFERENCES telecom_trunk (tenant_id, id)
);
CREATE TABLE telecom_trunk_log (
    seq       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id uuid NOT NULL,
    trunk_id  uuid NOT NULL,
    node      text NOT NULL,
    up        boolean NOT NULL,
    at        timestamptz NOT NULL,
    FOREIGN KEY (tenant_id, trunk_id) REFERENCES telecom_trunk (tenant_id, id)
);
CREATE INDEX telecom_trunk_log_list ON telecom_trunk_log (tenant_id, seq DESC);

-- ---- Teléfonos de las personas ----
-- Credencial de un teléfono SIP propio (aparato o aplicación). La del navegador es de un solo uso y no se guarda.
CREATE TABLE telecom_device (
    tenant_id  uuid NOT NULL,
    member_id  uuid NOT NULL,
    username   text NOT NULL UNIQUE,
    secret     bytea NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, member_id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);
-- Línea abierta en este momento: por ella oye y habla en todas sus llamadas.
CREATE TABLE telecom_line (
    tenant_id uuid NOT NULL,
    member_id uuid NOT NULL,
    node      text NOT NULL,
    channel   uuid NOT NULL UNIQUE,
    since     timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, member_id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);

-- ---- Llamadas ----
-- interaction_id vacío = llamada de prueba. channel = el tramo del cliente, que cambia con cada intento.
CREATE TABLE telecom_call (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    interaction_id uuid,
    direction      text NOT NULL CHECK (direction IN ('INBOUND','OUTBOUND')),
    phone          text NOT NULL,
    own_number     text NOT NULL,
    route_id       uuid,
    node           text NOT NULL,
    channel        uuid NOT NULL,
    member_id      uuid,
    status         text NOT NULL CHECK (status IN ('DIALING','RINGING','ANSWERED','ENDED')),
    held           boolean NOT NULL DEFAULT false,
    recorded       boolean NOT NULL DEFAULT false,
    muted_recording boolean NOT NULL DEFAULT false,
    created_at     timestamptz NOT NULL,
    answered_at    timestamptz,
    ended_at       timestamptz,
    outcome        text,
    UNIQUE (tenant_id, id),
    -- Se comprueba al final de la transacción: primero se sabe si hay por dónde llamar y después se guarda la interacción.
    FOREIGN KEY (tenant_id, interaction_id) REFERENCES interaction (tenant_id, id) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (tenant_id, route_id) REFERENCES telecom_route (tenant_id, id),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id),
    CHECK ((status = 'ENDED') = (ended_at IS NOT NULL)),
    CHECK ((status = 'ENDED') = (outcome IS NOT NULL))
);
CREATE UNIQUE INDEX telecom_call_channel ON telecom_call (channel) WHERE status <> 'ENDED';
CREATE UNIQUE INDEX telecom_call_interaction ON telecom_call (tenant_id, interaction_id) WHERE status <> 'ENDED';
CREATE INDEX telecom_call_by_interaction ON telecom_call (tenant_id, interaction_id);

-- Un intento por troncal. cause y sip_status, tal como los dio el carrier.
CREATE TABLE telecom_attempt (
    channel     uuid PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    call_id     uuid NOT NULL,
    trunk_id    uuid NOT NULL,
    position    int NOT NULL,
    started_at  timestamptz NOT NULL,
    answered_at timestamptz,
    ended_at    timestamptz,
    cause       text,
    sip_status  int,
    UNIQUE (tenant_id, call_id, position),
    FOREIGN KEY (tenant_id, call_id) REFERENCES telecom_call (tenant_id, id),
    FOREIGN KEY (tenant_id, trunk_id) REFERENCES telecom_trunk (tenant_id, id)
);
CREATE INDEX telecom_attempt_open ON telecom_attempt (tenant_id, trunk_id) WHERE ended_at IS NULL;
CREATE INDEX telecom_attempt_list ON telecom_attempt (tenant_id, started_at DESC);

CREATE TABLE telecom_recording (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL,
    call_id    uuid NOT NULL,
    file       text NOT NULL,
    started_at timestamptz NOT NULL,
    seconds    int,
    deleted_at timestamptz,
    FOREIGN KEY (tenant_id, call_id) REFERENCES telecom_call (tenant_id, id)
);
CREATE INDEX telecom_recording_call ON telecom_recording (tenant_id, call_id);
CREATE INDEX telecom_recording_age ON telecom_recording (tenant_id, started_at) WHERE deleted_at IS NULL;

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['telecom_config_version','telecom_trunk_log'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE OR TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()', t || '_append_only', t);
    END LOOP;
    FOREACH t IN ARRAY ARRAY['telecom_carrier','telecom_trunk','telecom_number','telecom_route','telecom_route_trunk','telecom_config_version','telecom_trunk_health','telecom_trunk_log',
        'telecom_device','telecom_line','telecom_call','telecom_attempt','telecom_recording'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;

-- La central habla de canales, números y usuarios, no de espacios. Estas funciones dicen solo de qué espacio es cada cosa;
-- las políticas que las habilitan valen únicamente para el rol propietario, con el que la aplicación nunca se conecta.
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['telecom_number','telecom_trunk','telecom_device','telecom_line','telecom_call','telecom_recording','contact_campaign'] LOOP
        EXECUTE format('CREATE POLICY voice_owner ON %I FOR SELECT TO CURRENT_USER USING (true)', t);
    END LOOP;
END $$;
CREATE FUNCTION voice_channel_tenant(channel_id uuid) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM telecom_line WHERE channel = channel_id UNION ALL SELECT tenant_id FROM telecom_call WHERE channel = channel_id AND status <> 'ENDED' LIMIT 1 $$;
CREATE FUNCTION voice_number_tenant(number text) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM telecom_number WHERE phone = number $$;
CREATE FUNCTION voice_trunk_tenant(trunk uuid) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM telecom_trunk WHERE id = trunk $$;
CREATE FUNCTION voice_device_tenant(name text) RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT tenant_id FROM telecom_device WHERE username = name $$;
-- work: TRUNKS = tienen troncales activas; OPEN = líneas o llamadas abiertas; DIALER = campañas que marcan solas; RECORDINGS = grabaciones guardadas.
CREATE FUNCTION voice_tenants(work text) RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$
    SELECT tenant_id FROM telecom_trunk WHERE work = 'TRUNKS' AND active
    UNION SELECT tenant_id FROM telecom_line WHERE work = 'OPEN'
    UNION SELECT tenant_id FROM telecom_call WHERE work = 'OPEN' AND status <> 'ENDED'
    UNION SELECT tenant_id FROM contact_campaign WHERE work = 'DIALER' AND status = 'ACTIVE' AND direction = 'OUTBOUND' AND strategy IN ('POWER','PREDICTIVE')
    UNION SELECT tenant_id FROM telecom_recording WHERE work = 'RECORDINGS' AND deleted_at IS NULL
$$;
REVOKE ALL ON FUNCTION voice_channel_tenant(uuid), voice_number_tenant(text), voice_trunk_tenant(uuid), voice_device_tenant(text), voice_tenants(text) FROM PUBLIC;
