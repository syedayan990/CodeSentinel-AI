# Run CodeSentinel AI with Docker

One command starts the whole stack on your machine: the frontend and nginx, the Spring Boot backend, PostgreSQL with
pgvector, and Redis. This is for local use over plain http. For a real server, put the production nginx config with
TLS in front ([deployment.md](deployment.md)).

## What runs

| Service    | Image                                      | Reachable from                  |
|------------|--------------------------------------------|---------------------------------|
| `web`      | built from `frontend/Dockerfile` (nginx 1.30) | your browser on this machine, `http://localhost` (`APP_HTTP_BIND`, default `127.0.0.1`; host port `APP_HTTP_PORT`, default 80) |
| `backend`  | built from `Dockerfile` (Java 21 JRE)      | only `web`, inside the compose network (8080; management 8081) |
| `postgres` | `pgvector/pgvector:pg18` (PostgreSQL 18)   | only `backend`                  |
| `redis`    | `redis:7.4-alpine`                         | only `backend`                  |

Only `web` publishes a port. The backend trusts the `X-Forwarded-*` headers nginx sets, which is safe because nothing
else can reach it. The management port (health, Prometheus) is never published.

`web` uses [deploy/nginx/docker/codesentinel.conf](../deploy/nginx/docker/codesentinel.conf): the production routing
without TLS. A test (`NginxConfigTest`) checks that its locations are identical to the production config.

## Start

```bash
cp .env.example .env
# fill the required keys (below), then:
docker compose up --build
```

Open **http://localhost**. The first start builds both images and runs the database migrations (V1 to V13), which
takes a few minutes. Stop with `docker compose down`; add `-v` to also delete the database and Redis volumes.

If http://localhost does not open on Windows (it can resolve to the IPv6 address `::1`, while the app listens on
`127.0.0.1`), use **http://127.0.0.1**, and use that same host everywhere: in `APP_PUBLIC_BASE_URL`,
`APP_FRONTEND_ORIGIN` and the GitHub OAuth callback URL. Cookies and the OAuth callback only work on one host name.

The app is reachable only from this machine by default. To open it to your local network, set
`APP_HTTP_BIND=0.0.0.0`; it then runs over plain http with non-Secure cookies, so only do that on a network you trust.

### Required keys in `.env`

| Key | What to put there |
|-----|-------------------|
| `DB_USERNAME`, `DB_PASSWORD` | Any values. Compose creates this database user on the first start. |
| `JWT_SECRET` | `openssl rand -base64 48` |
| `TOKEN_ENC_KEY` | `openssl rand -base64 32` |
| `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | From a GitHub OAuth App (below). Any placeholder works if you only want demo mode. |
| `OPENAI_API_KEY` | Your OpenAI API key. A placeholder works for demo mode; indexing and chat need a real key. |

And for this local http setup:

```dotenv
APP_PUBLIC_BASE_URL=http://localhost
APP_FRONTEND_ORIGIN=http://localhost
AUTH_COOKIE_SECURE=false
```

`DB_URL`, `REDIS_HOST`, `REDIS_PORT` and `MANAGEMENT_PORT` in `.env` are ignored here: compose sets the addresses inside
its network. Optional: `DB_NAME` (default `codesentinel`), `REDIS_PASSWORD` (Redis then requires it), `APP_HTTP_PORT`,
`APP_HTTP_BIND` (default `127.0.0.1`).

### GitHub sign-in

Create an OAuth App at <https://github.com/settings/developers> with:

- Homepage URL: `http://localhost`
- Authorization callback URL: `http://localhost/login/oauth2/code/github`

Sign-in asks only for `read:user`; write access is a separate, opt-in step
([github-permissions.md](github-permissions.md)). If you change `APP_HTTP_PORT`, the callback URL GitHub sees changes
too, so keep port 80 for sign-in.

Optional GitHub App mode (repository access through per-repository installation tokens instead of the OAuth token):
set `CODESENTINEL_GITHUB_AUTH_MODE=app`, `GITHUB_APP_ID`, `GITHUB_APP_INSTALL_URL` and the key in `.env`; the backend
container reads all of `.env`. Put the key in `GITHUB_APP_PRIVATE_KEY` on one line with each newline written as `\n`.
`GITHUB_APP_PRIVATE_KEY_PATH` is a path **inside the container**, so it only works if you mount the file yourself (for
example with a compose override file). Setup and permissions: [github-app.md](github-app.md).

### Try it without GitHub

Demo mode needs no GitHub App and no OpenAI key: open http://localhost and choose **Explore with sample data**.
Everything you see is sample data made in the browser; nothing is sent to GitHub or to the backend.

## Optional: Prometheus and Grafana

```bash
docker compose --profile observability up --build
```

Prometheus (`http://127.0.0.1:9090`) scrapes the backend's management port inside the network
([observability/prometheus/prometheus.compose.yml](../observability/prometheus/prometheus.compose.yml)); Grafana
(`http://127.0.0.1:3000`) uses the dashboards in `observability/grafana/`. Both are bound to loopback only. Set
`PROMETHEUS_SCRAPE_PASSWORD` and `GRAFANA_ADMIN_PASSWORD` in `.env` and create
`observability/prometheus/scrape_password` with the same scrape password ([observability/README.md](../observability/README.md)).
Do not run this profile and the standalone `observability/docker-compose.yml` at the same time: both use ports 9090 and 3000.

## Checks

```bash
docker compose ps                     # backend shows "healthy" once Flyway has finished
docker compose logs -f backend
docker compose exec backend curl -fsS http://localhost:8081/actuator/health/readiness
```

## Images on their own

```bash
docker build -t codesentinel-backend .                          # tests are not run in the image build (CI runs them)
docker build -f frontend/Dockerfile -t codesentinel-web .       # build context is the repo root (it needs deploy/nginx)
```

The backend image runs as a non-root user, uses Spring Boot's layered jar, and contains no secret: every key comes
from the environment when the container starts.
