-- Fase 12: dónde vive cada espacio. Un espacio se puede mudar a una base dedicada o a otra instalación (db/tenant.sh).

-- Mientras se copia (MOVING) y después de mudarse (MOVED), esta base ya no atiende al espacio. La historia no se borra al mudarlo: queda aquí, cerrada.
CREATE TABLE tenant_closure (
    tenant_id uuid PRIMARY KEY REFERENCES tenant,
    reason    text NOT NULL CHECK (reason IN ('MOVING','MOVED')),
    since     timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE tenant_closure ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_closure FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON tenant_closure USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant());
CREATE POLICY placement_owner ON tenant_closure FOR SELECT TO CURRENT_USER USING (true);

-- Se comprueba al abrir cada transacción y al repartir el trabajo periódico.
CREATE FUNCTION tenant_open(tenant uuid) RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT NOT EXISTS (SELECT 1 FROM tenant_closure WHERE tenant_id = tenant) $$;
REVOKE ALL ON FUNCTION tenant_open(uuid) FROM PUBLIC;

-- La pantalla de supervisión cuenta lo del día de cada cola cada pocos segundos: sin esto leía todas las llamadas del espacio.
CREATE INDEX interaction_queue_day ON interaction (tenant_id, queue_id, created_at) WHERE queued;
