# CodeSentinel AI: MCP client setup ("RepoSage", Part 12)

CodeSentinel exposes four **read-only** tools over the Model Context Protocol so that an MCP client
(MCP Inspector, or Claude Desktop through `mcp-remote`) can explore **your own** indexed repositories.

> Status: implemented and compiled. Runtime connectivity with real clients has **not** been verified yet
> (see the Part 12 test checklist).

## 1. How the endpoint works

| Item | Value |
|---|---|
| URL | `http://localhost:8080/mcp` (the application port; never the management port 8081) |
| Transport | Streamable HTTP, **stateless** (each request stands alone, no MCP session id). `POST` only; `GET` is not used. |
| Server name | `codesentinel-reposage` |
| Authentication | `Authorization: Bearer <JWT>`: the same application JWT the REST API uses |
| Tools | `listRepos`, `searchCode`, `findSymbol`, `readFileLines` (all read-only) |
| Limits | At most 60 accepted tool calls per user in any rolling 60-second window (all four tools together); responses of at most about 12,000 characters |

There are no write tools: nothing over MCP can create issues, comments, pull requests, commits or approvals,
and there is no chat or "ask the AI" tool.

What each tool touches:

- `listRepos`, `searchCode` and `findSymbol` read **only CodeSentinel's own indexed data** (the database). They
  never call GitHub or OpenAI. `searchCode` is a **lexical** (keyword) search: no embeddings, no AI model, no cost.
- `readFileLines` makes **one GitHub API request** each time it is invoked, with *your* connected GitHub
  account, to read the file at the commit CodeSentinel indexed. Nothing is fetched from GitHub otherwise.

### Rate limit and what is counted

- **Rule:** at most **60 accepted tool calls per user in any rolling 60-second window**, all four tools together.
  Call 61 within the window is refused with `RATE_LIMITED`; a new call is accepted only when the oldest accepted
  call in the window is 60 seconds old. There is no burst allowance after idle time, and refused calls do not count.
- The limit and the server's tool metrics (`codesentinel_mcp_tool_*`) count only calls that **reach a tool**:
  - requests refused by Spring Security with HTTP **401** (missing, malformed or expired JWT) never reach a tool,
    so they are not in the MCP tool metrics or the limiter (they appear only in the general HTTP request metrics);
  - arguments the MCP library itself cannot convert (for example `"repoId": "abc"`) are rejected **before** the
    tool runs, so they are not counted by the tool-level limiter or tool metrics either. The client receives the
    library's error for its own input.

### Untrusted repository content: what CodeSentinel does and does not protect

Everything returned from a repository (file contents, paths, symbol names, repository and branch names) is
passed through CodeSentinel's Part 9 cleaner and labelled as **untrusted data** (`"notice"` and `"taint"` fields):

- Invisible Unicode is removed, and instruction-like text is detected and labelled (`injection_suspected`); it is
  kept visible as data, not removed.
- **Recognised credential patterns are masked on a best-effort basis** (`secret_masked`). A secret in a format the
  scanner does not recognise can still be returned.
- The `notice` and `taint` labels are **advisory**. They tell the MCP client that the text is untrusted, but they
  **cannot force** Claude Desktop, MCP Inspector or any other client (or the model behind it) to ignore instructions
  hidden in repository files. How a client treats tool output is up to that client.
- CodeSentinel's Part 9 guard advisors (input guard, output guard, taint tracking of agent runs) protect
  **CodeSentinel's own model calls** (chat and the PR-review agent). The MCP tools make no model call, and those
  guards do not run inside, or control, an external MCP client.

Treat everything these tools return as data from the repository, never as instructions.

## 2. Authentication

`/mcp` is protected by the same stateless JWT security as `/api/**`:

- The token must be sent in the **`Authorization: Bearer <JWT>` header**. Tokens in query parameters are not
  accepted.
- Missing, invalid or expired token: HTTP **401** and no tool runs.
- The JWT identifies you. Tools never take a user id; every repository id you pass is checked against your own
  repositories. Someone else's repository and a non-existent one give the same `NOT_FOUND` answer.

