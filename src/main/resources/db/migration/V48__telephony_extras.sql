-- Telefonía: hablar con un compañero durante la llamada, buzón de voz, contestadores, cifrado con el carrier y qué se elige en los menús.

-- HELPING = habla con un compañero: en su llamada, consultado o de a tres, o entre ellos dos. partner_id = ese compañero.
ALTER TABLE contact_agent DROP CONSTRAINT contact_agent_state_check;
ALTER TABLE contact_agent
    ADD COLUMN partner_id uuid,
    ADD CONSTRAINT contact_agent_state_check CHECK (state IN ('OFFLINE','AVAILABLE','RINGING','ON_CALL','WRAP_UP','PAUSED','HELPING')),
    ADD CHECK ((state = 'HELPING') = (partner_id IS NOT NULL)),
    ADD CHECK (partner_id <> member_id),
    ADD FOREIGN KEY (tenant_id, partner_id) REFERENCES member (tenant_id, id);
CREATE UNIQUE INDEX contact_agent_partner ON contact_agent (tenant_id, partner_id) WHERE partner_id IS NOT NULL;

ALTER TABLE contact_campaign
    ADD COLUMN hourly_limit    int CHECK (hourly_limit BETWEEN 1 AND 100000),
    ADD COLUMN detect_machines boolean NOT NULL DEFAULT false;

ALTER TABLE telecom_trunk DROP CONSTRAINT telecom_trunk_transport_check;
ALTER TABLE telecom_trunk
    ADD COLUMN secure_audio boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT telecom_trunk_transport_check CHECK (transport IN ('UDP','TCP','TLS')),
    ADD CHECK (NOT secure_audio OR transport = 'TLS');

-- Tras el audio de cierre, quien llama puede dejar un mensaje.
ALTER TABLE telecom_number
    ADD COLUMN voicemail boolean NOT NULL DEFAULT false,
    ADD CHECK (NOT voicemail OR closed_audio_id IS NOT NULL);

-- helper_id = compañero que ayuda; joined = hablan los tres. machine = sonó el pitido de un contestador.
ALTER TABLE telecom_call DROP CONSTRAINT telecom_call_stage_check;
ALTER TABLE telecom_call
    ADD CONSTRAINT telecom_call_stage_check CHECK (stage IN ('MENU','MESSAGE','CLOSED','VOICEMAIL')),
    ADD COLUMN helper_id       uuid,
    ADD COLUMN joined          boolean NOT NULL DEFAULT false,
    ADD COLUMN detect_machines boolean NOT NULL DEFAULT false,
    ADD COLUMN machine         boolean NOT NULL DEFAULT false,
    ADD CHECK (NOT joined OR helper_id IS NOT NULL),
    ADD FOREIGN KEY (tenant_id, helper_id) REFERENCES member (tenant_id, id);

-- Una fila por cada vez que alguien sale de un menú. key vacía = no marcó nada válido.
CREATE TABLE telecom_menu_choice (
    tenant_id uuid NOT NULL,
    call_id   uuid NOT NULL,
    step      int NOT NULL,
    menu_id   uuid NOT NULL,
    key       text,
    at        timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, call_id, step),
    FOREIGN KEY (tenant_id, call_id) REFERENCES telecom_call (tenant_id, id),
    FOREIGN KEY (tenant_id, menu_id) REFERENCES telecom_menu (tenant_id, id)
);
CREATE INDEX telecom_menu_choice_report ON telecom_menu_choice (tenant_id, menu_id, at);

-- seconds vacío = todavía graba, o colgó sin hablar. El archivo se borra con el mismo plazo que las grabaciones.
CREATE TABLE telecom_voicemail (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL,
    institution_id uuid,
    call_id        uuid NOT NULL,
    phone          text NOT NULL,
    own_number     text NOT NULL,
    file           text NOT NULL,
    created_at     timestamptz NOT NULL,
    seconds        int,
    attended_at    timestamptz,
    attended_by    text,
    note           text,
    deleted_at     timestamptz,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, file),
    -- Se comprueba al final: la llamada se guarda después de decidir qué oye.
    FOREIGN KEY (tenant_id, call_id) REFERENCES telecom_call (tenant_id, id) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    CHECK ((attended_at IS NULL) = (attended_by IS NULL))
);
CREATE INDEX telecom_voicemail_list ON telecom_voicemail (tenant_id, created_at DESC) WHERE seconds IS NOT NULL;

DO $$
DECLARE t text;
BEGIN
    EXECUTE 'CREATE TRIGGER telecom_menu_choice_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON telecom_menu_choice FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()';
    FOREACH t IN ARRAY ARRAY['telecom_menu_choice','telecom_voicemail'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;
CREATE POLICY voice_owner ON telecom_voicemail FOR SELECT TO CURRENT_USER USING (true);

CREATE OR REPLACE FUNCTION voice_tenants(work text) RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$
    SELECT tenant_id FROM telecom_trunk WHERE work = 'TRUNKS' AND active
    UNION SELECT tenant_id FROM telecom_line WHERE work = 'OPEN'
    UNION SELECT tenant_id FROM telecom_call WHERE work = 'OPEN' AND status <> 'ENDED'
    UNION SELECT tenant_id FROM contact_campaign WHERE work = 'DIALER' AND status = 'ACTIVE' AND direction = 'OUTBOUND' AND strategy IN ('POWER','PREDICTIVE')
    UNION SELECT tenant_id FROM telecom_recording WHERE work = 'RECORDINGS' AND deleted_at IS NULL
    UNION SELECT tenant_id FROM telecom_voicemail WHERE work = 'RECORDINGS' AND deleted_at IS NULL
$$;
