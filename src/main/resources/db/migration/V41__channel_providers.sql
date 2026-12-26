-- Proveedores reales de los canales.

-- Otra dirección de la misma persona en el canal. WhatsApp puede dejar de dar el teléfono de quien usa un nombre de usuario y dar solo su identificador.
ALTER TABLE channel_contact ADD COLUMN alias text;
CREATE INDEX channel_contact_alias ON channel_contact (tenant_id, channel_id, alias) WHERE alias IS NOT NULL;

-- Hasta dónde se leyó un canal cuyo proveedor no avisa (un buzón de correo) y cómo fue la última lectura.
CREATE TABLE channel_poll (
    tenant_id  uuid NOT NULL,
    channel_id uuid NOT NULL,
    cursor     text,
    next_at    timestamptz NOT NULL,
    checked_at timestamptz,
    error      text,
    PRIMARY KEY (tenant_id, channel_id),
    FOREIGN KEY (tenant_id, channel_id) REFERENCES channel_account (tenant_id, id)
);
ALTER TABLE channel_poll ENABLE ROW LEVEL SECURITY;
ALTER TABLE channel_poll FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON channel_poll USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant());

-- Como channel_tenant: solo devuelve identificadores de espacios.
CREATE FUNCTION channel_tenants_using(providers text[]) RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
    $$ SELECT DISTINCT tenant_id FROM channel_account WHERE active AND plan->>'provider' = ANY (providers) $$;
REVOKE ALL ON FUNCTION channel_tenants_using(text[]) FROM PUBLIC;
