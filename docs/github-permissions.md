# GitHub permissions: what CodeSentinel asks for, why, and how to make it least-privilege

Short answer to "is it really least-privilege?": **for reading public repositories, yes; for private repositories
and write actions, no, because GitHub OAuth Apps only offer coarse scopes.** The default sign-in is already minimal,
write scopes are an explicit opt-in, every write goes through a human approval, and the path to a fine-grained GitHub
App is described at the end. Phase K documents this; it does not migrate.

## 1. Scopes requested today

CodeSentinel is a GitHub **OAuth App** (`spring.security.oauth2.client.registration.github`).

| When | Scope | Where |
|---|---|---|
| Normal sign-in ("Continue with GitHub") | `read:user` | `application.yml` `scope: [read:user]` |
| Opt-in upgrade, public repositories | `read:user` + `public_repo` | `/oauth2/authorization/github?scope_upgrade=public_repo` |
| Opt-in upgrade, private repositories | `read:user` + `repo` | `/oauth2/authorization/github?scope_upgrade=repo` |

The upgrade parameter is allow-listed (`GitHubScopeUpgradeResolver.ALLOWED_SCOPES` = `public_repo`, `repo`); a crafted
link cannot request anything else. The scopes GitHub actually granted are stored with the token, and the app decides
from them what it may do (`GitHubClient.canReadPrivateRepos`, `GitHubActionClient.canWrite`).

**The default is already minimal**: `read:user` (profile) is the smallest scope GitHub offers for sign-in; it is not
changed in Phase K.

## 2. What each scope allows (GitHub's definition, not just what CodeSentinel uses)

- **`read:user`**: read the user's profile. With the resulting token CodeSentinel can also read **public**
  repositories through the REST API (public data needs no scope): list them, read the tree and file blobs, compare
  commits, read pull requests.
- **`public_repo`**: read **and write** access to the user's **public** repositories: code, issues, pull requests,
  comments, webhooks, statuses, everything a user can do there. CodeSentinel needs it only to create an issue or a PR
  comment on a public repository.
- **`repo`**: **full** read and write access to **all** repositories the user can reach, **private ones included**
  (code, issues, PRs, settings, webhooks, deploy keys...). GitHub has no read-only private-repository scope for OAuth
  Apps, so this is the only way an OAuth App can index a private repository at all.

## 3. What CodeSentinel actually does with the token

Reads (any scope that allows them):

| Purpose | GitHub REST call |
|---|---|
| Repository picker | `GET /user/repos` (`visibility=all` only when `repo` was granted, else `public`) |
| Connect a repository | `GET /repos/{owner}/{repo}` |
| Index | `GET /repos/{o}/{r}/commits/{branch}`, `GET .../git/trees/{sha}?recursive=1`, `GET .../git/blobs/{sha}` |
| Incremental re-index (webhook) | `GET /repos/{o}/{r}/compare/{base}...{head}` |
| Agent PR review | `GET /repos/{o}/{r}/pulls/{n}`, `GET .../pulls/{n}/files` |

Writes (only `GitHubActionClient`, only these two):

| Action | GitHub REST call | Required scope |
|---|---|---|
| `CREATE_ISSUE` | `POST /repos/{o}/{r}/issues` | `public_repo` (public) or `repo` (private) |
| `COMMENT_ON_PR` | `POST /repos/{o}/{r}/issues/{n}/comments` | same |

CodeSentinel **never** pushes code, merges, edits settings, manages webhooks or deploy keys, or deletes anything on
GitHub, even though `public_repo` / `repo` would technically allow it. It does not create webhooks either: the user
adds the webhook by hand (Part 11), and disconnecting a repository (Phase K) touches nothing on GitHub.

## 4. Guardrails that exist today

- **Token storage**: the GitHub token never reaches the browser; it is encrypted at rest with AES-256-GCM in the
  `TokenVault` (`TOKEN_ENC_KEY`), decrypted only for the call that needs it, never logged.
- **Human approval for every write**: the agent only *drafts* an issue or comment; it becomes a `PENDING` approval
  (V7). Nothing is posted until the user approves that exact payload; the outbox posts the approved payload whose
  SHA-256 is pinned (`fk_outbox_approval`), so the text cannot change after approval. Approvals expire (24 h).
- **Risk acknowledgement**: if the run read untrusted content (taint labels, V8), approving requires an explicit
  acknowledgement of the risks.
- **Content guard**: drafted titles/bodies are bounded and checked (`ActionContentGuard`) before they can be proposed.
- **Append-only audit**: every approval decision and every post is written to `audit_log` (append-only, V7 triggers).
- **Scope check at execution**: before posting, the granted scopes are checked; if they are insufficient the user gets
  `SCOPE_UPGRADE_REQUIRED` with the allow-listed upgrade link instead of a failure on GitHub.
- **Cancel / disconnect (Phase K)**: a run can be cancelled before anything is posted; a disconnected repository's
  pending approvals can no longer be approved.

## 5. Residual risk (honest)

- A user who upgrades to `repo` hands CodeSentinel a token that could, if the server were compromised, **read and
  write every private repository of that user** and change their settings. The guardrails above limit what the
  *application* does, not what the *token* could do in an attacker's hands.
- `public_repo` has the same breadth for all public repositories of the user.
- Tokens of OAuth Apps do not expire by default; revoking requires the user to remove the app on GitHub (or a new
  sign-in replaces it in the vault).
- The token is per user, not per repository: indexing one repository uses a token that can reach all of them.

## 6. Migration plan to a GitHub App (fine-grained, least-privilege)

1. **Register a GitHub App** (not an OAuth App) with repository permissions:
   - **Contents: Read** (tree, blobs, compare): indexing and reviews.
   - **Metadata: Read** (mandatory).
   - **Pull requests: Read** (PR review) and **Pull requests: Write** only if PR comments are kept;
     **Issues: Write** only if issue creation is kept.
   - **Webhooks**: subscribe to `push` (and `pull_request` if needed) through the App itself; the App's own webhook
     secret replaces the hand-added webhook of Part 11.
   - No administration, no workflow, no secrets, no deploy-key permissions.
2. **Installation per repository**: users install the App on *selected* repositories only. CodeSentinel lists the
   installation's repositories instead of `GET /user/repos`; private repositories no longer need `repo`.
3. **Installation tokens for server work**: the backend signs a short-lived JWT with the App's private key (kept like
   `TOKEN_ENC_KEY`: env/secret store, never in the repo) and exchanges it for an **installation access token**
   (expires after 1 hour, scoped to the installed repositories and permissions) for indexing, reviews and posting.
   Nothing long-lived is stored per user; the `TokenVault` keeps only what sign-in needs.
4. **User sign-in stays OAuth** ("GitHub App user-to-server" or the existing `read:user` login) only to identify the
   user; authorization to a repository comes from the installation, checked against the user's access.
5. **Approval flow unchanged**: drafts -> PENDING approval -> payload-hash-pinned outbox -> audit log; only the token
   used by `GitHubActionClient` changes to the installation token, with the PR/issue write permission.
6. **Migration steps**: ship the App alongside the OAuth App; for each connected repository, prompt the user to install
   the App; once installed, index/review/post with installation tokens; after a deadline, stop requesting
   `public_repo` / `repo` and delete stored upgraded tokens from the vault.
7. **Tests to add then**: installation-token minting with a fake GitHub, permission-denied paths (403 from a
   repository outside the installation), token expiry/refresh, and that no code path still uses a user token for
   repository content.

Result: read-only access to exactly the selected repositories, write access only where the user enabled PR/issue
writes, tokens that expire in an hour, and no single credential that can reach all of a user's private code.
