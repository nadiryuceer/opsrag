# OpsRAG

Hybrid-retrieval question answering over infrastructure documentation.
Java 25 · Spring Boot 4 · Postgres/pgvector · Ollama · AWS Bedrock

> **Status: in development.** Day 1 scaffold — build verified, no application code
> yet. See `docs/DESIGN.md` for the full design and `CLAUDE.md` for working
> conventions.

---

## The problem it addresses

Dense vector retrieval handles meaning well and rare literal tokens badly. Ask a
pure vector index *"what does SQLSTATE 23505 mean?"* and it returns a plausible
assortment of unrelated error codes, because `23505` carries almost no semantic
signal — the tokenizer fragments it, and every error code lands in roughly the
same neighbourhood.

OpsRAG runs dense and lexical retrieval side by side, fuses the two ranked lists
with Reciprocal Rank Fusion, and measures the difference on a hand-written
evaluation set split into semantic, exact-token, and unanswerable questions.

Results table: *pending — see `docs/DESIGN.md` §10.*

---

## Quick start

Requires JDK 25 and Docker. Gradle itself is not needed — the wrapper is committed.

```bash
# 1. Infrastructure
docker compose up -d

# 2. Models (first run only, ~5 GB)
docker exec opsrag-ollama ollama pull llama3.1:8b
docker exec opsrag-ollama ollama pull nomic-embed-text

# 3. Corpus
./scripts/fetch-corpus.sh

# 4. Schema + ingest
./gradlew bootRun --args='--spring.profiles.active=dev ingest'

# 5. Serve
./gradlew bootRun
```

```bash
curl -s localhost:8080/api/v1/ask \
  -H 'content-type: application/json' \
  -d '{"question":"What does SQLSTATE 23505 mean?","mode":"hybrid"}'
```

Retrieval-only debug endpoint, no LLM in the path:

```bash
curl -s localhost:8080/api/v1/search \
  -H 'content-type: application/json' \
  -d '{"query":"CrashLoopBackOff","mode":"dense","topK":10}'
```

---

## Evaluation

```bash
./gradlew evalReport      # writes eval/report.md
```

Metrics: recall@k, MRR, refusal accuracy, p50/p95 latency — reported per retrieval
mode so the three modes can be compared directly. CI fails the build if recall@5
regresses more than 5 points against the committed baseline.

---

## Corpus

Fetched at build time, never committed. Kubernetes docs (CC BY 4.0), Istio docs
(Apache 2.0), PostgreSQL error code appendix (PostgreSQL License). Attribution in
`NOTICE.md`.

---

## Limitations

Stated deliberately rather than discovered by a reader:

- Evaluation set is ~30 questions — enough to catch regressions, not enough to
  claim a benchmark result
- Single-turn only; no conversational memory
- No cross-encoder re-ranking (see `docs/DESIGN.md` §12)
- Corpus is ~300 documents, well below the scale where index tuning gets hard
