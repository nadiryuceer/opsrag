# OpsRAG — Design Document

**A hybrid-retrieval question answering service over infrastructure documentation.**

Version 0.1 · Draft · Author: Nadir Yüceer

---

## 1. Problem

Infrastructure documentation is large, fragmented across projects, and searched at exactly the wrong moment — when something is already broken. An engineer looking at `CrashLoopBackOff` or `SQLSTATE 23505` needs the relevant paragraph and a link to it, not a list of twelve pages that mention the word "pod."

OpsRAG ingests public infrastructure documentation into a vector store and answers natural-language questions against it, returning grounded answers with citations to the source document, and refusing to answer when retrieval does not support one.

### Why this problem

The system is deliberately shaped around a failure mode that most RAG demos ignore: queries containing rare literal tokens. Error codes, status strings, and CLI flags carry almost no semantic signal, so dense vector retrieval handles them badly. This project measures that failure and fixes it with hybrid retrieval — which is the central engineering claim of the repository.

---

## 2. Goals and non-goals

### Goals

- **G1** — Ingest ~300 real Markdown documents into Postgres with pgvector.
- **G2** — Answer questions with inline citations resolving to a public URL.
- **G3** — Implement both dense and lexical retrieval and fuse them; demonstrate with measurements that hybrid beats either alone on a mixed query set.
- **G4** — Refuse to answer when retrieval confidence is below threshold, and measure refusal accuracy.
- **G5** — Run identically against a local model stack (Ollama) and a managed one (AWS Bedrock), switched by Spring profile.
- **G6** — Deploy to AWS as a container with managed Postgres.
- **G7** — Ship a reproducible evaluation harness that runs in CI and fails the build on retrieval regression.

### Non-goals

Explicitly out of scope, and the README should say so:

- Multi-tenancy, authentication, per-user document permissions.
- Conversational memory / multi-turn chat. Single question, single answer.
- Fine-tuning or training any model.
- Re-ranking with a cross-encoder. *(Noted as a documented extension point — see §12.)*
- A frontend beyond a minimal debug page.

Stating non-goals is not modesty. It signals that scope was chosen rather than run out of.

---

## 3. Corpus

| Source | Subset | Files | License |
|---|---|---|---|
| `kubernetes/website` | `content/en/docs/concepts`, `content/en/docs/tasks` | 403 fetched, 378 ingested | CC BY 4.0 |
| `istio/istio.io` | `content/en/docs/ops` | 76 fetched, 58 ingested | Apache 2.0 |
| PostgreSQL docs | Appendix A, Error Codes | 1 table → 262 rows | PostgreSQL License |

**Counts are measured at the pinned SHAs, not estimated.** Fetched and ingested differ for two reasons: `git sparse-checkout --cone` always includes the repository root, so README, CONTRIBUTING and SECURITY arrive and are filtered out as non-documentation; and frontmatter-only section landing pages parse to no content. The ingested total is 698 documents, above the 300-document cap §15 assumes — 262 of those are single-line error codes, so the real parsing and embedding load is 436 Markdown pages.

**Why these three.** Kubernetes and Istio give real, messy Markdown — frontmatter, fenced code blocks, deep heading nesting, relative links — which is where the actual chunking engineering lives. The PostgreSQL error code appendix is a dense table of literal tokens (`23505` → `unique_violation`) that exists specifically to make the dense-retrieval failure reproducible on demand.

Attribution for all three goes in `NOTICE.md`. Every license here permits redistribution with attribution, so the repository can be public.

**Ingestion is scripted, not committed.** `scripts/fetch-corpus.sh` sparse-checkouts the two repos at a pinned commit SHA and parses the Postgres appendix into JSONL. Pinning matters: an unpinned corpus makes eval scores incomparable between runs, which quietly destroys the value of the eval harness.

---

## 4. Architecture

