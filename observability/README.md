# CodeSentinel AI: local Prometheus + Grafana (Part 12)

Development-only monitoring for CodeSentinel AI on Windows (Docker Desktop). Nothing here is started
automatically.

## How metrics leave the app

| Port | What | Who may reach it |
|---|---|---|
| `8080` | the application (`/api/**`, webhooks, OAuth). The only port tunnelled by ngrok. | public through ngrok |
| `8081` (`MANAGEMENT_PORT`) | Spring Boot Actuator: `/actuator/health`, `/actuator/info` (public, as before) and `/actuator/prometheus` (HTTP Basic, user `prometheus`) | this PC and Docker only. **Never tunnel it** |
| `9090` | Prometheus UI | `127.0.0.1` only |
| `3000` | Grafana UI | `127.0.0.1` only |

- `/actuator/prometheus` answers **401** without or with wrong credentials, **200** with
  `prometheus` / `PROMETHEUS_SCRAPE_PASSWORD`. If `PROMETHEUS_SCRAPE_PASSWORD` is blank, it answers **403** to everyone.
- The password must be at least 16 characters, or the application refuses to start.
- Since Part 12, `health` and `info` are served on 8081 instead of 8080 (`/actuator/*` on 8080 no longer exists).

### Exposure and Windows Firewall

- ngrok forwards only 8080 (`ngrok http 8080`). Do **not** start a tunnel for 8081.
- The management port listens on all interfaces by default, so other machines on your network could reach
  `health`/`info` (health shows component details) and the Basic-auth-protected Prometheus endpoint. Because the
  Prometheus container reaches the host through `host.docker.internal`, the port is not bound to `127.0.0.1` here.
- When Windows asks whether Java may accept connections, allow **Private** networks only. On a shared or public
  network, block inbound 8081 from other machines, for example (PowerShell as Administrator):

  ```powershell
  New-NetFirewallRule -DisplayName "CodeSentinel management 8081 (block inbound)" `
    -Direction Inbound -Protocol TCP -LocalPort 8081 -Action Block -Profile Public
  ```
  Not verified on this machine: Docker Desktop (WSL2) traffic reaches the host through a virtual adapter whose
  firewall profile varies. If the Prometheus target turns **DOWN** after adding the rule, that adapter is in the
  Public profile; remove the rule (`Remove-NetFirewallRule -DisplayName "CodeSentinel management 8081 (block inbound)"`)
  and instead restrict it to your LAN's addresses with `-RemoteAddress`.

## One-time setup

1. Choose a scrape password (16+ characters) and give it to the app as `PROMETHEUS_SCRAPE_PASSWORD`
   (IntelliJ run configuration environment variables, like the other secrets). Optionally set `MANAGEMENT_PORT`
   (default 8081; if you change it, change the target in `prometheus/prometheus.yml` too).
2. Write the same password into the git-ignored file `observability/prometheus/scrape_password`, **without a
   trailing newline**, from the repository root in PowerShell:

   ```powershell
   Set-Content -Path observability\prometheus\scrape_password -Value '<the same password>' -NoNewline -Encoding ascii
   ```
   The file must exist before the first `docker compose up`; otherwise Docker creates a directory with that name.
3. Set a Grafana admin password for the shell that runs compose:

   ```powershell
   $env:GRAFANA_ADMIN_PASSWORD = '<a strong password>'
   ```

Never commit `scrape_password`, `.env` or any password.

## Start / stop (Windows, Docker Desktop running)

```powershell
docker compose -f observability/docker-compose.yml up -d      # start
docker compose -f observability/docker-compose.yml ps         # status
docker compose -f observability/docker-compose.yml logs -f prometheus
docker compose -f observability/docker-compose.yml down       # stop (data volumes kept)
docker compose -f observability/docker-compose.yml down -v    # stop and delete stored metrics/dashboards state
```

Images are pinned: `prom/prometheus:v3.17.0`, `grafana/grafana:13.4.1`.

## URLs

- Prometheus: <http://localhost:9090>. **Status > Target health**: job `codesentinel` should be **UP**
  (the app must be running).
- Grafana: <http://localhost:3000>, user `admin`, password `GRAFANA_ADMIN_PASSWORD`. Dashboard
  **CodeSentinel > CodeSentinel AI** (provisioned, read-only).
- Raw metrics: `curl.exe -u prometheus:<password> http://localhost:8081/actuator/prometheus`

