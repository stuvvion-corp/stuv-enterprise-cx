-- Callback de Flyway: se ejecuta tras cada migración con el rol propietario. Si stuvcx_app no existe, falla:
-- arrancar la aplicación con el rol propietario debilitaría el aislamiento entre tenants.
-- Varios procesos que arrancan a la vez pasan por aquí de uno en uno: PostgreSQL rechaza dos cambios simultáneos de los mismos permisos.
SELECT pg_advisory_xact_lock(hashtextextended('cx.grants', 0));
GRANT USAGE ON SCHEMA public TO stuvcx_app;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM stuvcx_app;
GRANT SELECT, INSERT ON ALL TABLES IN SCHEMA public TO stuvcx_app;
GRANT UPDATE ON tenant, member, role, org_unit, institution, config_change TO stuvcx_app;
GRANT UPDATE ON customer, customer_contact, customer_product, customer_match, campaign, lead, pipeline_stage, opportunity, sale, sales_activity, landing_page, landing_visit, automation_rule TO stuvcx_app;
GRANT UPDATE ON contact_queue, contact_form, disposition, pause_reason, contact_campaign, contact_agent, campaign_contact, interaction TO stuvcx_app;
GRANT UPDATE ON telecom_carrier, telecom_trunk, telecom_number, telecom_route, telecom_menu, telecom_schedule, telecom_trunk_health, telecom_device, telecom_line, telecom_call, telecom_attempt, telecom_recording, telecom_voicemail TO stuvcx_app;
GRANT UPDATE ON work_queue, work_item, workflow, workflow_run, workflow_approval TO stuvcx_app;
GRANT UPDATE ON import_template, intake_channel, import_batch TO stuvcx_app;
-- Ni el contenido de una plantilla ni lo que decía el archivo se pueden cambiar.
GRANT UPDATE (status, decided_by, decided_email, decided_at, note) ON import_template_version TO stuvcx_app;
GRANT UPDATE (fixes, data, key, status, issues, customer_id, version) ON import_row TO stuvcx_app;
-- El contenido de un evento no cambia; solo su entrega.
GRANT UPDATE (status, attempts, next_attempt_at, published_at, last_error) ON outbox_event TO stuvcx_app;
GRANT DELETE ON role, member_role, org_unit_member, institution_member, customer_relation, segment, contact_queue_agent, contact_campaign_disposition, telecom_route_trunk, telecom_line TO stuvcx_app;
REVOKE ALL ON flyway_schema_history FROM stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_pending_events(), landing_page_tenant(text) TO stuvcx_app;
GRANT DELETE ON work_holiday TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_open_work(), tenants_with_due_runs() TO stuvcx_app;
GRANT EXECUTE ON FUNCTION voice_channel_tenant(uuid), voice_number_tenant(text), voice_trunk_tenant(uuid), voice_device_tenant(text), voice_tenants(text) TO stuvcx_app;
GRANT EXECUTE ON FUNCTION ingestion_tenants(text), ingestion_channel(text, text) TO stuvcx_app;
-- Omnicanal. De un mensaje cambia su entrega, nunca su contenido.
GRANT UPDATE ON channel_account, message_template, channel_contact, conversation TO stuvcx_app;
GRANT UPDATE (status, attempts, next_attempt_at, error, external_id, sent_at) ON conversation_message TO stuvcx_app;
GRANT UPDATE (message_id) ON message_attachment TO stuvcx_app;
GRANT UPDATE (read_at) ON member_notice TO stuvcx_app;
GRANT DELETE ON message_attachment TO stuvcx_app;
GRANT UPDATE ON channel_poll TO stuvcx_app;
GRANT EXECUTE ON FUNCTION channel_tenants_using(text[]) TO stuvcx_app;
GRANT EXECUTE ON FUNCTION channel_tenant(uuid), conversation_tenants(text) TO stuvcx_app;
-- Back office. Lo que dijo el banco y lo que pasó no se cambian ni se borran.
GRANT UPDATE ON operation_status, bank_status, bank_operation, delivery, service_case, reconciliation TO stuvcx_app;
GRANT UPDATE (detail, proposal, accepted, note, closed_at, closed_by) ON operation_exception TO stuvcx_app;
GRANT UPDATE (explanation, explained_by, explained_at) ON reconciliation_item TO stuvcx_app;
GRANT DELETE ON reconciliation, reconciliation_item TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_decided_statuses() TO stuvcx_app;
-- Ingresos. Un movimiento del libro no cambia: solo el lote en que está.
GRANT UPDATE ON contract, contract_version, billing_batch TO stuvcx_app;
GRANT UPDATE (batch_id) ON revenue_line TO stuvcx_app;
GRANT UPDATE (obstacle, rated_at) ON revenue_operation TO stuvcx_app;
GRANT UPDATE (accepted, note, closed_at, closed_by) ON revenue_adjustment TO stuvcx_app;
GRANT UPDATE (credited, note, closed_at, closed_by) ON revenue_dispute TO stuvcx_app;
GRANT UPDATE (voided_reason, voided_at, voided_by) ON billing_payment TO stuvcx_app;
GRANT UPDATE, DELETE ON revenue_queue TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_unrated_operations() TO stuvcx_app;
-- Documentos y base de conocimiento. De un documento solo cambia que se quitó.
GRANT UPDATE (removed_by, removed_at, removed_reason) ON document TO stuvcx_app;
GRANT UPDATE ON knowledge_article, knowledge_feedback TO stuvcx_app;
-- Mensajes a clientes. De un mensaje cambia su entrega, nunca a quién ni qué decía.
GRANT UPDATE ON broadcast, customer_notice, address_block TO stuvcx_app;
GRANT UPDATE (status, reason, attempts, next_attempt_at, external_id, sent_at, clicks, unsubscribed_at) ON outbound_message TO stuvcx_app;
GRANT EXECUTE ON FUNCTION outreach_tenants(), outbound_message_tenant(uuid) TO stuvcx_app;
-- Factura electrónica. De un comprobante cambia su autorización, nunca lo que se envió.
GRANT UPDATE ON invoicing_account, contract_billing, billing_settlement TO stuvcx_app;
GRANT UPDATE (status, external_id, number, access_key, authorized_at, total, test, error, attempts, next_attempt_at) ON electronic_document TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_electronic_documents(), tenants_with_overdue_batches() TO stuvcx_app;
GRANT UPDATE ON work_scorecard TO stuvcx_app;
GRANT DELETE ON work_shift, work_absence TO stuvcx_app;
GRANT UPDATE (read_at) ON person_notice TO stuvcx_app;
GRANT UPDATE ON notice_preference, integration, workflow_timer TO stuvcx_app;
-- Lo que se envió no cambia; solo su entrega.
GRANT UPDATE (status, attempts, next_attempt_at, response, error, finished_at) ON integration_delivery TO stuvcx_app;
GRANT DELETE ON workflow_timer TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_due_deliveries(), tenants_with_due_timers() TO stuvcx_app;
GRANT UPDATE (hash, hint, expires_at, revoked_at) ON api_key TO stuvcx_app;
GRANT UPDATE (status, decided_email, decided_at, note) ON access_change TO stuvcx_app;
GRANT UPDATE ON saved_report TO stuvcx_app;
GRANT DELETE ON saved_report TO stuvcx_app;
REVOKE INSERT ON tenant_access FROM stuvcx_app;
GRANT EXECUTE ON FUNCTION api_key_identity(bytea), tenant_access_list(), tenant_access_set(uuid, text, text, boolean) TO stuvcx_app;
-- Seguridad del acceso.
GRANT UPDATE ON member_second_step, session_proof, access_rule, sso_provider, sso_login, sso_session TO stuvcx_app;
GRANT DELETE ON member_second_step, member_recovery_code, session_proof, sso_identity, sso_login, sso_session TO stuvcx_app;
GRANT EXECUTE ON FUNCTION sso_tenant(text) TO stuvcx_app;
-- Bloqueos, alertas e incidentes.
GRANT USAGE ON SEQUENCE lock_fence TO stuvcx_app;
GRANT UPDATE ON resource_lock, security_alert, security_incident TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_expired_locks(), frequent_denials(timestamptz, int) TO stuvcx_app;
-- Protección de datos. Lo que hay en estos dos registros se ejecuta con el rol propietario: la aplicación solo los lee.
REVOKE INSERT ON privacy_table, retention_table FROM stuvcx_app;
GRANT UPDATE ON privacy_request TO stuvcx_app;
GRANT DELETE ON erased_file TO stuvcx_app;
GRANT EXECUTE ON FUNCTION erase_person(uuid), purge_expired(text, int), tenants_with_retention() TO stuvcx_app;
-- Cifrado de archivos.
GRANT UPDATE ON content_key TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_secrets() TO stuvcx_app;
-- Inteligencia. Las sumas diarias se rehacen; lo que decidió una persona, no.
GRANT DELETE ON metric_day, lead_prediction TO stuvcx_app;
GRANT UPDATE ON metric_refresh, finding, lead_prediction TO stuvcx_app;
GRANT EXECUTE ON FUNCTION intelligence_tenants() TO stuvcx_app;
-- Conversaciones, calidad y uso de la IA.
GRANT UPDATE ON transcript, speech_topic, dialogue, quality_scorecard, quality_proposal TO stuvcx_app;
GRANT UPDATE (status, model, input_tokens, output_tokens, millis, output, outcome) ON ai_use TO stuvcx_app;
GRANT UPDATE (quote), DELETE ON dialogue_topic TO stuvcx_app;
-- Páginas: imágenes, dominios y reglas de inactividad.
GRANT UPDATE (position, alt), DELETE ON landing_image TO stuvcx_app;
GRANT UPDATE, DELETE ON landing_domain TO stuvcx_app;
GRANT UPDATE ON automation_mark TO stuvcx_app;
GRANT EXECUTE ON FUNCTION landing_domain_tenant(text), tenants_with_idle_rules() TO stuvcx_app;
-- Dónde vive cada espacio lo decide quien administra el servidor, no la aplicación.
REVOKE INSERT ON tenant_closure FROM stuvcx_app;
GRANT EXECUTE ON FUNCTION tenant_open(uuid) TO stuvcx_app;
-- Correo propio de cada espacio.
GRANT UPDATE, DELETE ON mail_account, mail_link TO stuvcx_app;
GRANT EXECUTE ON FUNCTION tenants_with_stale_mail() TO stuvcx_app;
