# CodeSentinel AI: web client

A React single-page app for CodeSentinel AI: repositories, Code Chat with cited answers, PR review,
the human approval center, observability and settings.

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

| Mode | How | Data on screens |
|---|---|---|
| Demo | "Explore with sample data" on the welcome screen | Sample data made in the browser; nothing is sent to the backend or to GitHub |
| Signed in | "Continue with GitHub" | Your repositories, chats, reviews, approvals and usage, from the backend API |

### Sign-in and session

1. "Continue with GitHub" starts the backend's OAuth login (`/oauth2/authorization/github`).
2. After GitHub, the backend sets a single-use, HttpOnly hand-off cookie and sends the browser to `#/auth/callback`.
3. The app redeems it with `POST /api/auth/exchange`; the access JWT comes back only in that response body.

The access JWT is kept in memory only (never in `localStorage`, `sessionStorage`, cookies or the URL, and never
logged) and sent as `Authorization: Bearer <JWT>`. The refresh token lives only in an HttpOnly cookie on `/api/auth`:
`POST /api/auth/refresh` returns a new access JWT (one refresh at a time per tab) and `POST /api/auth/logout` ends
the session. The GitHub access token never reaches the browser; the backend keeps it encrypted.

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

## Backend API

`src/services/codesentinelApi.js` (REST) and `src/services/chatStream.js` (SSE over POST) call these paths:

| Area | Paths |
|---|---|
| Session | `/api/auth/exchange`, `/api/auth/refresh`, `/api/auth/logout` |
| Identity, usage, activity | `/api/me`, `/api/me/usage`, `/api/me/observability` |
| Repositories and indexing | `/api/github/repos`, `/api/repos`, `/api/repos/{id}/...`, `/api/index-jobs/{id}` |
| Code Chat | `/api/chat/stream` (events `status`, `meta`, `token`, `done`, `error`), `/api/chat` |
| PR review | `/api/agent/runs`, `/api/agent/runs/{id}`, `/api/agent-runs` |
| Approvals | `/api/approvals`, `/api/approvals/{id}` |
| GitHub access | `/api/github/access`, `/api/github/app` |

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
