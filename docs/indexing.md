# Repository indexing

How CodeSentinel picks, fetches, decodes, embeds and pays for repository files. Code: `indexing/` and `github/`.

## 1. Which files, and the `max-files` cap

`IndexableFiles` decides what is indexed (Java, README / docs, build and config files, SQL, small JSON; never `.env`,
keys, secrets, lockfiles, build output or, unless `app.indexing.include-tests=true`, tests).

Python (`.py`), JavaScript (`.js`, `.jsx`, `.mjs`, `.cjs`), TypeScript (`.ts`, `.tsx`, not `.d.ts`) and Go (`.go`)
sources are indexed in line windows, with their language in `code_chunks.language`; they have no symbols yet.
`pyproject.toml`, `requirements.txt`, `setup.cfg` and `go.mod` are indexed as config. For these languages the index
also skips:

- dependency and tool directories: `node_modules`, `bower_components`, `__pycache__`, `.mypy_cache`,
  `.pytest_cache`, `.tox`, `.venv`, `.next`, `.nuxt` anywhere; `venv`, `env`, `vendor`, `third_party` and `coverage`
  for these sources only (Java repositories keep their config and docs there); `dist`, `build` and `out` outside
  `src/`, as for Java;
- bundled, generated and declaration files: `*.min.*`, `*.bundle.js`, `*.d.ts`, `*.pb.go`, `*_pb2.py`,
  `*.generated.*`, `go.sum` and the lockfiles;
- third-party scripts copied into a Java web app (`src/main/resources/static|public/`, `src/main/webapp/`) in a
  `lib`, `libs`, `vendor` or `plugins` folder or named after a well-known library (jQuery, Bootstrap, React...);
- their tests (`test`, `tests`, `__tests__`, `spec` directories, `test_*.py`, `*_test.py`, `conftest.py`,
  `*_test.go`, `*.test.*`, `*.spec.*`) unless `include-tests` is on;
