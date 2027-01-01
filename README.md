# CodeSentinel AI

[![CI](https://github.com/syedayan990/CodeSentinel-AI/actions/workflows/ci.yml/badge.svg)](https://github.com/syedayan990/CodeSentinel-AI/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Java 21](https://img.shields.io/badge/Java-21-orange)
![Spring Boot 4.2](https://img.shields.io/badge/Spring%20Boot-4.2-6DB33F)
![Spring AI 2.1](https://img.shields.io/badge/Spring%20AI-2.1-6DB33F)
![PostgreSQL + pgvector](https://img.shields.io/badge/PostgreSQL-pgvector-336791)

**A least-privilege, budget-aware AI assistant for GitHub repositories.**
Ask questions about a codebase and get answers tied to exact files and lines. Let an agent review pull requests and
draft comments, which a person approves before anything is posted.

| Ask a question | Repositories | Approve before posting |
|---|---|---|
| ![A chat answer with its source file and lines](docs/screenshots/chat.png) | ![Connected repositories and their index status](docs/screenshots/repositories.png) | ![A drafted pull request comment waiting for approval](docs/screenshots/approvals.png) |

<sub>Screenshots are from demo mode, with sample data generated in the browser.</sub>

---

## Contents

- [Why CodeSentinel](#why-codesentinel)
- [Features](#features)
- [How it works](#how-it-works)
- [Security model](#security-model)
- [Engineering highlights](#engineering-highlights)
- [Getting started](#getting-started)
- [Configuration](#configuration)
- [Testing and CI](#testing-and-ci)
- [Project structure](#project-structure)
- [Documentation](#documentation)
- [Limitations and roadmap](#limitations-and-roadmap)
- [License](#license)

---

## Why CodeSentinel

Most AI code assistants are easy to point at a repository and hard to trust with one. They guess when the answer is
not in the code, they ask for broad access tokens, they act on instructions hidden in files they read, and their cost
is unbounded.

CodeSentinel is built around the opposite defaults:

| Concern | What CodeSentinel does |
|---|---|
| Hallucinated answers | Answers come only from retrieved code, every claim cites a file and line range, and the app says "not in the indexed code" instead of guessing. |
| Broad GitHub access | Sign-in asks for `read:user` only. Write access is a separate opt-in, or an optional GitHub App issues per-repository, per-purpose tokens. |
| Autonomous writes | The agent can only draft. A person approves the exact content (pinned by hash) before an outbox posts it. |
| Prompt injection | Questions, retrieved code and PR diffs pass through layered guards; untrusted content is tracked as tainted. |
| Runaway cost | Every model call reserves tokens against a per-user daily budget before it is made; agent runs have step and token limits. |

---

## Features

**Code chat**
- Grounded answers with file and line citations, streamed over Server-Sent Events with live progress steps
- Follow-up questions with conversation context; Hinglish questions are rewritten into English search queries
- Voice input in English (India) or Hindi: speech becomes editable text in the question box, never sent on its own
- Attach an image (screenshot, UI, diagram) and ask about it: the image is read once, and its text and description
  guide the search and the answer
- Repository overview answers built from a generated repository map
- "Does this project use Kafka?" answered from the index without a model call when nothing mentions it: what the
  technology is, how many files were searched, and the dependencies the project declares; any mention goes to a
  normal cited answer instead
- Evidence panel showing what was retrieved and why the answer was (or was not) produced

**Pull request review and approvals**
- Review agent with read-only tools (diff, files, code search) under a step and token budget
- Validated findings by severity, with suggested fixes
- Drafted issues and PR comments wait in an approval center; tainted runs require an explicit risk acknowledgement
- Transactional outbox with retries, deduplication and an append-only audit log

**Indexing**
- Java files are chunked by AST (classes, methods, records); Python, JavaScript, TypeScript and Go by class and
  function, with their symbols indexed too; Markdown, YAML, SQL and XML by structure or lines
- Incremental re-indexing from GitHub push webhooks (HMAC-verified): only changed files are processed
- Content-hash embedding reuse, so unchanged code is never embedded twice
- Secret files excluded and credentials masked before embedding; retries with backoff on GitHub rate limits

### Supported languages

| Language | Extensions | Chunking | Symbols | Overview signals |
|---|---|---|---|---|
| Java | `.java` | Syntax tree: a type overview, one chunk per method | Classes, interfaces, enums, records, annotations, methods, constructors | The `@SpringBootApplication` class, `pom.xml` / Gradle |
| Python | `.py` | Structure scanner: classes and functions by indentation, with decorators and comments | Classes, methods, functions | A `[project.scripts]` target, a `__main__` guard in a program file or at the root, FastAPI / Flask apps; `pyproject.toml`, `requirements.txt`, `setup.cfg` |
| JavaScript | `.js`, `.jsx`, `.mjs`, `.cjs` | Structure scanner: functions, classes, arrow components, `obj.name = function` members | Classes, methods, functions, member functions | A server's `.listen(`, `server` / `index` / `main` / `app` files, Next.js `pages/_app` and `app/layout`; `package.json` |
| TypeScript | `.ts`, `.tsx` | As JavaScript, plus interfaces, enums, object types and namespaces | Also interfaces, enums, types, namespaces | As JavaScript |
| Go | `.go` | Structure scanner: functions, methods, structs and interfaces | Structs, interfaces, methods (by receiver), functions | `func main`, shallowest first (`cmd/*/main.go`); `go.mod` |

**Limits**
- The Python, JavaScript, TypeScript and Go scanners are heuristic, not full parsers. A file they cannot follow
  falls back to plain line windows, so nothing is lost, but it gets no symbols.
- Forms not recognised yet include nested functions, object-literal methods, one-line arrow expressions, Go grouped
  `type ( … )` declarations and `package.json` `main` / `bin` entry points.
- At most 500 files are indexed per repository (source first), and test sources are left out unless
  `include-tests` is on, so "not found" means "not found in what was indexed".

**Platform**
- GitHub OAuth sign-in, short-lived JWTs, HttpOnly refresh cookies with rotation and reuse detection
- Per-user daily token budgets for chat and indexing, rate limits on chat and indexing
- Per-user activity page, Prometheus metrics on a private management port, Grafana dashboard
- Read-only MCP server exposing repository tools to MCP clients
- One-command Docker Compose stack; demo mode that runs entirely in the browser

---

## How it works

### Architecture

```mermaid
flowchart LR
    B[Browser<br/>React 19 + Vite] -->|HTTPS| N[nginx<br/>static files + reverse proxy]
    N -->|/api, /oauth2, /login/oauth2| S[Spring Boot 4<br/>Java 21]
    S --> P[(PostgreSQL 18<br/>+ pgvector)]
    S --> R[(Redis<br/>queue, cache, budgets)]
    S -->|embeddings, chat| O[OpenAI API]
    S -->|OAuth, contents, PR diffs,<br/>approved comments and issues| G[GitHub API]
    M[Prometheus + Grafana<br/>optional] -.->|private management port| S
```

### Answering a question

```mermaid
sequenceDiagram
    participant U as User
    participant API as Chat API
    participant G as Guards
    participant R as Retrieval
    participant L as Model
    U->>API: question (+ earlier turns)
    API->>G: input guard (patterns, normalisation, decoding, thread check)
    API->>R: rewrite query if needed, then vector + full-text + symbol search
    R-->>API: candidates merged with reciprocal rank fusion
    alt nothing relevant retrieved
        API-->>U: "not in the indexed code" (no model call)
    else relevant excerpts found
        API->>L: excerpts only, within the reserved token budget
        L-->>API: streamed answer
        API->>G: output guard (mask secrets, strip leaked prompt text)
        API-->>U: answer with file and line citations (SSE)
    end
```

1. **Input guard.** The question (and the thread it belongs to) is checked for instruction overrides, prompt-leak
   attempts and hidden text, after folding look-alike letters and decoding encoded payloads.
2. **Retrieval.** Vector similarity (pgvector), Postgres full-text search and symbol-name lookup run in parallel and
   are merged with reciprocal rank fusion. Overlapping chunks are merged and capped per file.
3. **Not-found gate.** If nothing relevant was retrieved, the app answers "not in the indexed code" without calling a
   model. The distance threshold is calibrated on an evaluation set.
4. **Answer.** The model sees only the retrieved excerpts. Every factual sentence must cite an excerpt; the output guard
   masks secrets and removes leaked prompt text before the answer reaches the browser.

### Reviewing a pull request

1. The agent reads the PR diff and opens only the files it needs, within a step and token budget.
2. Findings are validated against the diff before they are stored.
3. Anything the agent wants to post becomes a draft with its exact content and hash.
4. A person approves (or rejects) the draft. Runs that touched suspicious content need an explicit risk acknowledgement.
5. An outbox posts the approved version to GitHub, retries on failure, and writes an audit record.

---

## Security model

- **GitHub access.** Sign-in requests only `read:user`. Writing to repositories needs an explicit, user-started scope
  upgrade from an allow-list ([docs/github-permissions.md](docs/github-permissions.md)). In the optional GitHub App
  mode, every call uses an installation token narrowed to one repository and one purpose, and write tokens are revoked
  right after use ([docs/github-app.md](docs/github-app.md)).
- **Human approval for every write.** The agent cannot post on its own. Approval applies to one exact version of a draft.
- **Untrusted content.** Repository files, PR diffs and earlier chat turns are treated as data, never as instructions.
  Instruction-like lines aimed at automated reviewers are quarantined before the model reads them, and the run is
  marked as tainted.
- **Secrets.** Credentials found in code are masked before indexing and again in answers. GitHub tokens are encrypted at
  rest with AES-256-GCM.
- **Sessions.** Short-lived access tokens, HttpOnly refresh cookies rotated on every use, reuse detection and server-side
  revocation.
- **Cost limits.** Per-user daily token budgets reserved before each model call, per-run budgets for the agent, rate
  limits on chat and indexing.
- **Deployment.** The backend and its management port are reachable only through the reverse proxy
  ([docs/deployment.md](docs/deployment.md)).
- **Image input.** Off unless enabled. The image goes to the model provider once, only to read its text, and is
  never stored or logged. The read text is sent with the question as separate, untrusted context: it is never shown
  as or merged into the question, and the input guard checks it when it is read and again when it is sent.
- **Voice input.** Speech recognition runs in the browser. Chrome and Edge send the audio to the browser vendor's
  speech service; CodeSentinel never receives or stores audio. The text appears in the question box, where the user
  can read and edit it before sending.

---

## Engineering highlights

All numbers below were measured; links point to the reports where they exist.

| Area | Result |
|---|---|
| Embedding reuse | A full re-index of an unchanged repository made 0 embedding calls: 924 of 924 code sections reused (FluxGateShield); 159 of 159 on a second repository. |
| Prompt-injection suite | 30 original attack scenarios: 30 blocked with the guardrails, 3 without them. |
| Extended attack cases | 21 of 21 handled (paraphrases, look-alike letters, zero-width characters, base64 / hex / URL encoding, Hindi, Hinglish, split instructions), with 0 of 17 benign inputs flagged. These patterns were written alongside the cases, so this measures coverage of these cases, not of unseen attacks. |
| Not-found gate calibration | Threshold set to 0.70 on a 70-question set: 100 % of answerable TUNE questions kept, NOT_FOUND refusals 6/25 → 10/25; HOLDOUT 6/7 answerable kept, NOT_FOUND 0/9 → 4/9 ([report](eval/reports/gate-calibration-2026-12-29.md)). |
| Test suite | More than 2,000 backend tests and 262 frontend tests, run in CI on every push. |
| Real-database checks | 15 integration test classes (241 tests) run in CI against throwaway PostgreSQL 18 + pgvector and Redis, including every Flyway migration (V1–V13) and full-application startup. |

---

## Getting started

### Option 1: Docker Compose

Requirements: Docker.

```bash
git clone https://github.com/syedayan990/CodeSentinel-AI.git
cd CodeSentinel-AI
cp .env.example .env
```

Fill these keys in `.env`:

| Key | Where it comes from |
|-----|---------------------|
| `DB_USERNAME`, `DB_PASSWORD` | Choose any values; the database container is created with them. |
| `JWT_SECRET` | `openssl rand -base64 48` |
| `TOKEN_ENC_KEY` | `openssl rand -base64 32` |
| `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | A GitHub OAuth App with callback URL `http://localhost/login/oauth2/code/github` |
| `OPENAI_API_KEY` | Your OpenAI API key (used for indexing and chat) |

Also set:

```
APP_PUBLIC_BASE_URL=http://localhost
APP_FRONTEND_ORIGIN=http://localhost
AUTH_COOKIE_SECURE=false
```

Then start the stack:

```bash
docker compose up --build
```

Open http://localhost. Ports, the Windows `localhost` note and the optional Prometheus/Grafana profile are described in
[docs/docker.md](docs/docker.md).

### Option 2: Demo mode (no GitHub or OpenAI account)

Placeholder values in `.env` are enough to start the stack. Open http://localhost and choose
**Explore with sample data**. Demo mode runs entirely in the browser and sends nothing to GitHub or OpenAI.

### Option 3: Local development

```bash
# Backend (Java 21). Needs PostgreSQL with pgvector and Redis; reads keys from the environment (see .env.example)
./mvnw spring-boot:run

# Frontend (Node 24). Runs on http://localhost:5173 and proxies /api to the backend on :8080
cd frontend
npm install
npm run dev
```

---

## Configuration

Every key is listed with a comment in [.env.example](.env.example). The most useful ones:

| Setting | Default | Meaning |
|---------|---------|---------|
| `APP_DAILY_TOKENS_PER_USER` | 600,000 | Chat token budget per user per UTC day |
| `APP_DAILY_INDEX_TOKENS_PER_USER` | 2,000,000 | Indexing token budget per user per UTC day |
| `APP_INDEX_RATE_LIMIT` | 5 | Index starts per user per hour |
| `JWT_EXPIRY` / `AUTH_REFRESH_TTL` | 15m / 7d | Access token / refresh token lifetime |
| `CODESENTINEL_GITHUB_AUTH_MODE` | `oauth` | `app` switches repository access to the GitHub App |
| `CODESENTINEL_GUARD_CLASSIFIER_ENABLED` | `false` | Optional model classifier for suspicious input |
| `CODESENTINEL_IMAGE_INPUT_ENABLED` | `false` | Image input in chat (attach, paste or drop a PNG or JPEG) |
| `CODESENTINEL_IMAGE_MODEL` | `gpt-5.4-mini` | Model that reads images; it must accept image input |
| `codesentinel.multimodal.image.max-image-tokens` | 4000 | Tokens reserved per image before the call, settled at the reported usage (raise it for models that bill images higher, such as gpt-4o-mini) |

Models used by default: `gpt-5.4-mini` for answers, `gpt-5.4-nano` for query rewriting, `text-embedding-3-small` for
embeddings.

---

## Testing and CI

```bash
./mvnw test          # backend unit tests (fakes for OpenAI and GitHub, no network needed)
cd frontend
npm test             # frontend tests (Vitest)
npm run lint
```

The integration tests against a real PostgreSQL and Redis are opt-in locally; their class comments explain how to run
them against a throwaway database.

GitHub Actions runs four jobs on every push and pull request:

| Job | What it checks |
|-----|----------------|
| Backend tests | All backend unit tests and the prompt-injection attack suite (report uploaded as an artifact) |
| Backend integration tests | 15 classes against throwaway PostgreSQL + pgvector and Redis, each on a fresh database |
| Frontend | Lint, build and Vitest |
| Docker images | `docker compose config` and both image builds |

---

## Project structure

```
src/main/java/io/github/syedayan990/codesentinel/
    rag/            question answering: retrieval, not-found gate, prompts, streaming
    agent/          PR review agent, tools, run budgets
    action/         drafts, approvals, outbox, GitHub writes
    indexing/       chunking, embedding, incremental re-index
    guard/          input/output guards, injection detection, taint tracking
    auth/           OAuth sign-in, JWT, refresh sessions
    budget/         daily token ledger and model-call budgets
    github/         GitHub client, GitHub App tokens
    mcp/            read-only MCP server tools
    observability/  metrics and health
src/main/resources/db/migration/   Flyway migrations V1–V13
src/test/                          unit tests, opt-in integration tests, attack-suite fixtures
frontend/                          React app, its Dockerfile and tests
deploy/nginx/                      production reverse-proxy config (+ Docker Compose variant)
observability/                     Prometheus and Grafana config
docs/                              design and operations documentation
eval/                              evaluation datasets, pricing tables and reports
```

---

## Documentation

| Document | Contents |
|----------|----------|
| [docs/rag-answer-policy.md](docs/rag-answer-policy.md) | How answers are produced, the settings that control them, calibration |
| [docs/indexing.md](docs/indexing.md) | File selection, chunking, embedding reuse, budgets and retries |
| [docs/github-permissions.md](docs/github-permissions.md) | OAuth scopes, what each allows, residual risk |
| [docs/github-app.md](docs/github-app.md) | Optional GitHub App mode and its exact permissions |
| [docs/deployment.md](docs/deployment.md) | Production deployment behind nginx |
| [docs/docker.md](docs/docker.md) | Docker Compose setup and options |
| [docs/mcp-client-setup.md](docs/mcp-client-setup.md) | Connecting an MCP client |
| [observability/README.md](observability/README.md) | Metrics and dashboards |
| [eval/quality/README.md](eval/quality/README.md) | Answer-quality evaluation |

---

## Limitations and roadmap

**Known limitations**
- The input guard is one layer among several (output guard, taint tracking, least-privilege tokens, human approval,
  budgets). Pattern-based detection can still be bypassed; the other layers limit what a bypass can do.
- The not-found gate was calibrated on one repository and 70 questions; other repositories may need their own
  calibration (`GateCalibrationIT`).
- GitHub App mode uses installations on the user's own account only; organisation installations are not supported yet.
- The semantic answer cache and the model router are implemented but off by default and not yet measured.
- Chat history lives in the browser tab and is not stored on the server.
- Voice input is not available in Firefox, which does not support the Web Speech API.

**Roadmap**
- Ask questions by voice or with an image (done)
- Measure the semantic cache and the model router on a real workload
- GitHub App installations on organisations
- A hosted demo

---

## License

[MIT](LICENSE) © 2026 Syed Ayan Husain