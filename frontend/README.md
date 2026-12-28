# CodeSentinel AI: web client (Part 13)

A React single-page app for CodeSentinel AI: repositories, Code Chat with cited answers, PR review,
the human approval center, observability and settings.

**Status: interactive prototype.** Every screen works against local sample data. The only call it
makes to the backend is `GET /api/me`, and only after you sign in, to show your GitHub identity in
the header. Nothing in this app writes to the backend or to GitHub.

## Requirements

- Node.js 20.19+ or 22.12+ (built and checked with Node 24.16 / npm 11.13)
- For signing in: the CodeSentinel Spring Boot app running on port 8080

## Commands

```powershell
cd frontend
npm install        # installs into frontend/node_modules only
npm run dev        # http://localhost:5173
npm run build      # production build into frontend/dist/
npm run preview    # serves frontend/dist/ on http://localhost:4173
npm run lint       # ESLint
```

Optional: copy `.env.example` to `.env.local` to change where `/api` is forwarded
(`VITE_BACKEND_ORIGIN`) or where the GitHub sign-in starts (`VITE_OAUTH_START_URL`). Every `VITE_`
value is compiled into public JavaScript, so never put a secret there.

## Two ways in

| Mode | How | Identity in the header | Data on screens |
|---|---|---|---|
| **Demo** | "Explore with sample data" on the welcome screen | "Demo workspace", striped avatar, labelled *Not a GitHub account* | Sample data |
| **Signed in** | Sign in with GitHub, then paste the token (below) | Your `name`, `@login` and avatar from `GET /api/me` | Still sample data in this phase |

### Signing in, and why it takes a paste

The backend's OAuth success handler (`auth/OAuth2LoginSuccessHandler`) ends the GitHub login by
writing JSON on the backend's own page:

```json
{"accessToken":"<JWT>","tokenType":"Bearer","expiresIn":900}
```

It does not redirect back to a frontend, so a browser app on another origin cannot receive the token
by itself. Without changing the backend, the safe option is:

1. **Sign in with GitHub** opens `/oauth2/authorization/github` in a new tab.
2. Copy `accessToken` from that tab (or the whole JSON) and paste it into step 2.

The token is then:

- kept **in memory only**: never in `localStorage`, `sessionStorage`, cookies or the URL, and never
  logged. Reloading the page signs you out.
- sent only as `Authorization: Bearer <JWT>`.
- checked locally for its expiry claim (for display only; the backend verifies it). With the default
  15-minute `JWT_EXPIRY` and no refresh endpoint, the header switches to "Session expired" when it lapses.

The GitHub access token never reaches the browser; the backend keeps it encrypted in its TokenVault.

### Header identity states

| State | What you see |
|---|---|
| Loading | Skeleton avatar and name while `GET /api/me` is in flight |
| Signed in | GitHub avatar (initials if there is none or it fails to load), `name` (falls back to `login`), `@login` |
| Error | Warning avatar, "Profile unavailable" and the server's message, with *Try again* |
| Expired | "Session expired", with *Sign in with GitHub* |
| Demo | "Demo workspace", *Not a GitHub account* |

`GET /api/me` returns `id, githubId, login, name, avatarUrl, role`. It does not return an email, so
none is shown.

## What is mocked and what is real

| Area | In this build | Backend contract it is designed for (verified in source) |
|---|---|---|
| Identity | **Real** after sign-in: `GET /api/me` | `MeController` / `MeResponse` |
| Repositories list | Sample data | `GET /api/repos` -> `RepoResponse[]` |
| Connect repository | Adds a row in this tab only | `GET /api/github/repos?page=n`, `POST /api/repos {fullName}` |
| Indexing progress | Simulated job (phases FETCHING, EMBEDDING, SAVING) | `POST /api/repos/{id}/index`, poll `GET /api/index-jobs/{jobId}` |
| Code Chat | Scripted answers streamed in the browser | `POST /api/chat/stream` (SSE over POST: `meta`, `token`, `done`, `error`) |
| PR review | Simulated run with the agent's real tool names | `POST /api/agent/runs`, poll `GET /api/agent/runs/{id}` |
| Approvals | Decisions recorded in this tab only | `GET /api/approvals`, `POST /api/approvals/{id} {decision, acknowledgeRisks}` |
| Observability | Generated numbers, labelled DEMO DATA | none (see limitations) |
| Notifications | Sample data | none |

Adapters for every row are in `src/services/codesentinelApi.js`, plus a fetch-based SSE reader in
`src/services/chatStream.js`. Each documents the exact request and response shape it was written
against. Only `getMe` is wired to the UI.

## Integration limitations (need backend work, not done here)