## Dashboard panels

| Row | Panel | Meaning |
|---|---|---|
| Requests | Request rate by URI and status | `http_server_requests_seconds_count` per second, actuator excluded |
| Requests | Server errors (5xx) by URI | the same, `status=~"5.."` only |
| Latency | p50 / p95 / p99 | `histogram_quantile` over `http_server_requests_seconds_bucket` (histograms enabled in `application.yml`) |
| Latency | p95 by URI | the same, per URI |
| Answer cache | Cache hit rate | answers with `answered_by` `cache` or `semantic_cache` / all answers (`codesentinel_chat_answers_total`) |
| Answer cache | Answered without an LLM call | every route except `llm` (cache, semantic_cache, symbol_index, not_found_gate) / all answers |
| Answer cache | Answers by route | per `answered_by`, stacked; `channel` is `sync` or `stream` |
| LLM cost | Cost per user / by model, **increase over 24h** | `increase(codesentinel_llm_cost_usd_total[24h])` by `user` (numeric internal id; after 100 distinct users the rest are `other`) or `model`. **May undercount:** the first priced call of each user/model series after an app restart is not counted (Prometheus cannot see the jump from "no series" to its first value) |
| LLM cost | Cost per user / by model, **cumulative since application start** | the counter's current value, `sum by (user\|model) (codesentinel_llm_cost_usd_total)`: everything since the last restart, including the first call. Resets to 0 on restart; **not** a 24-hour value |
| LLM cost | Cost rate by model | `rate(...)` of the same counter in USD per hour (same first-increment limitation as `increase()`) |
| LLM cost | Tokens by model/type, by operation | `codesentinel_llm_tokens_total`; `type` is `input`, `output` or `total` |
| MCP tools | Calls by tool/outcome, p95, denied | `codesentinel_mcp_tool_seconds_*`; empty until the MCP server (Phase C) is used |
| JVM | Heap, threads, Hikari, active chat streams | standard Micrometer JVM/Hikari meters and `codesentinel_chat_stream_active` |

### What the cost numbers are (and are not)

- Cost = provider-reported tokens x the prices in `app.observability.pricing` (copied from
  `eval/pricing/openai-2026-12-26.json`, Standard tier). It is an **estimate**, not an invoice.
- Cost is computed only when the provider reports **separate** input and output tokens. If only a total is
  reported, the tokens are recorded as `type="total"` and no cost is added. Unpriced models are counted as
  `model="other"` in tokens, never in cost (a warning is logged once).
- Cached prompt tokens use the cached-input price only when the provider reports them; otherwise all prompt
  tokens are charged at the input price (a slight overestimate).
- **RAG chat** cost is recorded by the Part 10 `BudgetAdvisor`, so it depends on `app.budget.enabled=true`
  (the current setting). It covers successful, failed and cancelled calls whose usage was reported.
- **Agent review**, **action drafting** and the **question embedding** are always recorded.
- **Indexing embeddings are not included** in per-user cost: the indexing embedder does not know the
  repository owner, and adding it would change the indexing call path and its existing tests.
- Prometheus counters restart from zero when the app restarts; `increase()` handles that.

### Privacy

No metric tag or log line contains questions, prompts, answers, source code, repository names, file paths,
logins, emails, tokens, keys or JWTs. Tag values come from fixed sets plus the numeric user id. Spring AI
observation content logging is explicitly disabled (`spring.ai.*.observations.log-prompt/log-completion`,
`include-content` = false).
