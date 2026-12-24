-- Menús de voz, horarios de atención por número y los audios que oye quien llama.

-- El contenido vive aquí y se copia a la carpeta del nodo de voz cuando hace falta: así entra en la copia de seguridad de la base.
CREATE TABLE telecom_audio (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL REFERENCES tenant,
    name       text NOT NULL,
    seconds    int NOT NULL CHECK (seconds BETWEEN 1 AND 180),
    content    bytea NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX telecom_audio_name ON telecom_audio (tenant_id, lower(name));
-- El audio ya viene sin comprimir y no gana nada al pasar por la compresión de la base.
ALTER TABLE telecom_audio ALTER COLUMN content SET STORAGE EXTERNAL;

-- plan: igual que en telecom_config_version. Los identificadores que contiene los comprueba la aplicación y nada de ello se borra.
CREATE TABLE telecom_menu (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    active    boolean NOT NULL,
    plan      jsonb NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX telecom_menu_name ON telecom_menu (tenant_id, lower(name));
CREATE TABLE telecom_schedule (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    active    boolean NOT NULL,
    plan      jsonb NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX telecom_schedule_name ON telecom_schedule (tenant_id, lower(name));

ALTER TABLE telecom_number
    ADD COLUMN menu_id         uuid,
    ADD COLUMN schedule_id     uuid,
    ADD COLUMN closed_audio_id uuid,
    ADD FOREIGN KEY (tenant_id, menu_id) REFERENCES telecom_menu (tenant_id, id),
    ADD FOREIGN KEY (tenant_id, schedule_id) REFERENCES telecom_schedule (tenant_id, id),
    ADD FOREIGN KEY (tenant_id, closed_audio_id) REFERENCES telecom_audio (tenant_id, id),
    ADD CHECK (campaign_id IS NULL OR menu_id IS NULL);

-- stage = dónde está quien llamó antes de llegar a una cola. steps = menús por los que pasó.
ALTER TABLE telecom_call
    ADD COLUMN stage   text CHECK (stage IN ('MENU','MESSAGE','CLOSED')),
    ADD COLUMN menu_id uuid,
    ADD COLUMN steps   int NOT NULL DEFAULT 0,
    ADD FOREIGN KEY (tenant_id, menu_id) REFERENCES telecom_menu (tenant_id, id);

ALTER TABLE telecom_config_version DROP CONSTRAINT telecom_config_version_kind_check;
ALTER TABLE telecom_config_version ADD CONSTRAINT telecom_config_version_kind_check CHECK (kind IN ('CARRIER','TRUNK','NUMBER','ROUTE','MENU','SCHEDULE'));

DO $$
DECLARE t text;
BEGIN
    EXECUTE 'CREATE TRIGGER telecom_audio_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON telecom_audio FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change()';
    FOREACH t IN ARRAY ARRAY['telecom_audio','telecom_menu','telecom_schedule'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;