```mermaid
flowchart TB
    subgraph Ingest["Ingestion (offline, CLI)"]
        FETCH[fetch-corpus.sh] --> PARSE[Markdown parser]
        PARSE --> CHUNK[Structure-aware chunker]
        CHUNK --> EMBED1[EmbeddingProvider]
        EMBED1 --> STORE[(Postgres + pgvector)]
    end

    subgraph Serve["Query (online, REST)"]
        Q[POST /api/v1/ask] --> EMBED2[EmbeddingProvider]
        EMBED2 --> DENSE[Dense search<br/>HNSW cosine]
        Q --> LEX[Lexical search<br/>GIN tsvector]
        DENSE --> RRF[Reciprocal Rank Fusion]
        LEX --> RRF
        RRF --> GATE{Confidence<br/>gate}
        GATE -->|below threshold| REFUSE[Refusal response]
        GATE -->|above| PROMPT[Prompt assembly]
        PROMPT --> GEN[ChatProvider]
        GEN --> ANS[Answer + citations]
    end

    STORE -.-> DENSE
    STORE -.-> LEX

    subgraph Providers["Provider abstraction"]
        OLLAMA[Ollama<br/>local dev]
        BEDROCK[AWS Bedrock<br/>deployed]
    end

    EMBED1 -.-> Providers
    GEN -.-> Providers
```

Two entry points, one storage layer, one provider abstraction. The ingestion path is a CLI command rather than an endpoint so that re-ingesting during tuning does not require the web app running.

---

## 5. Data model

```sql
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE document (
    id            BIGSERIAL PRIMARY KEY,
    source        TEXT NOT NULL,           -- 'kubernetes' | 'istio' | 'postgres'
    path          TEXT NOT NULL,           -- repo-relative path; stable citation key
    title         TEXT,
    url           TEXT NOT NULL,           -- canonical public URL for the citation
    content_hash  TEXT NOT NULL,           -- sha256 of raw file, for incremental re-ingest
    embedding_model TEXT NOT NULL,         -- which model produced this document's vectors; see §8
    ingested_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (source, path)
);

CREATE TABLE chunk (
    id            BIGSERIAL PRIMARY KEY,
    document_id   BIGINT NOT NULL REFERENCES document(id) ON DELETE CASCADE,
    ordinal       INT NOT NULL,            -- position within the document
    heading_path  TEXT,                    -- 'Concepts > Workloads > Pods > Pod lifecycle'
    content       TEXT NOT NULL,
    token_count   INT NOT NULL,
    embedding     vector(768),             -- dimension is provider-bound; see §8
    tsv           tsvector GENERATED ALWAYS AS (to_tsvector('english', content)) STORED,
    UNIQUE (document_id, ordinal)
);

CREATE INDEX chunk_embedding_hnsw
    ON chunk USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

CREATE INDEX chunk_tsv_gin ON chunk USING gin (tsv);
```

### Notes on the schema

**`content_hash` enables incremental re-ingest.** Re-embedding 300 documents on every run wastes minutes per iteration and, on Bedrock, real money. Hash the raw file; skip unchanged documents.

**`heading_path` is not decoration.** It is prepended to the chunk text before embedding, so a chunk that says only "Set the `limits` field" still carries the context that it lives under *Pods > Resource management*. This is a cheap and unusually effective retrieval improvement, and worth measuring before and after.

**`tsv` is a generated column.** Postgres maintains it; the application never writes it. Lexical search comes almost free once the GIN index exists — which is the point of choosing Postgres over a dedicated vector database for this project.

**HNSW parameters.** `m = 16` and `ef_construction = 64` are the pgvector defaults. Query-time recall is tuned separately with `SET hnsw.ef_search` (default 40) — raising it improves recall and costs latency. Do not leave this untouched; measuring the recall/latency curve across `ef_search` values is one of the more interesting graphs the eval harness can produce, and it is exactly the question you could not answer earlier.

---

## 6. Ingestion pipeline

| Stage | Behavior |
|---|---|
| **Parse** | Strip YAML frontmatter, retain `title`. Resolve the repo-relative path to a canonical public URL. Remove Hugo shortcode *markup* — see the warning below; this is not the same as dropping shortcodes. |
| **Chunk** | Split on heading boundaries first; if a section exceeds the target, split on paragraph boundaries within it. Never split inside a fenced code block. |
| **Target size** | 300–500 tokens, 50-token overlap between adjacent chunks within a section. |
| **Hard cap** | Enforce the embedding model's input limit. Exceeding it truncates *silently* — no error, no warning, tail of the chunk simply not embedded. Assert on this and fail loudly. |
| **Embed** | Batch chunks; the provider decides batch size. |
| **Store** | Upsert by `content_hash`; delete-and-reinsert chunks for changed documents. |

