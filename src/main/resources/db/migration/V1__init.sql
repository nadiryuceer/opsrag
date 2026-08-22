-- OpsRAG initial schema.
--
-- The embedding dimension is a Flyway placeholder, not a literal, because it is
-- bound to the embedding provider: nomic-embed-text is 768, Titan Text Embeddings V2
-- is 1024. Switching providers requires re-embedding the whole corpus — see
-- docs/DESIGN.md §8 for why this cannot be a transparent swap.

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE document (
    id              BIGSERIAL PRIMARY KEY,
    source          TEXT        NOT NULL,
    path            TEXT        NOT NULL,
    title           TEXT,
    url             TEXT        NOT NULL,
    content_hash    TEXT        NOT NULL,
    embedding_model TEXT        NOT NULL,
    ingested_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT document_source_path_key UNIQUE (source, path)
);

COMMENT ON COLUMN document.content_hash IS
    'sha256 of the raw source file. Used to skip unchanged documents on re-ingest.';
COMMENT ON COLUMN document.embedding_model IS
    'Which embedding model produced this document''s vectors. Mixing models in one '
    'index is silent corruption: every query returns plausible garbage with no error.';

CREATE TABLE chunk (
    id           BIGSERIAL PRIMARY KEY,
    document_id  BIGINT   NOT NULL REFERENCES document (id) ON DELETE CASCADE,
    ordinal      INT      NOT NULL,
    heading_path TEXT,
    content      TEXT     NOT NULL,
    token_count  INT      NOT NULL,
    embedding    vector(${embedding_dim}),
    tsv          tsvector GENERATED ALWAYS AS (to_tsvector('english', content)) STORED,
    CONSTRAINT chunk_document_ordinal_key UNIQUE (document_id, ordinal)
);

COMMENT ON COLUMN chunk.heading_path IS
    'Breadcrumb such as ''Concepts > Workloads > Pods''. Prepended to the chunk text '
    'before embedding so short chunks retain their document context.';

-- Dense retrieval. m and ef_construction are the pgvector defaults; query-time
-- recall is tuned separately with  SET hnsw.ef_search = <n>  (default 40).
CREATE INDEX chunk_embedding_hnsw
    ON chunk USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

-- Lexical retrieval. This index is what makes exact-token queries such as
-- 'SQLSTATE 23505' retrievable at all — see docs/DESIGN.md §7.
CREATE INDEX chunk_tsv_gin ON chunk USING gin (tsv);

CREATE INDEX chunk_document_id_idx ON chunk (document_id);