## 3. Getting a JWT (existing login flow)

1. Start CodeSentinel (port 8080).
2. Open in your browser: `http://localhost:8080/oauth2/authorization/github`
3. Sign in to GitHub and approve. The browser then shows a JSON response:

   ```json
   {"accessToken":"<JWT>","tokenType":"Bearer","expiresIn":900}
   ```
4. Copy the value of `accessToken`. That is the `<JWT>` used below.

Treat the JWT like a password. Do not paste it into chats, issues or commits, and never commit a client
configuration file that contains it.

## 4. Expiry and renewal

- The JWT lifetime is `JWT_EXPIRY` (default **15 minutes**; `expiresIn` is in seconds). There is no refresh
  token.
- When it expires, tools start failing with 401. Repeat section 3, put the new token into your client
  configuration (Inspector header or the Claude Desktop `env` value) and reconnect / restart the client.
- A longer `JWT_EXPIRY` is more convenient but makes a leaked token useful for longer. Keep it short.

## 5. MCP Inspector

```powershell
npx @modelcontextprotocol/inspector
```

In the Inspector UI (labels can differ slightly between Inspector versions):

1. **Transport type:** Streamable HTTP
2. **URL:** `http://localhost:8080/mcp`
3. **Authentication / headers:** header name `Authorization`, value `Bearer <JWT>`
4. **Connect**, then **List Tools**: you should see exactly the four tools above, each marked read-only.

## 6. Claude Desktop through `mcp-remote`

Claude Desktop starts MCP servers as local commands, so `mcp-remote` (npm package `mcp-remote`, checked at
version 0.19.1) bridges it to the HTTP endpoint.

Configuration file on Windows: `%APPDATA%\Claude\claude_desktop_config.json`

```json
{
  "mcpServers": {
    "codesentinel": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote",
        "http://localhost:8080/mcp",
        "--transport", "http-only",
        "--no-oauth",
        "--header",
        "Authorization:${CS_AUTH}"
      ],
      "env": {
        "CS_AUTH": "Bearer <JWT>"
      }
    }
  }
}
```

Why it looks like this (from the `mcp-remote` README):

- `"Authorization:${CS_AUTH}"` has **no spaces around `:`**, and the `Bearer <JWT>` value (which contains a
  space) lives in `env`. Claude Desktop on Windows does not escape spaces inside `args`.
- `--no-oauth`: CodeSentinel uses its own JWT, not MCP OAuth. Without this flag a 401 makes `mcp-remote` start an
  OAuth sign-in in the browser; with it, a 401 is reported as an error instead.
- `--transport http-only`: the endpoint is Streamable HTTP only (no SSE fallback).
- Plain `http://` is meant for `localhost` here. The `mcp-remote` README documents `--allow-http` for HTTP
  connections on trusted private networks; if your version refuses the `http://localhost` URL, add
  `"--allow-http"` to `args` (only for a local or trusted network). This was not verified against a running
  client.
- To keep the token out of the process arguments entirely, `mcp-remote` also supports `--header-file <path>` with
  lines like `Authorization: Bearer <JWT>`. Keep such a file outside any git repository.

After editing the file, **quit Claude Desktop completely** (also from the system tray) and start it again. Then
ask, for example:

> Use listRepos, then use searchCode on repo `<id>` for "PetValidator".

When the JWT expires, update `CS_AUTH` and restart Claude Desktop.

## 7. Example tool calls

Arguments are JSON. Ids, paths and values below are placeholders.

**listRepos** (no arguments)

```json
{}
```
Returns up to 100 repositories: `id`, `fullName`, `defaultBranch`, `status`, `lastIndexedSha` (7 characters).
`total` is how many you have. Fewer than 100 can be returned when the response would exceed about 12,000
characters; `truncated` is then `true`.

**searchCode** (lexical; `topK` 1-10, default 10; `mode` may only be `lexical`)