- after fetching, a file that marks itself generated in its first 10 lines (`@generated`, or "generated ... do not
  edit") or looks minified (longest line over 1,000 characters and average line over 200). These still take a place
  under the cap; each job logs how many were skipped.

When a repository has more eligible files than `app.indexing.max-files` (default 500), the cap keeps the most
useful ones:

1. **Tiers**: source code (every non-test `.java`, `.py`, `.js`, `.ts` and `.go`) → tests of the new languages
   (only with `include-tests`) → build and config (`pom.xml`, `build.gradle*`,
   `application*.yml/properties`, compose files, `Dockerfile`, other YAML / XML / JSON) → README and docs → SQL and
   everything else.
2. **Spread**: within a tier, files are taken round-robin across top-level directories (modules) and, inside a
   module, across directories (packages). A module that sorts first with 600 files cannot crowd out the others.

Nothing is dropped silently: the job records `skippedFiles`, `limitReached` and `skippedSample` (the first 50 skipped
paths, no contents). The Repositories page shows "Indexed 500 of 812 files. 312 files were skipped (file limit)." with
an expandable list. Raise `max-files` (each extra file can cost embedding tokens) or accept the skipped files.

## 2. Fetching from GitHub

* One recursive tree call, then one blob call per file, with up to `app.indexing.fetch-concurrency` (default 4)
  in flight. Results are processed in the capped order, so the chunk order and the progress counter are unchanged.
* The token is read from `TokenVault` by the job's user id (no SecurityContext), on the worker threads too; it is never
  logged.
* **Retried** (`GitHubRetrier`): 429, a rate-limit 403 (`X-RateLimit-Remaining: 0` or `Retry-After`), 502/503/504,
  connection errors and timeouts. A rate limit waits exactly as GitHub says (`Retry-After`, else
  `X-RateLimit-Reset`), otherwise exponential backoff (1 s, 2 s, 4 s ...) with jitter. A rate limit closes a gate for
  every worker of the job, so parallel fetches do not keep hitting GitHub.
* **Never retried**: 401, 404, a permission 403. The job fails at once with the existing safe error.
* **Caps**: `app.indexing.github-retry.max-wait` (60 s, a single wait), `max-total` (5 min per job),
  `max-attempts` (5 per request). Beyond them the job fails with "GitHub rate limit reached, try again after HH:MM
  UTC." instead of hanging.
* A zipball / tarball download was considered and not used: it pulls the whole repository (tests, assets,
  binaries), needs zip-slip and size protection and temp-file handling, and is not simpler than per-file fetching now
  that unchanged chunks are not re-embedded.

## 3. Bytes to text

`BlobDecoder`: a BOM decides (UTF-8, UTF-16 LE, UTF-16 BE; the BOM is dropped). Any NUL byte means binary (PostgreSQL
text cannot store NUL). Otherwise strict UTF-8; if that fails, mostly-control-character bytes are binary, anything else
is decoded as windows-1252. Binary files are skipped and counted (`skippedBinary`, shown in the UI); there is no
refill from the files after the cap. Secret masking runs on the decoded text, as before.

## 4. Embedding reuse

Reuse key: `(repo_id, embedding_model, content_hash)`, where `content_hash` is SHA-256 of the exact text that is
embedded (after index-time secret masking; it includes the file path and symbol). Before embedding, the job loads the
stored vectors of its own repository with the same model and the same hashes (`idx_code_chunks_reuse`, V12) and
embeds only the misses; equal texts in one job are embedded once. Another repository's or another model's vectors are
never used.

`ChunkEmbedder.EMBEDDING_FORMAT_VERSION` (now `1`) is folded into the hash only once it is bumped, so existing rows
stay reusable (no re-embed). Bump it when anything changes a vector for the same text and model; every
hash then changes and the next index re-embeds everything once.

A full re-index embeds first and replaces the repository's chunks in one transaction at the end; an incremental
(webhook) re-index replaces the touched files in one transaction. A failure (GitHub, budget, provider) before that
leaves the previous index untouched. Each job records `chunksReused`, `chunksEmbedded` and `embeddingTokens`.

## 5. Cost limits

* `POST /api/repos/{id}/index`: 404 if the repository is not yours, 409 `INDEX_JOB_ALREADY_ACTIVE` while a job is
  queued or running (this does not use the quota), then 429 `RATE_LIMITED` + `Retry-After` above
  `app.rate-limit.index.max-requests` per `app.rate-limit.index.window` (default 5 per hour, Redis keys
  `codesentinel:ratelimit:index:*`, the chat limiter's implementation and error shape).
* Daily indexing budget per user: `app.budget.daily-index-tokens-per-user` (`APP_DAILY_INDEX_TOKENS_PER_USER`, default
  2,000,000), separate from the chat budget (Redis keys `codesentinel:index-budget:*`). Before the first embedding
  call a job reserves the estimated tokens of the chunks it still has to embed (characters / 3, rounded up); reused
  chunks cost nothing. The reservation is settled at the provider-reported usage when available. Over budget: the job
  fails with `INDEX_BUDGET_EXCEEDED` and makes no embedding call; the previous index stays. The index endpoint also
  refuses early (429 `INDEX_BUDGET_EXCEEDED` + `Retry-After` until 00:00 UTC) when nothing is left today. Redis down:
  fail closed (503 `TOKEN_BUDGET_UNAVAILABLE` / failed job), no embedding call.
* Webhook (incremental) jobs are charged to the repository owner. Over budget the job fails once with the reason, the
  repository stays READY, and nothing retries it.
* A failed manual re-index of a repository that still has its complete previous index puts the repository back to
  READY; the job keeps the reason and the UI shows "Last re-index failed: <reason>". A failed first index stays FAILED.

## 6. Configuration

| Key | Default | Env variable |
|---|---|---|
| `app.indexing.max-files` | `500` | – |
| `app.indexing.max-file-bytes` | `200000` | – |
| `app.indexing.fetch-concurrency` | `4` (1..16) | `APP_INDEX_FETCH_CONCURRENCY` |
| `app.indexing.github-retry.max-wait` | `60s` | – |
| `app.indexing.github-retry.max-total` | `5m` | – |
| `app.indexing.github-retry.max-attempts` | `5` | – |
| `app.rate-limit.index.max-requests` | `5` | `APP_INDEX_RATE_LIMIT` |
| `app.rate-limit.index.window` | `1h` | – |
| `app.budget.daily-index-tokens-per-user` | `2000000` | `APP_DAILY_INDEX_TOKENS_PER_USER` |

Migration V12 (additive): `index_jobs.skipped_sample text[]` (≤ 50), `skipped_binary`, `chunks_reused`,
`chunks_embedded`, `embedding_tokens`, and the index `idx_code_chunks_reuse (repo_id, embedding_model, content_hash)`.
