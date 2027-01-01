# Multi-language questions

`questions-v1.json` holds 22 questions about four public repositories, one per newly supported language:

| Repository | Commit | Language |
|---|---|---|
| `psf/requests` | `c184a0aa7339f34552864ca8adcd1b9b5191e9ea` | Python |
| `expressjs/express` | `2b40687138943154feb41dbf378b3c795db54c72` | JavaScript |
| `sindresorhus/ky` | `1feef4d0774c3704a5bf1e36f3c9f4e10367b72a` | TypeScript |
| `spf13/cobra` | `7e347144575b042e329f09a3d14110197f6d293a` | Go |

The commits are those of the live run the facts come from, pinned as full hashes so an index can be checked against
them exactly.

## What each item records

| Field | Meaning |
|---|---|
| `expectedOutcome` | `symbol_index` (answered from the symbol index, no model call), `answer` (a cited model answer), `not_found` (the not-found answer) or `technology_absent` (the technology-check answer) |
| `expectedFiles` | Files the answer must cite; for `technology_absent`, the project file its dependency list comes from |
| `expectedSymbol`, `expectedLine` | The declaration, where known; a `symbol_index` item always has both |
| `reviewStatus` | `HUMAN_VERIFIED` (with `reviewedBy`) or `NEEDS_HUMAN_REVIEW` |

The symbol locations and the files answers were built from were checked by hand in the live run. The wording of
the answer questions was written for the dataset around those facts. The technology and not-found items are
drafts: for example, if ky's README compares it with axios, T03 becomes an ordinary cited answer rather than
`technology_absent`.

## Checks and runs

`MultilangDatasetTest` checks the file offline: the schema, unique ids and questions, known outcomes and review
statuses, a reviewer for every verified item, and relative paths. It makes no network, database or model call.

No runner takes this file yet. `AnswerQualityEvalIT` evaluates one repository against the `dataset-v1` format, so a
run of these questions needs each repository indexed at its pinned commit and a runner that switches repositories
per item. It is a paid run and has not been made.