1. **Token hand-off.** A smooth sign-in needs the OAuth success handler to hand the token to the
   frontend: for example a redirect to the app with a one-time code that the app exchanges with a
   POST, or an HttpOnly cookie. Putting the JWT itself in a redirect URL is not acceptable.
2. **CORS.** The backend has no CORS configuration. In development, Vite forwards `/api` to port 8080.
   In production, serving `dist/` from Spring Boot on the same origin avoids CORS entirely.
3. **Serving the build from Spring Boot.** The build uses relative asset paths and hash routing
   (`#/chat`), so no server-side route fallback is needed. The JWT security chain must still allow
   anonymous `GET` of `/`, `/index.html`, `/assets/**` and `/favicon.svg`. Nothing has been copied to
   `src/main/resources/static/`.
4. **No list endpoints** for past agent runs or chat history, so "Recent PR reviews" and transcripts
   across reloads cannot be real yet.
5. **Observability in the browser.** Prometheus is on the management port (8081) behind Basic auth
   and must not be called from browser code. Real numbers here would need a small, authenticated,
   aggregated endpoint on the application port. Until then, use Grafana.
6. **Chat cost.** `POST /api/chat` and `/api/chat/stream` can call a paid model. Wiring them is a
   deliberate step for the integration phase.

## Production build

`npm run build` writes a static site to `dist/` (relative asset URLs, no inline scripts). It is served by the reverse
proxy in `deploy/nginx/` on the SAME origin as the API, so nothing in the app needs a backend URL:

- API calls are relative (`/api/...`), including the chat stream (SSE) and the session cookies on `/api/auth`.
- "Continue with GitHub" goes to the relative `/oauth2/authorization/github` in a production build (the dev server
  keeps `http://localhost:8080/...`, because the Vite proxy forwards only `/api`). `VITE_OAUTH_START_URL` overrides
  both. Scope-upgrade links from the API resolve against the page origin.
- No CORS is needed. The token-paste sign-in exists only in the E2E harness build (`VITE_E2E_TOKEN_LOGIN=true`) and is
  not part of a normal bundle (checked by `src/__tests__/verification.test.jsx`).

Copy `dist/` to the proxy's web root; the whole setup (env vars, OAuth callback, HTTPS) is in `docs/deployment.md`.
The development workflow (`npm run dev` + the Vite proxy) is unchanged.

## Project layout

```
frontend/
  index.html               Vite entry
  vite.config.js           base './', dist/ output, dev proxy for /api
  public/favicon.svg       CodeSentinel mark
  src/
    main.jsx, App.jsx      fonts, providers, HashRouter
    layouts/               AppLayout (shell + animated routes), navigation config
    pages/                 one file per screen
    components/
      brand/               logo mark, wordmark, GitHub mark
      layout/              Sidebar, Header, UserMenu, Notifications
      ui/                  Button, Modal, Popover, Tabs/Segmented, Avatar, badges, progress
      code/                CodeBlock with the built-in highlighter
      chat/                Turn, AnswerText, CitationCard, EvidencePanel, Composer
      review/              Findings, RunTimeline
      approvals/           ApprovalDetail
      repos/               RepoRow, ConnectRepoModal
      charts/              SVG LineChart, BarList, Sparkline
      common/              RepoSelect
    context/               Auth, Preferences, Toast, Workspace, Chat, Review
    services/              session (in-memory token), apiClient, API adapters, SSE reader
    data/                  sample data, shaped like the backend DTOs
    hooks/                 useCountUp, useDismiss, useMediaQuery, useNow
    lib/                   formatting, syntax highlighting
    styles/                tokens, base, motion, components (Tailwind layers)
```

## Design notes

- **Palette:** charcoal and midnight navy surfaces, a muted signal blue for interaction and a muted
  teal for "grounded / ready". No purple. Every colour is a CSS variable in `styles/tokens.css`.
- **Type:** IBM Plex Sans for the interface, IBM Plex Mono for paths, code, SHAs and line references
  (Latin subsets, bundled, no font CDN).
- **Signature:** the "CodeSentinel AI" wordmark has a blue-to-teal accent and a blurred glow that
  breathes over 7 seconds and brightens on hover.
- **Motion:** routes sink out (150 ms) and rise in 10 px (240 ms). Menus scale from their trigger,
  dialogs and toasts have exit animations, and lists stagger by 40 ms. Nothing bounces.
  `prefers-reduced-motion` is honoured, and Settings can force motion reduced or full.
- **State survives navigation:** chat streams, review runs and indexing jobs live in providers above
  the router, so leaving and returning to a page does not interrupt them.
- **No component library.** Charts are hand-drawn SVG and the highlighter is a small tokenizer.
  Runtime dependencies are React, React Router, Lucide and the two font packages.
