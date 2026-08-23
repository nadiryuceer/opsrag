#!/usr/bin/env bash
#
# Fetch the OpsRAG corpus. Nothing here is committed to the repository; this
# script is the reproducible source of truth.
#
# Every source is pinned. The resolved commit SHAs are recorded in
# corpus/MANIFEST.txt so evaluation runs stay comparable over time — an unpinned
# corpus silently invalidates every score you have already recorded.
#
# Usage:  ./scripts/fetch-corpus.sh [--force]

set -euo pipefail

CORPUS_DIR="${OPSRAG_CORPUS_DIR:-./corpus}"
MANIFEST="${CORPUS_DIR}/MANIFEST.txt"

# Pinned to exact commit SHAs, not branch names. A branch name resolves to
# whatever happens to be at its tip on the day you run this, so two eval runs
# weeks apart would score different corpora without anything appearing to be
# wrong. Change these deliberately, and re-baseline the evals when you do.
K8S_REPO="https://github.com/kubernetes/website.git"
K8S_SHA="${K8S_SHA:-ec9ee723dc1fe1d9cb81bf547a29d7f5a13cccb7}"
K8S_PATHS=("content/en/docs/concepts" "content/en/docs/tasks")

ISTIO_REPO="https://github.com/istio/istio.io.git"
ISTIO_SHA="${ISTIO_SHA:-4af17916811597eb984b29fa11f1da20013f4787}"
ISTIO_PATHS=("content/en/docs/ops")

PG_ERRCODES_URL="https://www.postgresql.org/docs/current/errcodes-appendix.html"

if [[ "${1:-}" == "--force" ]]; then
  echo "==> Removing existing corpus"
  rm -rf "${CORPUS_DIR}"
fi

if [[ -d "${CORPUS_DIR}" ]]; then
  echo "Corpus already present at ${CORPUS_DIR}. Re-run with --force to refetch."
  exit 0
fi

mkdir -p "${CORPUS_DIR}"
: > "${MANIFEST}"

# ---------------------------------------------------------------------------
# sparse_clone <name> <repo-url> <ref> <path>...
#
# Sparse checkout keeps this to tens of megabytes instead of the full history of
# two large documentation repositories.
# ---------------------------------------------------------------------------
sparse_clone() {
  local name="$1" repo="$2" sha="$3"; shift 3
  local dest="${CORPUS_DIR}/${name}"

  echo "==> Fetching ${name} (${sha})"

  # git clone --branch accepts branch and tag names only, never a raw SHA, so a
  # commit-pinned fetch has to be assembled by hand: init, then fetch that one
  # commit. GitHub permits fetching an arbitrary reachable SHA; --depth 1 keeps
  # it to a single commit and --filter=blob:none defers blobs until checkout.
  mkdir -p "${dest}"
  git -C "${dest}" init --quiet
  git -C "${dest}" remote add origin "${repo}"
  git -C "${dest}" sparse-checkout init --cone
  git -C "${dest}" sparse-checkout set "$@"

  if ! git -C "${dest}" fetch --quiet --depth 1 --filter=blob:none origin "${sha}"; then
    echo "ERROR: could not fetch ${sha} from ${repo}." >&2
    echo "       The commit may have been removed by a force-push or GC." >&2
    exit 1
  fi

  git -C "${dest}" checkout --quiet FETCH_HEAD

  local resolved
  resolved="$(git -C "${dest}" rev-parse HEAD)"
  if [[ "${resolved}" != "${sha}" ]]; then
    echo "ERROR: expected ${sha} but resolved ${resolved}" >&2
    exit 1
  fi
  printf '%-12s %s %s\n' "${name}" "${resolved}" "${repo}" >> "${MANIFEST}"

  # The .git directory is 10x the size of the content we want. Drop it, but only
  # after the SHA is recorded.
  rm -rf "${dest}/.git"

  local count
  count="$(find "${dest}" -name '*.md' -type f | wc -l | tr -d ' ')"
  echo "    ${count} markdown files"
}

sparse_clone "kubernetes" "${K8S_REPO}"   "${K8S_SHA}"   "${K8S_PATHS[@]}"
sparse_clone "istio"      "${ISTIO_REPO}" "${ISTIO_SHA}" "${ISTIO_PATHS[@]}"

# ---------------------------------------------------------------------------
# PostgreSQL error codes.
#
# This is a table, not prose, and it is in the corpus for one specific reason:
# it produces ~250 chunks whose entire content is a five-character code. That is
# the adversarial case for dense retrieval, and the thing the hybrid retriever
# has to prove it can handle. See docs/DESIGN.md §6.
# ---------------------------------------------------------------------------
echo "==> Fetching PostgreSQL error codes"
mkdir -p "${CORPUS_DIR}/postgres"
curl -fsSL "${PG_ERRCODES_URL}" -o "${CORPUS_DIR}/postgres/errcodes-appendix.html"

python3 - "$@" <<'PY'
import html.parser, json, pathlib, re, sys

corpus = pathlib.Path(__import__("os").environ.get("OPSRAG_CORPUS_DIR", "./corpus"))
src = corpus / "postgres" / "errcodes-appendix.html"
out = corpus / "postgres" / "errcodes.jsonl"

class TableParser(html.parser.HTMLParser):
    """Minimal stdlib parser — avoids a BeautifulSoup dependency for one page."""
    def __init__(self):
        super().__init__()
        self.rows, self.row, self.cell = [], [], []
        self.in_cell = False

    def handle_starttag(self, tag, attrs):
        if tag in ("td", "th"):
            self.in_cell, self.cell = True, []
        elif tag == "tr":
            self.row = []

    def handle_endtag(self, tag):
        if tag in ("td", "th"):
            self.in_cell = False
            self.row.append(re.sub(r"\s+", " ", "".join(self.cell)).strip())
        elif tag == "tr" and self.row:
            self.rows.append(self.row)

    def handle_data(self, data):
        if self.in_cell:
            self.cell.append(data)

parser = TableParser()
parser.feed(src.read_text(encoding="utf-8"))

records, section = [], "Unknown"
for row in parser.rows:
    cells = [c for c in row if c]
    if len(cells) == 1 and cells[0].lower().startswith("class"):
        section = cells[0]
        continue
    if len(cells) >= 2 and re.fullmatch(r"[0-9A-Z]{5}", cells[0]):
        code, name = cells[0], cells[1]
        records.append({
            "code": code,
            "condition_name": name,
            "section": section,
            "text": f"SQLSTATE {code} — {name} — {section}",
            "url": f"https://www.postgresql.org/docs/current/errcodes-appendix.html#{code}",
        })

if not records:
    sys.exit("ERROR: parsed 0 error codes — the page structure changed, fix the parser")

with out.open("w", encoding="utf-8") as fh:
    for r in records:
        fh.write(json.dumps(r, ensure_ascii=False) + "\n")

print(f"    {len(records)} error codes -> {out}")
PY

printf '%-12s %s %s\n' "postgres" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "${PG_ERRCODES_URL}" >> "${MANIFEST}"

echo
echo "==> Corpus ready in ${CORPUS_DIR}"
echo "    Pins recorded in ${MANIFEST}:"
sed 's/^/      /' "${MANIFEST}"