**Shortcodes cannot simply be deleted.** They fall into three groups, and treating them
alike destroys content. Paired shortcodes (`note`, `caution`, `warning`) wrap prose that
must be kept — `CrashLoopBackOff` appears inside a `{{< note >}}` in the Pod lifecycle
page, so deleting paired bodies would remove one of the two exact-token queries this
project exists to measure, while the corpus still ingested and every query still returned
something. Self-closing shortcodes carrying visible text (`glossary_tooltip`, 638 of 699
occurrences) must render as their `text=` attribute, or "If a node dies" becomes "If a
dies". Only contentless shortcodes (`code_sample`, `feature`, `param`) are removed
outright.

The chunker is the component to write yourself. It is the highest-learning, lowest-boilerplate part of the system, and every parameter in it is a decision that has to be justified rather than defaulted.

### The special case: the Postgres error table

The error code appendix is a table, not prose. Chunk it one row per chunk, formatted as `SQLSTATE 23505 — unique_violation — <condition name>`. This yields 262 tiny chunks whose entire semantic content is a number, which is precisely the adversarial case the hybrid retriever must handle. It is a deliberate stress test planted in the corpus.

---

## 7. Retrieval

### 7.1 Dense

Embed the query, search HNSW by cosine distance, take top *k* (default 20).

```sql
SELECT id, document_id, content, 1 - (embedding <=> :queryVec) AS score
FROM chunk
ORDER BY embedding <=> :queryVec
LIMIT :k;
```

### 7.2 Lexical

```sql
SELECT id, document_id, content, ts_rank_cd(tsv, plainto_tsquery('english', :q)) AS score
FROM chunk
WHERE tsv @@ plainto_tsquery('english', :q)
ORDER BY score DESC
LIMIT :k;
```

### 7.3 Fusion

Reciprocal Rank Fusion, over ranks rather than scores — dense cosine similarity and `ts_rank_cd` are not on a comparable scale, and normalizing them is fragile. RRF sidesteps the problem entirely:

```
score(d) = Σ_over_retrievers  1 / (k_rrf + rank_i(d))
```

with `k_rrf = 60` (the conventional value from the original paper; it damps the influence of top ranks just enough that one retriever cannot dominate). Fuse, take top 5, pass to generation.

**Three modes are exposed via config and API parameter — `dense`, `lexical`, `hybrid`.** This is not flexibility for its own sake. It is what lets the eval harness produce a three-column comparison table, which is the headline result of the project.

### 7.4 The confidence gate

If the top fused result falls below a threshold, refuse rather than generate. Threshold is a tuned constant, calibrated against the unanswerable bucket of the eval set — not guessed.

Refusal is a feature, and the metric that proves it (§10) is one that RAG systems rarely measure at all.

---

## 8. Model provider abstraction

Spring AI supplies `EmbeddingModel` and `ChatModel` interfaces; the application depends on those, and profiles select the implementation.

| Concern | Local (`dev`) | Deployed (`aws`) |
|---|---|---|
| Embeddings | Ollama · `nomic-embed-text` · 768 dim | Bedrock · `amazon.titan-embed-text-v2:0` · 1024 dim |
| Generation | Ollama · `llama3.1:8b` | Bedrock · Claude via Bedrock |

### The trap worth designing around

**The generator swaps cleanly. The embedder does not.** Embeddings define the geometry of the index. Changing embedding models changes the dimension (768 → 1024) *and* the vector space, so the entire corpus must be re-embedded and re-indexed. There is no transparent swap, and any design that pretends otherwise is wrong.

Consequences to build in from day one:

- Dimension is configuration, not a hardcoded `768`. Schema migration is parameterized per profile.
- `document` records which embedding model produced them. Mixing embeddings from two models in one index is silent, undetectable-by-inspection corruption — every query returns plausible garbage.
- Re-ingest, not migrate, when switching providers.

Understanding *why* this asymmetry exists matters more to the design than the entire deployment section does.

---

## 9. API

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/v1/ask` | Question → grounded answer with citations |
| `POST` | `/api/v1/search` | Retrieval only — no generation. Debug surface. |
| `GET` | `/actuator/health` | Liveness / readiness for ECS |

```jsonc
// POST /api/v1/ask
{ "question": "What does SQLSTATE 23505 mean?", "mode": "hybrid", "topK": 5 }

