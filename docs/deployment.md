# Deploying CodeSentinel AI

One HTTPS origin, a reverse proxy in front, the backend and its management port on a private network:

```
browser ──HTTPS──> nginx (deploy/nginx/codesentinel.conf)
                    ├── /                 frontend/dist (static, SPA fallback to index.html)
                    ├── /api/             ─┐
                    ├── /oauth2/          ─┼─> Spring Boot :8080   (private)
                    └── /login/oauth2/    ─┘
                    Spring Boot management :8081 (health, Prometheus)   (private, never proxied)
```

**Just want to run it on your machine?** `docker compose up --build` starts everything over plain http on
`http://localhost`: see [docker.md](docker.md). This page is about a real server with HTTPS.

## 1. Security rule first: only the proxy may reach the backend

The backend trusts the proxy's `X-Forwarded-Proto/Host/Port/For` headers
(`server.forward-headers-strategy: framework`, env `SERVER_FORWARD_HEADERS_STRATEGY`). That is what makes OAuth redirect
URIs and `Secure` cookies correct behind TLS termination, and it also means **anyone who can talk to port 8080 directly
could forge those headers**. Therefore:

- **Port 8080 (application) and port 8081 (management) must not be reachable from the internet**, only from the proxy
  (same host on `127.0.0.1`, or a private network / security group that allows only the proxy).
- nginx overwrites every forwarded header from what it saw itself (`snippets/codesentinel-proxy.conf`); clients
  cannot inject their own through it.
- The management port is never proxied. Prometheus scrapes it on the private network (HTTP Basic); public
  health checks, if needed, should also use the private network.
- **`/mcp` is not proxied by default.** It serves MCP clients with a CodeSentinel JWT; add a `location /mcp` only if you
  deliberately expose MCP, with the same proxy and security snippets.

## 2. What must be HTTPS

Everything public: the proxy listens on 443 (port 80 only redirects). Then:
- the session cookies are `Secure` (`AUTH_COOKIE_SECURE` defaults to `true`; never set it to `false` in production);
- `APP_PUBLIC_BASE_URL` must be `https://` (startup refuses plain http except for localhost);
- the GitHub OAuth callback is https;
- HSTS is sent by the proxy.

## 3. Build

```
cd frontend
npm ci
npm run build          # -> frontend/dist (relative asset URLs, no inline scripts, no token-paste code)
```

Copy `frontend/dist/*` to the proxy's web root (`root` in `codesentinel.conf`, e.g. `/usr/share/nginx/codesentinel`).
Build and run the backend as usual (Java 21); nothing of the frontend is inside the jar.

## 4. Environment variables (backend)

Everything in `.env.example`; for a deployment in particular:

| Variable | Production value |
|---|---|
| `APP_PUBLIC_BASE_URL` | `https://codesentinel.example.com` (the public origin; builds the scope-upgrade URL) |
| `APP_FRONTEND_ORIGIN` | the SAME `https://codesentinel.example.com` (sign-in redirect, refresh-cookie Origin check) |
| `AUTH_COOKIE_SECURE` | `true` (default) |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `framework` (default); `native` is also fine; never `none` behind the proxy |
| `APP_CORS_ALLOWED_ORIGINS` | empty (default): same origin needs no CORS |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_*`, `JWT_SECRET`, `TOKEN_ENC_KEY`, `GITHUB_CLIENT_ID/SECRET`, `OPENAI_API_KEY`, `GITHUB_WEBHOOK_SECRET`, `PROMETHEUS_SCRAPE_PASSWORD` | real values from your secret store, never in the repository |

The frontend needs no variable: a production build is same-origin (`/api`, `/oauth2/authorization/github`).
`VITE_OAUTH_START_URL` exists only for unusual setups.

## 5. GitHub OAuth App settings

- **Homepage URL:** `https://codesentinel.example.com`
- **Authorization callback URL:** `https://codesentinel.example.com/login/oauth2/code/github`
  (Spring builds it as `{baseUrl}/login/oauth2/code/{registrationId}` from the forwarded headers, so it is the public
  origin, not the internal `http://127.0.0.1:8080`).
- The webhook (optional) is added on GitHub with the payload URL `https://codesentinel.example.com/api/webhooks/github`.

## 6. The proxy (`deploy/nginx/`)

`codesentinel.conf` goes to `/etc/nginx/conf.d/`, the two files in `snippets/` to `/etc/nginx/snippets/`; replace the
host name, certificate paths and the upstream address. What it does:

- **Static files:** `/assets/*` (hashed) cached for a year (`immutable`); `index.html` and every other path `no-cache`;
  unknown paths fall back to `index.html` (the app routes under `#/`).
- **Proxied:** `/api/`, `/oauth2/`, `/login/oauth2/`, all to the upstream on 8080. Nothing else; never 8081 or `/mcp`.
- **Chat stream (SSE)** `/api/chat/stream`: `proxy_buffering off`, `proxy_cache off`, `gzip off`, 180 s read timeout.
  The backend also sends `X-Accel-Buffering: no`, which nginx honours, and never compresses `text/event-stream`.
- **Cookies:** the hand-off cookie and the refresh cookie use `Path=/api/auth`, which is proxied unchanged; same origin,
  so `SameSite=Strict` works and no cookie rewriting is needed.
- **Security headers** on every response (`snippets/codesentinel-security-headers.conf`):
  - `Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:
    https://avatars.githubusercontent.com; font-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'self';
    form-action 'self'; frame-ancestors 'none'` (GitHub avatars are the only external resource; fonts are self-hosted);
  - `X-Content-Type-Options: nosniff`, `Referrer-Policy: strict-origin-when-cross-origin`, `X-Frame-Options: DENY`,
    `Permissions-Policy: camera=(), microphone=(self), geolocation=()` (the microphone is for voice input in chat),
    `Strict-Transport-Security`.
  If a browser console ever reports a CSP violation for an inline style, relax only `style-src` and only after checking
  which component needs it.
- `client_max_body_size 10m` for GitHub webhook payloads. Image uploads for chat are limited lower by the backend
  (4 MB per image, 5 MB per request; `spring.servlet.multipart`), so nginx never cuts them off first.

`src/test/java/.../deploy/NginxConfigTest.java` checks the config against the backend's real routes (every
`@RestController` path, the OAuth paths, the cookie path), the SSE directives, the headers, and that 8081 and `/mcp`
are absent. nginx itself (`nginx -t`) and Docker are not run by the test suite.

## 7. Split deployments (optional, not the default)

If the frontend must live on another origin, set `APP_CORS_ALLOWED_ORIGINS` to its exact origin(s)
(`https://app.example.com`; no wildcard, no path; `*` fails startup). Only `/api/**` answers CORS, with credentials, for
those origins only. The refresh cookie is `SameSite=Strict`, so the two origins must be the same SITE (for example
`app.example.com` and `api.example.com`); a frontend on an unrelated domain cannot keep a session.

## 8. Checks after deploying

1. `https://codesentinel.example.com/` loads the app; "Continue with GitHub" returns to `/#/auth/callback` and signs in.
2. A reload keeps the session; a chat answer streams smoothly (no burst at the end = buffering is off).
3. `curl -I https://codesentinel.example.com/` shows the security headers; `/assets/...` shows `immutable`.
4. From outside the private network, ports 8080 and 8081 are closed.