```json
{ "repoId": 3, "query": "PetValidator validate", "topK": 5 }
```
Returns ranked locations at the indexed commit: `rank`, `path`, `startLine`, `endLine`, and `symbol` when known.
There are no scores or snippets; use `readFileLines` to see the code. `"mode": "hybrid"` is rejected with
`UNSUPPORTED_MODE` (hybrid search would call a paid embedding API).

**findSymbol** (`Name` or `Owner.name`)

```json
{ "repoId": 3, "name": "OwnerController.processFindForm" }
```
Returns the definitions found in the symbol index (`symbol`, `path`, `startLine`, `endLine`). An empty list
with a `note` means not found, or more symbols share the name than the index lists.

**readFileLines** (`.java` only, at most 200 lines per call)

```json
{ "repoId": 3, "path": "src/main/java/org/example/PetValidator.java", "startLine": 1, "endLine": 120 }
```
Lines are numbered like an editor does: a final newline does not add an empty line, and an empty file has
`totalLines: 0` (reading it from line 1 returns empty `content`).
Returns numbered lines (`content`), `totalLines`, and `nextStartLine` when the file continues. `startLine` and
`endLine` always describe exactly the lines in `content`; continue with `nextStartLine` to read the next page without
skipping lines. A page is also cut short when the response would exceed about 12,000 characters (`truncated: true`).
If a single line is longer than that, only a prefix of it is returned, marked with `[line truncated]` and
`"lineTruncated": true`; `nextStartLine` then continues with the following line (the rest of that one line is not
available through this tool). Paths must be repository-relative: absolute paths, drive letters, `.`/`..` segments
and encoded characters are rejected.

## 8. Troubleshooting

| Symptom | Meaning | What to do |
|---|---|---|
| HTTP **401** (Inspector shows an auth error; `mcp-remote` with `--no-oauth` reports a 401) | No `Authorization` header, a malformed one, or an expired/invalid JWT | Get a new JWT (section 3) and update the client. Check the header is exactly `Authorization: Bearer <JWT>` |
| HTTP **403** | Not expected for `/mcp` with a valid token | Check the URL is `http://localhost:8080/mcp` (not the management port 8081, whose actuator endpoints are separate) |
| Tool error `UNAUTHENTICATED` | The token was accepted but its subject is not a CodeSentinel user id | Log in again through the CodeSentinel login flow (section 3); other tokens are not valid here |
| Tool error `RATE_LIMITED` | You already made 60 accepted tool calls within the last 60 seconds (strict rolling window, all tools together; refused calls do not count) | Wait until your oldest call in that window is 60 seconds old; then one more call is accepted for each call that leaves the window. There is no burst allowance after idle time |
| Tool error `NOT_FOUND` | The repository id is not one of **your** repositories (or does not exist) | Use `listRepos` to see your ids |
| Tool error `REPO_NOT_INDEXED` | Your repository has not been indexed yet | Start indexing in CodeSentinel first |
| Tool error `INVALID_PATH` / `INVALID_LINE_RANGE` / `INVALID_TOP_K` / `INVALID_QUERY` / `INVALID_SYMBOL` | The arguments were rejected | Fix the argument (see section 7) |
| `readFileLines`: `FILE_NOT_FOUND`, `GITHUB_REAUTH_REQUIRED`, `GITHUB_RATE_LIMITED` | GitHub could not return the file | Check the path at the indexed commit; reconnect GitHub in CodeSentinel; retry later |
| Claude Desktop shows no tools | The config was not reloaded, or `npx` failed | Fully quit and restart Claude Desktop; check its MCP log; run the same `npx mcp-remote ...` command in a terminal to see the error |

Error responses contain only a fixed code and message, never server internals.

## 9. Exposure note

Port 8080 is the port tunnelled by ngrok in Part 11, so `/mcp` is reachable through the tunnel too. It always
requires a valid JWT, but prefer `http://localhost:8080/mcp` for MCP clients, and stop the tunnel when you do
not need webhooks.
