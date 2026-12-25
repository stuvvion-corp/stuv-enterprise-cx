-- Lo que se aprende de lo que se dice: transcripciones, temas, calidad y el uso de la IA. Todo texto entra sin números de tarjeta, documentos, teléfonos ni correos.

-- ---- Transcripciones ----
-- turns vacío = en curso, fallida o borrada junto con su grabación. separated = se sabe quién dijo cada cosa.
CREATE TABLE transcript (
    recording_id uuid PRIMARY KEY REFERENCES telecom_recording,
    tenant_id    uuid NOT NULL REFERENCES tenant,
    status       text NOT NULL CHECK (status IN ('RUNNING','DONE','FAILED','DELETED')),
    attempts     int NOT NULL,
    retry_at     timestamptz,
    turns        jsonb,
    separated    boolean NOT NULL DEFAULT false,
    engine       text NOT NULL,
    updated_at   timestamptz NOT NULL,
    CHECK ((status = 'DONE') = (turns IS NOT NULL))
);
CREATE INDEX transcript_retry ON transcript (tenant_id, retry_at) WHERE status = 'RUNNING';

-- ---- Temas ----
-- speaker vacío = da igual quién lo diga.
CREATE TABLE speech_topic (
    id         uuid PRIMARY KEY,
    tenant_id  uuid NOT NULL REFERENCES tenant,
    name       text NOT NULL,
    speaker    text CHECK (speaker IN ('AGENT','CUSTOMER')),
    phrases    text[] NOT NULL,
    active     boolean NOT NULL,
    version    bigint NOT NULL DEFAULT 1,
    changed_at timestamptz NOT NULL,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX speech_topic_name ON speech_topic (tenant_id, lower(name));

-- Una llamada transcrita o una conversación escrita, ya terminada y analizada.
CREATE TABLE dialogue (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    kind           text NOT NULL CHECK (kind IN ('CALL','CHAT')),
    subject_id     uuid NOT NULL,
    institution_id uuid,
    queue_id       uuid,
    agent_id       uuid,
    happened_at    timestamptz NOT NULL,
    separated      boolean NOT NULL,
    talk           jsonb,
    analysed_at    timestamptz NOT NULL,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, kind, subject_id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, queue_id) REFERENCES contact_queue (tenant_id, id),
    FOREIGN KEY (tenant_id, agent_id) REFERENCES member (tenant_id, id)
);
CREATE INDEX dialogue_list ON dialogue (tenant_id, happened_at DESC, id DESC);

CREATE TABLE dialogue_topic (
    tenant_id   uuid NOT NULL,
    dialogue_id uuid NOT NULL,
    topic_id    uuid NOT NULL,
    hits        int NOT NULL CHECK (hits > 0),
    quote       text NOT NULL,
    PRIMARY KEY (tenant_id, dialogue_id, topic_id),
    FOREIGN KEY (tenant_id, dialogue_id) REFERENCES dialogue (tenant_id, id) ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, topic_id) REFERENCES speech_topic (tenant_id, id)
);
CREATE INDEX dialogue_topic_topic ON dialogue_topic (tenant_id, topic_id);

-- ---- Calidad ----
CREATE TABLE quality_scorecard (
    id        uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant,
    name      text NOT NULL,
    kind      text NOT NULL CHECK (kind IN ('CALL','CHAT')),
    plan      jsonb NOT NULL,
    active    boolean NOT NULL,
    version   bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX quality_scorecard_name ON quality_scorecard (tenant_id, lower(name));

-- Una nota propuesta no cuenta para nadie hasta que una persona la confirma. results guarda los criterios tal como eran.
CREATE TABLE quality_proposal (
    id                uuid PRIMARY KEY,
    tenant_id         uuid NOT NULL,
    dialogue_id       uuid NOT NULL,
    scorecard_id      uuid NOT NULL,
    scorecard_version bigint NOT NULL,
    results           jsonb NOT NULL,
    score             int CHECK (score BETWEEN 0 AND 100),
    status            text NOT NULL CHECK (status IN ('PROPOSED','CONFIRMED','DISCARDED')),
    final_score       int CHECK (final_score BETWEEN 0 AND 100),
    note              text,
    decided_by        text,
    decided_at        timestamptz,
    created_at        timestamptz NOT NULL,
    version           bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, dialogue_id),
    FOREIGN KEY (tenant_id, dialogue_id) REFERENCES dialogue (tenant_id, id),
    FOREIGN KEY (tenant_id, scorecard_id) REFERENCES quality_scorecard (tenant_id, id),
    CHECK ((status = 'PROPOSED') = (decided_at IS NULL)),
    CHECK ((status = 'CONFIRMED') = (final_score IS NOT NULL))
);
CREATE INDEX quality_proposal_list ON quality_proposal (tenant_id, created_at DESC, id DESC);

-- ---- Uso de la IA ----
-- Qué se pidió, a qué modelo, qué respondió y qué hizo la persona con ello. El texto enviado no se guarda.
CREATE TABLE ai_use (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    purpose        text NOT NULL CHECK (purpose IN ('REPLY','SUMMARY','QUALITY')),
    subject_kind   text NOT NULL CHECK (subject_kind IN ('CALL','CHAT')),
    subject_id     uuid NOT NULL,
    institution_id uuid,
    requested_by   text NOT NULL,
    requested_at   timestamptz NOT NULL,
    prompt_version text NOT NULL,
    model          text NOT NULL,
    status         text NOT NULL CHECK (status IN ('PENDING','DONE','REFUSED','FAILED')),
    input_tokens   bigint,
    output_tokens  bigint,
    millis         bigint,
    output         jsonb,
    outcome        text CHECK (outcome IN ('USED','EDITED','IGNORED')),
    UNIQUE (tenant_id, id)
);
CREATE INDEX ai_use_list ON ai_use (tenant_id, requested_at DESC, id DESC);

CREATE INDEX conversation_closed ON conversation (tenant_id, closed_at) WHERE closed_at IS NOT NULL;

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['transcript','speech_topic','dialogue','dialogue_topic','quality_scorecard','quality_proposal','ai_use'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;
