-- Callback de Flyway: se ejecuta tras cada migración con el rol propietario. Si stuvcx_app no existe, falla:
-- arrancar la aplicación con el rol propietario debilitaría el aislamiento entre tenants.
GRANT USAGE ON SCHEMA public TO stuvcx_app;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM stuvcx_app;
GRANT SELECT, INSERT ON ALL TABLES IN SCHEMA public TO stuvcx_app;
GRANT UPDATE ON tenant, member, role, org_unit, institution, config_change TO stuvcx_app;
GRANT DELETE ON role, member_role, org_unit_member TO stuvcx_app;
REVOKE ALL ON flyway_schema_history FROM stuvcx_app;
