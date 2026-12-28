# GitHub App mode (least-privilege repository access)

CodeSentinel can reach repositories in two ways, chosen with `CODESENTINEL_GITHUB_AUTH_MODE`:

| Mode | Repository access | Default |
|------|-------------------|---------|
| `oauth` | The signed-in user's GitHub OAuth token (sign-in asks only for `read:user`; write access is an opt-in upgrade, see [github-permissions.md](github-permissions.md)). | yes |
| `app` | Short-lived **installation tokens** of the CodeSentinel GitHub App, each narrowed to one repository and to the permissions of one operation. | no |

Sign-in is GitHub OAuth in both modes; it only tells CodeSentinel who you are.

## Why

An OAuth App can only ask for coarse scopes. Posting a comment on a private repository needs `repo`, and `repo` gives
read **and write** access to **every** repository the user can reach, for as long as the token lives. A GitHub App
works the other way round:

- it is installed on chosen repositories only;
- each token CodeSentinel uses is created for **one repository** and **one operation's permissions**;
- tokens expire after at most one hour (GitHub's limit), and write tokens are revoked right after use.

## Permissions to give the App

Repository permissions (everything else: **No access**):

| Permission | Access | Used for |
|------------|--------|----------|
| Contents | Read-only | indexing (trees, blobs, commits, compare), webhook re-index, file contents during a review |
| Pull requests | Read-only | the review agent reads a pull request, its files and its diff |
| Issues | Read and write | posting an **approved** proposal: create an issue, or comment on a pull request (a PR comment is an issue comment) |
| Metadata | Read-only | required by GitHub for every App |

CodeSentinel never pushes code and never opens pull requests, so it never needs **Contents: write**.

Each operation asks for a subset only (code: `RepoPurpose`):

| Operation | Token permissions | Cached? |
|-----------|-------------------|---------|
| Indexing, chat context | contents: read, metadata: read | yes, until 5 minutes before it expires |
| Review agent | pull_requests: read, contents: read, metadata: read | yes |
| Checking for an already-posted proposal | issues: read, metadata: read | yes |
| Posting an approved proposal | issues: write, metadata: read | **no**: one token per post, revoked right after it |
| Listing repositories to connect | metadata: read (no repository filter) | no, revoked after the list |

Tokens are kept in memory only (never Redis, never the database) and are never logged.

## Create the App

1. GitHub → Settings → Developer settings → **GitHub Apps** → New GitHub App.
2. Homepage URL: your CodeSentinel address (for example `http://localhost`).
3. Callback URL: not needed for repository access (sign-in uses the OAuth App). Leave "Request user authorization" off.
4. Webhook: if you use push-triggered re-indexing, set the webhook URL to `https://<your host>/api/webhooks/github` and
   the secret to the same value as `GITHUB_WEBHOOK_SECRET`; subscribe to **Push** events. Otherwise turn the webhook off.
5. Repository permissions: exactly the table above.
6. "Where can this GitHub App be installed?": Only on this account (or Any account, if others will install it).
7. Create it, note the **App ID**, and **generate a private key** (a `.pem` file).
8. Install the App on your account and choose the repositories CodeSentinel may read.

## Configure CodeSentinel

```dotenv
CODESENTINEL_GITHUB_AUTH_MODE=app
GITHUB_APP_ID=123456
# the .pem content (newlines may be written as \n), or a path to the file:
GITHUB_APP_PRIVATE_KEY=-----BEGIN RSA PRIVATE KEY-----\n...\n-----END RSA PRIVATE KEY-----
# GITHUB_APP_PRIVATE_KEY_PATH=/run/secrets/codesentinel-app.pem
GITHUB_APP_INSTALL_URL=https://github.com/apps/<your-app-slug>/installations/new
```

The private key is read from the environment (or the file) only, never from `application.yml`, and is never logged.
PKCS#1 (`BEGIN RSA PRIVATE KEY`, what GitHub gives you) and PKCS#8 (`BEGIN PRIVATE KEY`) both work. The App JWT is
RS256 with `iat` 60 seconds in the past, `exp` 9 minutes later and `iss` = the App ID.

With `CODESENTINEL_GITHUB_AUTH_MODE=oauth` (the default) none of these are read and nothing changes.

## What users see

- **Connect repository** lists the repositories of the App installation on the user's own GitHub account.
- A repository without the App installed answers `409 GITHUB_APP_NOT_INSTALLED`, and the app shows
  **Install the GitHub App** with the link from `GITHUB_APP_INSTALL_URL`.
- Approving a proposal no longer asks for an OAuth scope upgrade: the App's `Issues: write` is the permission. If the
  installation does not grant it, posting fails with `GITHUB_ACCESS_DENIED` and nothing is posted.

## Limitations (honest)

- **Only installations on the user's own account are used.** An installation token is not limited by what the user
  may access, so CodeSentinel checks that the installation belongs to the signed-in user's GitHub login. Installations
  on an **organisation** are refused for now: proving that a user may act for an organisation needs a GitHub App
  user-to-server token, which is not implemented yet.
- Installation ids are looked up per repository and cached in memory for 10 minutes; no database change was needed.
- An installation token, once created, is valid until it expires or is revoked; read tokens are reused for up to about
  55 minutes. Uninstalling the App or removing a repository from it takes effect for new tokens immediately.
