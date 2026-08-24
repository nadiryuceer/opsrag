# Day 2 — Memorandum of Operations

**Date:** 2026-08-24 · **Commits:** `f00a2b7`, `8f06789` · **Branch:** `main`, pushed

Scope per `docs/DESIGN.md` §13: run `fetch-corpus.sh`, build the Markdown parser, load
documents into `document`. All three delivered. This memo records how, what was
investigated, and what remains open — it is not a substitute for the code comments,
which carry the reasoning at the point it applies.

---

## 1. Outcome

| Deliverable | State |
|---|---|
| `scripts/fetch-corpus.sh` runs at pinned SHAs | Done — 7s, 479 Markdown files + 262 error codes |
| Markdown parser | Done — `ingest/` package, 11 classes |
| Documents loading into `document` | Done — 698 rows, incremental re-ingest verified |
| Test coverage | 28 tests, including a full-corpus smoke test |

```
Ingest complete in 751 ms: 0 written, 698 unchanged, 32 empty skipped, 0 removed, 698 total
```

| Source | Documents |
|---|---|
| kubernetes | 378 |
| istio | 58 |
| postgres | 262 |
| **total** | **698** |

Corpus pins: `kubernetes/website@ec9ee723`, `istio/istio.io@4af17916`.

---

## 2. Method

The ordering principle throughout was **measure the corpus before designing against it**.
Every parser decision below came from counting something in the fetched files rather than
from what the documentation format is supposed to look like.

### 2.1 Corpus investigation, before writing any code

| Question asked of the corpus | Answer | What it changed |
|---|---|---|
| How many shortcodes, and which? | 5,272 total; `glossary_tooltip` 722, `note` 575 | Forced the three-group classification (§3.1) |
| Do `glossary_tooltip`s carry `text=`? | 638 yes, 61 no | Required a `term_id` fallback rather than one rule |
| How many fenced code blocks? | 4,837 | Made code fidelity a first-class concern, not an edge case |
| Do tables appear? | 663 table lines across 47 files | Added `commonmark-ext-gfm-tables` |
| What URL conventions are in play? | k8s: page files; Istio: 56 page bundles, all `index.md` | Two-case `UrlResolver`, not one |
| What is inside a paired shortcode? | Prose — including `CrashLoopBackOff` | Overturned the design's stated instruction (§3.1) |

### 2.2 Verification ladder

Each rung only ran after the one below it passed, so failures localised:

1. **Unit tests** on shapes the parser was written for — 21 tests
2. **Full-corpus smoke test** on shapes that actually exist — 730 documents, 20,249 blocks
3. **Real Postgres** via Compose, Flyway migration, actual insert
4. **Re-run** to confirm the incremental path reports `0 written`
5. **SQL inspection** of stored titles and URLs

Rungs 3–5 are where every remaining bug was found. The unit tests were green throughout.

---

## 3. Decisions and their reasoning

### 3.1 Hugo shortcodes are classified, not deleted

`docs/DESIGN.md` §6 said "Drop Hugo shortcodes." Taken literally that is wrong, and
dangerously so. `CrashLoopBackOff` — one of the two exact-token queries the entire
retrieval claim rests on — lives inside a `{{< note >}}`:

```markdown
{{< note >}}
When a pod is failing to start repeatedly, `CrashLoopBackOff` may appear in the
`Status` field of some kubectl commands.
{{< /note >}}
```

Deleting paired shortcodes wholesale removes it. The corpus still ingests, every query
still returns something, and the `exact_token` column of the results table silently
measures nothing. Three groups now:

| Group | Treatment | Example |
|---|---|---|
| Paired | Unwrap, keep body | `note`, `caution`, `warning`, `tab` |
| Self-closing with visible text | Render `text=`, else humanised `term_id` | `glossary_tooltip` |
| Contentless | Remove | `code_sample`, `feature`, `param` |

