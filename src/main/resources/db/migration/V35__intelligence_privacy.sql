-- Lo que la inteligencia guarda de las personas (V60 y V61). Son filas de un registro: no suponen que esas migraciones ya se aplicaron.
INSERT INTO privacy_table (position, name, label, match, busy, busy_reason, exports, erase, kept, store) VALUES
(85, 'lead_prediction', 'Probabilidad de conversión', 'lead_id = ANY($2)', NULL, NULL, 'probability AS probabilidad, reasons AS motivos, computed_at AS calculada', 'DELETE', NULL, NULL),
(205, 'transcript', 'Transcripciones', 'recording_id IN (SELECT r.id FROM telecom_recording r JOIN telecom_call c ON c.id = r.call_id JOIN interaction i ON i.id = c.interaction_id WHERE i.customer_id = ANY($1))', NULL, NULL,
    'turns AS texto, updated_at AS fecha', $$status = 'DELETED', turns = NULL, retry_at = NULL$$, NULL, NULL),
(360, 'dialogue', 'Análisis de conversaciones', $$(kind = 'CALL' AND subject_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1))) OR (kind = 'CHAT' AND subject_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3)))$$, NULL, NULL,
    NULL, NULL, 'Queda cuánto habló cada parte, sin nada de lo que se dijo.', NULL),
(370, 'dialogue_topic', 'Temas y frases', $$dialogue_id IN (SELECT id FROM dialogue WHERE (kind = 'CALL' AND subject_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1))) OR (kind = 'CHAT' AND subject_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3))))$$, NULL, NULL,
    'quote AS frase', $$quote = ''$$, NULL, NULL),
(380, 'quality_proposal', 'Notas de calidad propuestas', $$dialogue_id IN (SELECT id FROM dialogue WHERE (kind = 'CALL' AND subject_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1))) OR (kind = 'CHAT' AND subject_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3))))$$, NULL, NULL,
    NULL, $$results = coalesce((SELECT jsonb_agg(e || '{"evidence": null}') FROM jsonb_array_elements(results) e), '[]'), note = erased(note), version = version + 1$$, NULL, NULL),
(390, 'ai_use', 'Consultas a la IA', $$(subject_kind = 'CALL' AND subject_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1))) OR (subject_kind = 'CHAT' AND subject_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3)))$$,
    $$status = 'PENDING' AND requested_at > now() - interval '10 minutes'$$, 'La IA está respondiendo sobre una de sus conversaciones. Vuelve a intentarlo en unos minutos.',
    'purpose AS para_que, output AS respuesta, requested_at AS fecha', 'output = NULL', NULL, NULL);

-- La auditoría de una nota confirmada guarda el comentario de quien la confirmó.
UPDATE privacy_table SET match = match || $$ OR (entity_type = 'quality_proposal' AND entity_id IN (SELECT p.id::text FROM quality_proposal p JOIN dialogue d ON d.id = p.dialogue_id
    WHERE (d.kind = 'CALL' AND d.subject_id IN (SELECT id FROM interaction WHERE customer_id = ANY($1))) OR (d.kind = 'CHAT' AND d.subject_id IN (SELECT id FROM conversation WHERE customer_id = ANY($1) OR contact_id = ANY($3)))))$$
WHERE name = 'audit_event';

-- Las frases citadas de una conversación escrita duran lo que sus mensajes. Las de una llamada se van con su grabación.
INSERT INTO retention_table (class, position, name, match, erase, minimum, store) VALUES
('conversations', 12, 'dialogue_topic', $$quote <> '' AND dialogue_id IN (SELECT id FROM dialogue WHERE kind = 'CHAT' AND happened_at < $1)$$, $$quote = ''$$, 30, NULL),
('conversations', 14, 'quality_proposal', $$dialogue_id IN (SELECT id FROM dialogue WHERE kind = 'CHAT' AND happened_at < $1) AND EXISTS (SELECT 1 FROM jsonb_array_elements(results) e WHERE e ->> 'evidence' IS NOT NULL)$$,
    $$results = (SELECT jsonb_agg(e || '{"evidence": null}') FROM jsonb_array_elements(results) e), version = version + 1$$, 30, NULL),
('conversations', 16, 'ai_use', $$output IS NOT NULL AND subject_kind = 'CHAT' AND subject_id IN (SELECT id FROM conversation WHERE closed_at < $1)$$, 'output = NULL', 30, NULL),
('leads', 28, 'lead_prediction', $$lead_id IN (SELECT id FROM lead WHERE status = 'DISCARDED' AND created_at < $1)$$, 'DELETE', 30, NULL);
