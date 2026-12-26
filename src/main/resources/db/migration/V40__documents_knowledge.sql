-- Documentos de clientes, casos, entregas, tareas, contratos y artículos, y base de conocimiento.

-- ---- Documentos ----
-- El archivo está en el almacén de adjuntos; aquí, de qué trata y su huella. Quitar un documento lo oculta, pero deja su rastro.
-- scan: CLEAN = lo revisó el antivirus; UNSCANNED = el servidor no tiene antivirus.
CREATE TABLE document (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    subject_type   text NOT NULL CHECK (subject_type IN ('CUSTOMER','CASE','DELIVERY','TASK','CONTRACT','ARTICLE')),
    subject_id     uuid NOT NULL,
    customer_id    uuid,
    file           text NOT NULL,
    name           text NOT NULL,
    note           text,
    content_type   text NOT NULL,
    bytes          bigint NOT NULL CHECK (bytes > 0),
    sha256         text NOT NULL,
    scan           text NOT NULL CHECK (scan IN ('CLEAN','UNSCANNED')),
    uploaded_by    text NOT NULL,
    uploaded_at    timestamptz NOT NULL,
    removed_by     text,
    removed_at     timestamptz,
    removed_reason text,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, customer_id) REFERENCES customer (tenant_id, id),
    CHECK ((removed_at IS NULL) = (removed_by IS NULL)),
    CHECK ((removed_at IS NULL) = (removed_reason IS NULL))
);
CREATE INDEX document_subject ON document (tenant_id, subject_type, subject_id) WHERE removed_at IS NULL;
CREATE INDEX document_customer ON document (tenant_id, customer_id) WHERE customer_id IS NOT NULL AND removed_at IS NULL;

-- ---- Base de conocimiento ----
-- draft es lo que se está editando; quien atiende ve siempre una versión publicada.
CREATE TABLE knowledge_article (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES tenant,
    institution_id uuid,
    draft          jsonb NOT NULL,
    drafted_by     uuid NOT NULL,
    drafted_email  text NOT NULL,
    published      int,
    archived       boolean NOT NULL DEFAULT false,
    title          text NOT NULL,
    category       text NOT NULL,
    tags           text[] NOT NULL,
    search         tsvector,
    review_on      date,
    created_at     timestamptz NOT NULL,
    version        bigint NOT NULL DEFAULT 1,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, institution_id) REFERENCES institution (tenant_id, id),
    FOREIGN KEY (tenant_id, drafted_by) REFERENCES member (tenant_id, id),
    CHECK ((published IS NULL) = (search IS NULL))
);
CREATE INDEX knowledge_article_search ON knowledge_article USING gin (search);
CREATE INDEX knowledge_article_list ON knowledge_article (tenant_id, category, lower(title));

CREATE TABLE knowledge_version (
    tenant_id    uuid NOT NULL,
    article_id   uuid NOT NULL,
    number       int NOT NULL,
    content      jsonb NOT NULL,
    drafted_by   text NOT NULL,
    published_by text NOT NULL,
    published_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, article_id, number),
    FOREIGN KEY (tenant_id, article_id) REFERENCES knowledge_article (tenant_id, id)
);
ALTER TABLE knowledge_article ADD FOREIGN KEY (tenant_id, id, published) REFERENCES knowledge_version (tenant_id, article_id, number);

-- Una opinión por persona y versión.
CREATE TABLE knowledge_feedback (
    tenant_id  uuid NOT NULL,
    article_id uuid NOT NULL,
    number     int NOT NULL,
    member_id  uuid NOT NULL,
    helpful    boolean NOT NULL,
    comment    text,
    at         timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, article_id, number, member_id),
    FOREIGN KEY (tenant_id, article_id, number) REFERENCES knowledge_version (tenant_id, article_id, number),
    FOREIGN KEY (tenant_id, member_id) REFERENCES member (tenant_id, id)
);

CREATE TRIGGER knowledge_version_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON knowledge_version FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['document','knowledge_article','knowledge_version','knowledge_feedback'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (tenant_id = current_tenant()) WITH CHECK (tenant_id = current_tenant())', t);
    END LOOP;
END $$;
