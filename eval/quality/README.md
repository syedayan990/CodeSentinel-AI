# RAG quality evaluation (Milestone 1)

`rag-quality-v2.json` is an 80-question dataset for measuring retrieval and answer quality separately.
It is pinned to **`syedayan990/CodeSentinel-AI` at commit `4457f024a827964bae38abda9cf7d07745ae8db0`**.

**Every label is a draft (`reviewStatus: NEEDS_HUMAN_REVIEW`).** Labels were written from the pinned source and
verified mechanically, but nobody has reviewed them yet. A label becomes ground truth only when the project owner sets
`reviewStatus` to `HUMAN_VERIFIED` and fills in `reviewedBy`. The offline test refuses `HUMAN_VERIFIED` without a reviewer.

## Coverage

| Category | TUNE | HOLDOUT | Answerable |
|---|---|---|---|
| ARCHITECTURE | 7 | 3 | yes |
| AUTHENTICATION | 7 | 3 | yes |
| DATABASE_CONFIG | 7 | 3 | yes |
| SPECIFIC_METHOD | 7 | 3 | yes |
| CROSS_FILE_FLOW | 7 | 3 | yes |
| DEBUGGING | 7 | 3 | yes |
| OUT_OF_REPOSITORY | 7 | 3 | no |
| HARD_NEGATIVE | 7 | 3 | no |

Within each category the first 7 items are TUNE and the last 3 are HOLDOUT. Never tune on HOLDOUT.

At this commit the indexer stores only `.java` files. Questions whose required evidence lives in `pom.xml`,
`application.yml` or SQL migrations (most of DATABASE_CONFIG, part of ARCHITECTURE) are labelled from source anyway.
They are **expected to fail retrieval** until configuration indexing exists; measuring that gap is the point.

## What each item records

- **Answerable items:**
  - `requiredEvidence` and `acceptableEvidence` spans, each with a path, an inclusive 1-based line range, and an
    `anchor` that must appear on the range's first line;
  - `expectedFacts`, each with `evidenceTokens` that must literally appear inside the required evidence.
- **Unanswerable items:**
  - `absenceReason`;
  - `absenceEvidence`: a case-insensitive pattern that must have zero matches in `src/main`, `scripts` and `pom.xml`
    at the pinned commit.

## Verification (offline, free)

`RagQualityDatasetTest` reads blobs at the pinned commit straight from the git object store; there is no network,
database or model call. It checks:

- the schema;
- 8 categories × 10, split 7 TUNE / 3 HOLDOUT;
- unique ids and question text;
- the review-status policy;
- every path, line range and anchor;
- every fact token;
- every absence pattern.

If git or the commit is unavailable, the source checks are **skipped**, not failed.

```
mvnw -o test -Dtest=RagQualityDatasetTest            # from the repository root
mvnw -o test -Dtest=RagQualityDatasetTest -Dquality.repoDir=<path-to-a-clone>   # when building elsewhere
```

## Editing the dataset

Never type line numbers by hand. Edit `authoring/dataset-spec.js`, which holds anchors, not line numbers, and
regenerate from the repository root (requires Node):

```
node eval/quality/authoring/gen-dataset.js . eval/quality/rag-quality-v2.json
```

The generator refuses to write if any anchor is missing or ambiguous, any fact token falls outside its required
evidence, or any absence pattern matches. The current file regenerates byte-identically. Regenerating resets every
`reviewStatus` to `NEEDS_HUMAN_REVIEW`, so do reviews after the last regeneration.

## Metrics

`eval/answer/metrics/EvidenceMetrics` sits next to the file-level `AnswerMetrics`.

- **Retrieval** (a retrieved span counts when it is in the same file and its lines overlap a required span):
  - Hit@1/3/6, Recall@6 against required evidence, MRR;
  - correct NOT_FOUND rate;
  - per-channel contribution (taken from the development trace's pre-fusion candidate lists);
  - duplicate count and largest per-file share of the top 6.
- **Answers:**
  - citation precision (cited spans that overlap required or acceptable evidence);
  - citation coverage (required spans that some citation overlaps);
  - factual correctness, completeness, unsupported-claim rate and correct NOT_FOUND answer rate, aggregated from
    **human** grades (`HumanGrade`).

Answer length is not an input anywhere, so padding never raises a score; unsupported extra claims lower it. Model
grading may help triage but is never the authority.

## Relation to the existing datasets

| Dataset | Fixture | Content | Gap it leaves |
|---|---|---|---|
| `RetrievalBenchmarkIT` (in test code) | `syedayan990/FluxGateShield` @ `4d358a7` | 47 single-method positives, 11 general and 17 hard negatives, file/method level | no architecture, config, cross-file or debugging questions; fixture not checked out locally, so 6 dependency-based hard negatives can't be source-checked |
| `eval/answer/dataset-v1.json` | `spring-projects/spring-petclinic` @ `3be767b` | 36 answerable + 14 unanswerable, file level, no line ranges | no line-level evidence; no auth or debugging categories; source not checked out locally |
| `rag-quality-v2.json` (this file) | `syedayan990/CodeSentinel-AI` @ `4457f02` | 60 answerable + 20 negatives, line level, all 8 categories | drafts only; one repository; needs a connected and indexed copy at exactly this commit for a live run |
