-- Cifrado de los archivos con datos personales: grabaciones, adjuntos y originales importados.

-- Una clave por espacio, cifrada a su vez con la del servidor. Cambiar la del servidor solo obliga a cifrar de nuevo estas filas, no los archivos.
CREATE TABLE content_key (
    tenant_id  uuid PRIMARY KEY REFERENCES tenant,
    secret     bytea NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE content_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE content_key FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON content_key USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant());

-- El nodo de voz escribe la grabación sin cifrar mientras dura la llamada; al terminar, el servidor la cifra.
ALTER TABLE telecom_recording ADD COLUMN sealed_at timestamptz;
CREATE INDEX telecom_recording_unsealed ON telecom_recording (tenant_id, started_at) WHERE sealed_at IS NULL AND deleted_at IS NULL;

-- Para pasar todas las claves guardadas a una clave de servidor nueva.
CREATE POLICY tenant_owner ON tenant FOR SELECT TO CURRENT_USER USING (true);
CREATE FUNCTION tenants_with_secrets() RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS $$ SELECT id FROM tenant $$;
REVOKE ALL ON FUNCTION tenants_with_secrets() FROM PUBLIC;
