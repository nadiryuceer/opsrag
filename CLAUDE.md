# OpsRAG — context for Claude Code

## What this is

A hybrid-retrieval question answering service over public infrastructure
documentation (Kubernetes, Istio, PostgreSQL error codes). Java 25 / Spring Boot 4,
Postgres + pgvector, Ollama locally and AWS Bedrock when deployed.

Full design: `docs/DESIGN.md`. Read it before making architectural suggestions —
the decisions in it were made deliberately and most "improvements" are already
listed there as either non-goals (§2) or deferred extension points (§12).

## Why it exists

This project has a two-week budget and one engineering claim to establish about
RAG and vector databases. That shapes everything:

- **The central claim is measurable.** Dense retrieval fails on rare literal tokens
  (`SQLSTATE 23505`, `CrashLoopBackOff`); hybrid retrieval fixes it. The eval
  harness must produce a three-mode comparison table proving this. That table is
  the point of the repository.
- **The eval harness is never cut.** Under time pressure, cut deployment first,
  then the Bedrock profile. Never the evals.
- **Scope is chosen, not accidental.** Non-goals stay non-goals.

## How I want to work with you

I am learning this domain, not just shipping it. Optimise for my understanding,
not for lines of code delivered.

**Write for me:** build config, Docker/Compose, Terraform, CI workflows, SQL
boilerplate, DTOs, test scaffolding, Markdown parsing glue. There is no learning
in these and they eat the budget.

**Do not write for me** — explain the tradeoff and let me implement:

- `ingest/Chunker.java` — chunking strategy and boundaries
- `retrieval/` — the fusion logic and the confidence gate
- `eval/questions.jsonl` — every question and its expected paths

If I ask you to write one of these anyway, say so once, then do it.

**When I get something wrong, say so directly.** Do not soften it. I asked for
this explicitly.

**ADRs are mine.** `docs/adr/` entries are written by me in my own words, before
review. Do not draft them. You may review them and tell me where the reasoning is
wrong or thin. The five questions they answer are in `docs/DESIGN.md` §14.

## Conventions

- Java 25, Gradle Kotlin DSL, package root `dev.nadir.opsrag`
- Constructor injection only. No field injection, no Lombok.
- Flyway for all schema changes; never edit an applied migration
- Hand-written SQL via `JdbcClient` for retrieval — deliberately not Spring AI's
  `VectorStore`, because hybrid search needs SQL that the abstraction hides
- Config lives in `application.yml` under `opsrag.*`, bound with
  `@ConfigurationProperties`. No magic numbers in retrieval code.
- `main` is the only long-lived branch; small commits with real messages

## Non-obvious things that will bite

**Embedding dimension is profile-bound.** 768 for `nomic-embed-text` (dev), 1024
for `amazon.titan-embed-text-v2:0` (aws). It is a Flyway placeholder, not a
literal. Switching providers means re-ingesting the entire corpus — the vectors
are not portable. Mixing two models' embeddings in one index produces plausible
garbage with no error anywhere. `document.embedding_model` exists to catch this.

**Embedders silently truncate.** Over-long input is not an error; the tail simply
never gets embedded. `opsrag.ingest.max-chunk-tokens` is enforced before the call
and should fail loudly.

**`ef_search` is a runtime setting, not an index property.** `SET hnsw.ef_search`
per session or connection; the default of 40 is often too low for good recall.

**The corpus must be pinned.** `scripts/fetch-corpus.sh` records resolved commit
SHAs into `corpus/MANIFEST.txt`. Unpinned corpus makes eval runs incomparable,
which quietly destroys the value of the harness.

**A green `./gradlew build` does not mean the dependencies resolve.** With no test
sources, `test` is `NO-SOURCE` and the test classpath is never resolved — two
unresolvable Testcontainers coordinates survived a passing build. Until the first
test exists, verify with
`./gradlew dependencies --configuration testRuntimeClasspath`.

**TLS-intercepting antivirus breaks Java, silently and misleadingly.** Avast Web
Shield MITMs HTTPS with a root CA that Windows trusts but the JDK's own truststore
does not. Gradle reports this as `Plugin ... was not found`, which sends you
hunting for wrong coordinates. Worked around machine-locally, never in the repo:
`-Djavax.net.ssl.trustStoreType=Windows-ROOT` in `~/.gradle/gradle.properties`
(daemon) and in the `GRADLE_OPTS` env var (wrapper launcher, which runs before
`gradle.properties` applies). Expect the same failure from Docker, pip, and npm.

## Current state

End of day 2. Development moved to Fedora 44 on WSL2; the Windows checkout is gone.
Postgres 17 + pgvector 0.8.6 runs in Compose, Ollama has GPU passthrough verified
(`ollama ps` reports 100% GPU).

Corpus fetches at pinned SHAs. `ingest/` parses it into `document` rows: 730
documents read (468 Markdown pages plus 262 error-code rows), 698 stored, 32
frontmatter-only pages skipped. 28 tests pass, including a
smoke test that parses all 730 documents (20,249 blocks) and asserts no shortcode
syntax survives.

Next: the chunker (Day 3, mine to write). `MarkdownParser` hands it `List<Block>`
carrying block type, heading breadcrumb, and an `isAtomic()` flag for code and
tables — enough to split on heading then paragraph boundaries without re-parsing.

Day-by-day plan: `docs/DESIGN.md` §13. Settled decisions: `docs/DESIGN.md` §16.