The `glossary_tooltip` case matters for a second reason: deleting it turns "If a node
dies" into "If a  dies" — grammatically broken input to the embedder, raising no error.

`docs/DESIGN.md` §6 has been corrected to record this.

### 3.2 The parser emits blocks, not text

`MarkdownParser` returns `List<Block>`, each carrying type, heading breadcrumb, and
`isAtomic()`. This is the interface the chunker (Day 3) consumes.

The reasoning: DESIGN §6's chunking rule needs three facts — where headings fall, which
regions are code and must never be split, and what the breadcrumb is at any point. All
three are nearly free to record while walking the AST and expensive to recover from flat
text afterwards. Emitting text would force the chunker to re-parse.

`Block.isAtomic()` is true for `CODE` and `TABLE`. Splitting a fenced block yields two
fragments that are each invalid and neither of which answers a question.

### 3.3 Text extraction is hand-written, not `TextContentRenderer`

CommonMark ships a text renderer. Its output is shaped for display:

```
inline code  →  "CrashLoopBackOff"     (literal quote characters added)
link         →  "phase" (#pod-phase)    (label quoted, target appended)
```

Across 4,837 code spans and links on most pages, that embeds punctuation and URL
fragments as if they carried meaning. `TextExtractor` walks the tree directly: inline code
contributes its literal content unquoted, links contribute their label only, images
contribute nothing, and lists and tables keep row structure.

Preserving inline-code content verbatim is precisely what keeps `SQLSTATE 23505` and
`CrashLoopBackOff` searchable, which the lexical half of retrieval depends on.

### 3.4 PostgreSQL error codes are one document per code

262 documents rather than one document with 262 blocks, because `document.url` is the
only place a URL is stored — a shared document would cite every code to the top of the
page instead of to `#23505`. It also makes the path key match the `expected_paths` format
in DESIGN §10, so eval scoring needs no special case.

### 3.5 `content_hash` decides re-embedding, not row correctness

Two questions were conflated in the first implementation:

- *Is the stored row correct?* Title and URL are **parser-derived**, so they change when
  parsing logic changes even though source bytes do not.
- *Do chunks and embeddings need rebuilding?* That is what `content_hash` answers, and it
  is the expensive question — minutes locally, real money on Bedrock.

Metadata now refreshes unconditionally; `content_hash` and `embedding_model` gate only the
expensive path. This matters again on Day 10, when switching to Titan invalidates every
vector without a single byte of source text changing.

---

## 4. Defects found and fixed

| # | Defect | How it presented | Why it mattered |
|---|---|---|---|
| 1 | Flyway never ran | App started cleanly against an empty schema | Boot 4 moved autoconfiguration into per-technology modules; bare `flyway-core` is on the classpath but unwired. Found only when ingest hit `relation "document" does not exist`. Fixed with `spring-boot-starter-flyway`. |
| 2 | 10 non-documentation files indexed | `https://kubernetes.io/README/` — a 404 that looks authoritative | `git sparse-checkout --cone` always includes the repository root. Now filtered to `content/en/docs/`. |
| 3 | Parser fix didn't reach existing rows | Re-ingest reported `0 written`, title stayed wrong | See §3.5. The reassuring log line was the problem. |
| 4 | Error-code titles unusable | `errcodes-appendix#23505` | Now `SQLSTATE 23505 — unique_violation`. Synthesised rows have no frontmatter to derive a title from. |

Defects 1 and 3 share a shape worth naming: **both produced a success message while doing
nothing.** Neither was detectable by reading logs or running the unit tests; both required
inspecting the database.

---

## 5. Environment operations

Migration from Windows to Fedora 44 on WSL2 completed. Measured justification, same
machine, same dependency cache:

| Location | `clean build` | user CPU |
|---|---|---|
| `~/opsrag` (ext4) | 5.6s | 15.6s |
| `/mnt/c/...` (9p) | 14.5s | 15.7s |