// 200 OK
{
  "answer": "SQLSTATE 23505 is unique_violation ...",
  "refused": false,
  "citations": [
    { "title": "PostgreSQL Error Codes", "url": "https://www.postgresql.org/docs/current/errcodes-appendix.html", "chunkId": 8412, "score": 0.031 }
  ],
  "retrieval": { "mode": "hybrid", "denseHits": 20, "lexicalHits": 14, "fusedTop": 5, "latencyMs": 180 }
}
```

**`/api/v1/search` earns its place.** It returns raw ranked chunks with per-retriever scores and no LLM in the path. When an answer is wrong, this endpoint is what separates the three failure cases — chunk missing from the index, chunk present but ranked outside top-*k*, or chunk retrieved and ignored by the model. Building the triage tool into the system is better than doing the triage by hand each time.

---

## 10. Evaluation harness

The component that turns the retrieval claims into measurements.

### Dataset

`eval/questions.jsonl`, ~30 hand-written entries:

```jsonc
{ "id": "q07", "question": "What does SQLSTATE 23505 mean?",
  "bucket": "exact_token",
  "expected_paths": ["postgres/errcodes-appendix#23505"] }
```

| Bucket | Count | Tests |
|---|---|---|
| `semantic` | ~15 | Dense retrieval strength |
| `exact_token` | ~10 | Lexical necessity — dense should visibly fail here |
| `unanswerable` | ~5 | Refusal behavior |

Expected paths are written by hand. An eval set whose ground truth was machine-generated measures agreement with the generator, not correctness — and it will be trusted anyway, which makes it worse than having none.

### Metrics

| Metric | Definition |
|---|---|
| **Recall@k** | Fraction of questions where an expected path appears in top *k*. Primary metric. |
| **MRR** | Mean reciprocal rank of the first correct chunk. Catches ranking degradation that recall@5 hides. |
| **Refusal accuracy** | On `unanswerable`: refused correctly. On answerable: did *not* refuse. |
| **Latency p50 / p95** | Per mode. |

### Output

`./gradlew evalReport` produces a Markdown table, committed to the repo and embedded in the README:

| Mode | Recall@5 (semantic) | Recall@5 (exact_token) | MRR | p95 |
|---|---|---|---|---|
| dense | *tbd* | *expected: poor* | | |
| lexical | *tbd* | *expected: strong* | | |
| hybrid | *tbd* | *expected: strong on both* | | |

**The `exact_token` column is the thesis of the repository.** Everything else is competent infrastructure; that column is the finding.

### CI

GitHub Actions runs the harness against a seeded Postgres service container and fails the build if recall@5 drops more than 5 points below the committed baseline. This makes retrieval quality a regression-tested property rather than a vibe.

---

## 11. Deployment

```
GitHub Actions ──build──> ECR ──deploy──> ECS Fargate service
                                              │
                                              ├──> RDS Postgres (pgvector)
                                              └──> Bedrock (VPC endpoint)
