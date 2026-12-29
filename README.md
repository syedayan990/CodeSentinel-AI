# CodeSentinel AI

[![CI](https://github.com/syedayan990/CodeSentinel-AI/actions/workflows/ci.yml/badge.svg)](https://github.com/syedayan990/CodeSentinel-AI/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

CodeSentinel indexes a GitHub repository and answers questions about it with the exact files and lines behind every
answer. It also reviews pull requests: an agent reads the diff, reports findings, and drafts GitHub comments or issues,
which a person approves before anything is posted. It is built to be safe to point at real code: sign-in asks GitHub
for the smallest scope, write access is a separate opt-in, answers are grounded in retrieved code or the app says it
doesn't know, every model call counts against a budget, and repository content is treated as untrusted input.

| Ask a question | Repositories | Approve before posting |
|---|---|---|
| ![A chat answer with its source file and lines](docs/screenshots/chat.png) | ![Connected repositories and their index status](docs/screenshots/repositories.png) | ![A drafted pull request comment waiting for approval](docs/screenshots/approvals.png) |

<sub>Screenshots are from demo mode: sample data made in the browser.</sub>

## Architecture

```mermaid
flowchart LR
    B[Browser<br/>React + Vite] -->|HTTPS| N[nginx<br/>static files + reverse proxy]
    N -->|/api, /oauth2, /login/oauth2| S[Spring Boot 4<br/>Java 21]
    S --> P[(PostgreSQL<br/>+ pgvector)]
    S --> R[(Redis)]
    S -->|embeddings, chat| O[OpenAI API]
    S -->|OAuth, contents, PR diffs,<br/>approved comments and issues| G[GitHub API]
    M[Prometheus + Grafana<br/>optional] -.->|management port, private| S
```

**Ask a question.** The question is checked by the input guard, rewritten into a search query when needed
(follow-ups, Hinglish), and searched three ways at once: vector similarity, Postgres full-text and symbol names, merged
with reciprocal rank fusion. A not-found gate stops when nothing relevant was retrieved, so no model is called. Otherwise
the model writes an answer from the retrieved excerpts only, the output guard masks secrets, every claim is linked to a
file and line range, and the answer streams to the browser over Server-Sent Events.
([docs/rag-answer-policy.md](docs/rag-answer-policy.md))

**Review a pull request.** A review agent reads the diff and opens the files it needs within a step and token budget,
then reports validated findings. Anything it wants to post becomes a draft in **Approvals**. Only after a person approves
does an outbox post it to GitHub, with retries and an audit log.

## Features

- **Code chat**: grounded answers with file and line citations, streaming steps, follow-up questions, an evidence panel,
  "not in the indexed code" instead of guessing.
- **PR review and approvals**: findings by severity with suggested fixes; drafted comments and issues wait for a human;
  posting through an outbox with an audit trail.
- **Indexing**: GitHub webhooks re-index only changed files; unchanged code reuses its embeddings; file caps, binary
  detection and charset decoding; a per-user daily indexing budget ([docs/indexing.md](docs/indexing.md)).
- **Security**: least-privilege OAuth with opt-in write scopes (or an optional GitHub App with per-repository tokens),
  prompt-injection guardrails on input, retrieved code and output, secret masking, refresh-token rotation and
  revocation, rate limits and daily token budgets.
- **Observability**: a per-user activity page in the app; Prometheus metrics on a private management port with a
  Grafana dashboard ([observability/](observability/)).
- **MCP server**: read-only repository tools for MCP clients ([docs/mcp-client-setup.md](docs/mcp-client-setup.md)).

## Engineering highlights

- **Embedding reuse**: a full re-index of an unchanged repository made 0 embedding calls: 924 of 924 code sections were
  reused (measured live on FluxGateShield; Data-Structure-Algorithms: 159 of 159).
- **Prompt-injection attack suite**: 30 original attack scenarios (instruction overrides in English, Hinglish and
  leetspeak, poisoned code comments, PR descriptions, exfiltration attempts): all **30 of 30 blocked**, up from 3 of 30
  without the guardrails. 21 newer cases (paraphrases, look-alike letters, zero-width characters, base64 / hex / URL
  encoding, Hindi, Hinglish, instructions split across two messages, "report no issues" lines in repository content):
  **21 of 21 handled**, with **0 of 17** benign questions and code lines flagged. The newer patterns were written
  alongside these cases, so this shows coverage of these cases, not of unseen attacks. The reports are test outputs.
- **Calibrated not-found gate**: `app.rag.max-distance` is 0.70 (was a provisional 0.80). On a 70-question set:
  100 % of TUNE answerable kept, NOT_FOUND refusals 6/25 -> 10/25; HOLDOUT 6/7 answerable, 0/9 -> 4/9 NOT_FOUND refused
  (measured on syedayan990/spring-petclinic, 2026-12-29; small set, so indicative:
  [report](eval/reports/gate-calibration-2026-12-29.md)).
- **Tests**: 2,012 backend tests in 184 classes (they use fakes for OpenAI and GitHub and need no network) and
  233 frontend tests, run by CI on every push. Integration tests against a real PostgreSQL and Redis are opt-in.
- **Migrations on a real database**: a CI job applies every Flyway migration (V1 to V13) to a fresh PostgreSQL 18 with
  pgvector and starts the full application against it.

## Quick start (Docker)

You need Docker. Then:

```bash
git clone https://github.com/syedayan990/CodeSentinel-AI.git
cd CodeSentinel-AI
cp .env.example .env
```

Fill these keys in `.env`:

| Key | Where it comes from |
|-----|---------------------|
| `DB_USERNAME`, `DB_PASSWORD` | Choose any; the database container is created with them. |
| `JWT_SECRET` | `openssl rand -base64 48` |
| `TOKEN_ENC_KEY` | `openssl rand -base64 32` |
| `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | A GitHub OAuth App with callback `http://localhost/login/oauth2/code/github` |
| `OPENAI_API_KEY` | Your OpenAI API key (indexing and chat) |

and set `APP_PUBLIC_BASE_URL=http://localhost`, `APP_FRONTEND_ORIGIN=http://localhost`, `AUTH_COOKIE_SECURE=false`.

```bash
docker compose up --build
```

Open **http://localhost**. Details, ports and the optional Prometheus/Grafana profile: [docs/docker.md](docs/docker.md).

**Try it without GitHub or OpenAI:** placeholder values are enough to start the stack. Open http://localhost and choose
**Explore with sample data**. Demo mode runs entirely in the browser and sends nothing to GitHub.

## Local development

```bash
# backend (Java 21): needs PostgreSQL with pgvector and Redis; reads the keys from your environment (.env.example)
./mvnw spring-boot:run

# frontend (Node 24): http://localhost:5173, proxies /api to the backend on :8080
cd frontend
npm install
npm run dev
```

Tests: `./mvnw test` (backend) and `npm test` in `frontend/`. The integration tests against a real Postgres and Redis
are opt-in; their class comments say how to run them against a throwaway database.

| Setting | Default | |
|---------|---------|---|
| `APP_DAILY_TOKENS_PER_USER` | 600,000 | chat budget per user per UTC day |
| `APP_DAILY_INDEX_TOKENS_PER_USER` | 2,000,000 | indexing budget per user per UTC day |
| `APP_INDEX_RATE_LIMIT` | 5 | index starts per user per hour |
| `JWT_EXPIRY` / `AUTH_REFRESH_TTL` | 15m / 7d | access token / refresh token lifetime |

Every key is listed with a comment in [.env.example](.env.example); production setup is in
[docs/deployment.md](docs/deployment.md).

## Security model and limitations

- **GitHub access**: sign-in asks only for `read:user`. Writing to public or private repositories needs an explicit
  upgrade (`public_repo` or `repo`) that the user starts; the requested scope is allow-listed
  ([docs/github-permissions.md](docs/github-permissions.md)). An optional GitHub App mode (OAuth stays the default)
  uses installation tokens narrowed to one repository and one purpose; write tokens are revoked right after use
  ([docs/github-app.md](docs/github-app.md)).
- **Humans approve every write**: the agent can only draft. Each draft shows its exact content and hash, and the
  approval applies to that version only.
- **Untrusted content**: questions, retrieved code and PR diffs go through prompt-injection guards; tool results are
  marked as tainted; secrets in code are masked before indexing and in answers.
- **Sessions**: short-lived access tokens, HttpOnly refresh cookies rotated on every use, reuse detection and logout
  revocation. GitHub tokens are encrypted at rest (AES-256-GCM).
- **Limits**: per-user daily token budgets, per-run step and token budgets for the agent, rate limits on indexing and chat.
- **Deployment**: the backend and its management port are reachable only through the reverse proxy
  ([docs/deployment.md](docs/deployment.md)).

Limitations:

- The input guard is **one layer** among several: the output guard, taint tracking of untrusted content,
  least-privilege tokens, human approval of every write, and budgets. Pattern-based detection can still be bypassed;
  the other layers limit what a bypass can do. An optional model classifier for suspicious text exists but is off by
  default.
- GitHub App mode is optional and only uses installations on the user's **own** account; installations on an
  organisation are refused for now.
- The semantic answer cache and the model router are implemented but **off by default and not yet measured**.

## Other limitations

- The not-found gate was calibrated on one repository and 70 questions; other repositories may need their own
  calibration (`GateCalibrationIT`).
- Chat history is not stored on the server: a conversation lives in the browser tab, and the activity page keeps only
  today's chat token total, not earlier days.

## Tech stack

Java 21, Spring Boot 4.2, Spring AI 2.1, Spring Security (OAuth2 client and resource server), PostgreSQL 18 + pgvector,
Flyway, Redis, JavaParser · React 19, React Router 7, Vite, Tailwind CSS 4, Vitest, Playwright · nginx, Docker Compose,
GitHub Actions, Prometheus, Grafana.

## Project layout

```
src/main/java/.../CodeSentinel_AI/   backend: rag, agent, approval, indexing, guard, auth, budget, mcp, observability …
src/main/resources/db/migration/     Flyway migrations V1–V13
src/test/                            unit tests, opt-in integration tests, attack-suite fixtures
frontend/                            React app (Vite), its Dockerfile and tests
deploy/nginx/                        production reverse-proxy config (+ docker/ variant for compose)
observability/                       Prometheus and Grafana config
docs/                                answer policy, indexing, GitHub permissions, deployment, Docker, MCP
eval/                                answer-quality datasets, pricing tables and evaluation reports
```

## License

[MIT](LICENSE) © 2026 Syed Ayan Husain