Identical CPU time — the 2.6× gap is entirely I/O across the 9p boundary. The stronger
argument was not speed: `core.fileMode` is `false` on the Windows clone, so exec bits
cannot be managed there, which is what let `gradlew` be committed as `100644`.

GPU passthrough verified end to end: `/dev/dxg` → `libcuda.so.1` in the linker cache →
container runtime → `ollama ps` reporting `100% GPU`. Ollama sees **6.9 GiB available of
8.0 GiB**; the Windows desktop holds the rest. Plan Day 4 against 6.9, not 8.

Three environment fixes, all machine-local and none in the repository:

- **Avast TLS interception** broke every Java HTTPS handshake on Windows, presenting as
  `Plugin ... was not found`. Does not affect WSL2 — confirmed by clean Gradle resolution
  in Fedora with no workaround.
- **WSLInterop binfmt was unregistered** because `systemd=true` clears it, so no Windows
  binary could execute from Fedora. Registered persistently via `/usr/lib/binfmt.d/`.
- **Git credential helper** now reuses Windows GCM at its 8.3 short path; git splits the
  helper string on whitespace, so `Program Files` fails even quoted.

---

## 6. Documentation audit

Checked against the running system, not against intent.

| Document | Finding |
|---|---|
| `CLAUDE.md` | Accurate. Corrected "730 files" → 730 documents (468 Markdown pages + 262 error-code rows). |
| `README.md` | Accurate. Quick-start commands verified; the ingest invocation parses correctly as a non-option argument. |
| `NOTICE.md` | Accurate. Attribution matches what is actually ingested now that the filter restricts to `content/en/docs`. |
| `DESIGN.md` §3 | **Corrected.** Counts were estimates (~250/~60/~250); now measured (403/76/262) with a note on why fetched and ingested differ. |
| `DESIGN.md` §5 | **Corrected.** The `document` DDL omitted `embedding_model`, which `V1__init.sql` has and §8's whole argument depends on. |
| `DESIGN.md` §6 | **Corrected.** "Drop Hugo shortcodes" replaced, with the three-group warning. |
| `DESIGN.md` §6 | **Corrected.** "~250 tiny chunks" → 262. |

---

## 7. Open items for Day 3

**1. Eval seed paths do not match stored paths.** Three of the five seed questions in
`eval/questions.jsonl` will score zero regardless of retrieval quality:

| Seed `expected_paths` | Stored `document.path` |
|---|---|
| `kubernetes/concepts/configuration/manage-resources-containers.md` | `kubernetes/content/en/docs/concepts/configuration/manage-resources-containers.md` |

Only `postgres/errcodes-appendix#23505` matches. The seeds are marked *"SEED EXAMPLE —
verify the path against the fetched corpus before trusting it"*, so they are doing their
job as placeholders. Two ways to resolve, and it is your call because the questions are
yours:

- **(a)** Write `expected_paths` with the full `kubernetes/content/en/docs/...` prefix.
- **(b)** Strip `content/en/docs/` when building the path key, so keys read
  `kubernetes/concepts/...`. Shorter, and `content/en/docs` is Hugo repository structure
  rather than anything meaningful. This is the format the seeds already assume.

**(b)** is the recommendation. It is a small change in `CorpusReader` plus a re-ingest,
and it is much cheaper now than after 30 questions are written against the long form.

**2. Corpus is 698 documents against DESIGN §15's 300 cap.** 262 are single-line error
codes, so the real load is 436 Markdown pages. Whether that is tolerable is a Day 4
measurement, not a Day 3 decision.

**3. `IngestProperties` binds `target-chunk-tokens`, `overlap-tokens` and
`max-chunk-tokens` but nothing consumes them yet.** They are wired and waiting for the
chunker.

**4. `docs/adr/001-chunking.md` is due on Day 3** per DESIGN §14 — why 400 tokens and not
2000, what degrades and through what mechanism. Yours to write, unaided, before review.