```

| Component | Choice | Reason |
|---|---|---|
| Compute | ECS Fargate, 1 task | No node management; simplest managed container runtime |
| Database | RDS Postgres 16+, `vector` extension | pgvector on RDS avoids self-managing Postgres |
| Models | Bedrock, IAM task role | No API keys in config |
| IaC | Terraform | Reviewable, reproducible, and destroyable between sessions |
| Secrets | Secrets Manager → task definition | Never in the image |

Ingestion runs as a one-off ECS task, not on application startup. Startup ingestion makes deploys slow and non-idempotent.

**Cost discipline.** RDS `db.t4g.micro`, single-AZ, no read replica. Bedrock is per-token. Add `terraform destroy` to the README and actually run it between work sessions. A side project that quietly bills for months is a bad trade.

---

## 12. Documented extension points

Listed in the README under "What I would do next," which reads as judgment rather than omission:

- **Cross-encoder re-ranking** over the fused top-20. Highest expected quality gain per unit of work.
- **Query rewriting / HyDE** for the query-document asymmetry problem — short questions and long prose documents do not embed into the same neighborhood.
- **Chunk-level metadata filtering** (by `source`) — the schema already supports it.
- **Streaming responses** via SSE.

---

## 13. Build plan

### Week 1 — Retrieval correctness, entirely local

| Day | Deliverable |
|---|---|
| 1 | Repo skeleton, Docker Compose (Postgres + pgvector, Ollama), Flyway migrations |
| 2 | `fetch-corpus.sh`; Markdown parser; documents loading into `document` |
| 3 | **Chunker** — structure-aware, code-block-safe. *Write this one yourself.* |
| 4 | Embedding via Ollama; full ingest completing; dense search working end to end |
| 5 | Lexical search + RRF fusion; `/api/v1/search` returning all three modes |
| 6 | Generation with citations; the confidence gate and refusal path |
| 7 | Eval harness; **write the 30 questions**; first three-mode comparison table |

### Week 2 — Rigor, then deployment

| Day | Deliverable |
|---|---|
| 8 | Tune `ef_search` and chunk size against the harness; record the curves |
| 9 | **Deliberate breakage day** — set chunk size to 2000, watch recall collapse, document why |
| 10 | Bedrock profile; re-embed at 1024 dimensions; verify parity |
| 11 | Terraform: VPC, RDS, ECR, ECS |
| 12 | GitHub Actions: build → push → deploy; eval gate in CI |
| 13 | README: architecture diagram, results table, honest limitations section |
| 14 | Buffer. It will be needed. |

### Cut order under time pressure

Cut from the bottom, in this order: Terraform/ECS deployment → Bedrock profile → breakage day. **Never cut the eval harness.** Deployment is replaceable infrastructure; the evals are the reason the project exists.

---

## 14. Learning checkpoints

Each maps to a question you could not answer on 2026-08-22. Answer it in your own words in an ADR at the point in the build where you meet it.

| Day | Question | Artifact |
|---|---|---|
| 3 | Why 400 tokens and not 2000? What degrades, and through what mechanism? | `docs/adr/001-chunking.md` |
| 5 | Why does dense retrieval fail on `23505` when it handles "unique constraint" fine? | `docs/adr/002-hybrid.md` |
| 8 | What is HNSW actually doing, and what does `ef_search` trade? | `docs/adr/003-index-tuning.md` |
| 9 | Given a wrong answer, what is the triage order? | `docs/adr/004-debugging.md` |
| 10 | Why can generators be swapped but embedders cannot? | `docs/adr/005-providers.md` |

Write these before asking for review. An explanation you cannot produce unaided is one you do not yet have — and these five are the ones that matter.

---

## 15. Risks

| Risk | Mitigation |
|---|---|
| Ollama on a laptop is slow enough to discourage re-ingest | Cap the corpus at 300 docs; incremental re-ingest via `content_hash` |
| Time sinks into Terraform instead of retrieval | Deployment is week 2 and first on the cut list |
| Eval set too small to be meaningful | 30 is enough to catch regressions; the README states the limitation rather than overclaiming |
| Spring AI API surface shifts between versions | Pin the version; depend on the `EmbeddingModel` / `ChatModel` interfaces only |
| Corpus drift makes eval runs incomparable | Pin corpus commit SHAs in `fetch-corpus.sh` |

---

## 16. Resolved decisions

Settled on day 1. Recorded here rather than deleted, so the reasoning stays visible.

1. **Repository name.** `OpsRAG`, kept. It describes the scope — retrieval-augmented generation over operations documentation — without claiming more than the project does.

2. **Generation model, local.** `llama3.1:8b` on an RTX 4060 laptop (8 GB VRAM), alongside `nomic-embed-text` for embeddings. Both fit in VRAM together (~4.7 GB at Q4_K_M plus ~0.3 GB), so ingestion and generation do not evict each other. Week 1 is entirely local by design — see §13 — and the local stack is the one that has to work first. The Bedrock generation model is a separate choice, deferred to day 10, and nothing before then depends on it.

3. **Build tool.** Gradle with the Kotlin DSL. The wrapper is committed, so the build needs no Gradle installation.

4. **Public from the first commit.** The repository is public from day 1, including the days where the results table is still empty. The progression is part of what the repository shows.

5. **Toolchain versions.** Java 25 (LTS), Spring Boot 4.1.1, Spring AI 2.0.1, Gradle 9.7.1. Spring AI is pinned by `springAiVersion` in `gradle.properties` per the §15 risk. Note that Spring AI 2.0.x requires Spring Boot 4.x; the two cannot be bumped independently. Java 25 is chosen over the newer 26 because ECS base images and CI runners standardise on LTS releases.
