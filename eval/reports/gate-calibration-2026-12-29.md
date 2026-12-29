# Not-found gate calibration: `app.rag.max-distance` (Phase O3, 2026-12-29)

**Decision: 0.70** (was the provisional 0.80). Measured on `syedayan990/spring-petclinic` (indexed at `3604071`,
251 chunks in 50 files) with the production retrieval (`HybridRetriever`) and the production gate (`NotFoundGate`,
identifier / literal / coverage / overview bypasses included). No answer-model calls were made: the gate runs before
the answer call, so only the question embeddings were needed.

> **Indicative, not definitive.** The set is small: 70 questions (TUNE 54, HOLDOUT 16) on one repository. One question
> more or less moves a HOLDOUT percentage by 6 to 14 points.

## What changed after the first run (stated openly)

The first run used the rule "the lowest threshold that keeps at least 95 % of the TUNE answerable questions". It
recommended **0.64**. After seeing that result the rule was **refined** (user decision) because the two gate errors do
not cost the same:

- Refusing an **answerable** question gives the user a wrong "not found in the indexed code".
- Letting a **NOT_FOUND** question through costs one answer-model call; the model then still answers that it is not in
  the code (answer policy).

New rule, applied to **TUNE only**: keep 100 % of the answerable questions, refuse as many NOT_FOUND questions as
possible, and take the lowest threshold among ties. On TUNE, 0.64 and 0.70 refuse the same NOT_FOUND questions (10/25),
but 0.64 also refuses one answerable question (`H03`, a TUNE id despite its prefix); 0.70 keeps 29/29. So the rule gives
**0.70**. The 95 % rule is still printed by the harness as an alternative, so the refinement stays visible.

## Result

| Split | Threshold | Answerable kept | NOT_FOUND refused | NOT_FOUND precision | Answer-model calls saved |
|---|---|---|---|---|---|
| TUNE | 0.80 (old) | 29/29 (100 %) | 6/25 (24 %) | 100 % | 6/54 |
| TUNE | 0.64 (first rule) | 28/29 (96.6 %) | 10/25 (40 %) | 90.9 % | 11/54 |
| TUNE | **0.70 (chosen)** | **29/29 (100 %)** | **10/25 (40 %)** | **100 %** | **10/54** |
| HOLDOUT | 0.80 (old) | 7/7 (100 %) | 0/9 (0 %) | n/a | 0/16 |
| HOLDOUT | **0.70 (chosen)** | **6/7 (85.7 %)** | **4/9 (44.4 %)** | 80 % | 5/16 |

**HOLDOUT honestly:** at 0.70 one HOLDOUT answerable question, `H05`, is refused. Its best distance is about 0.701,
just over the threshold. HOLDOUT was not used to choose, and the threshold was not moved to rescue `H05`: 0.72 would keep
it on HOLDOUT, but choosing it because of HOLDOUT would turn HOLDOUT into tuning data. Against the old 0.80, HOLDOUT
trades one answerable question (7/7 -> 6/7) for four NOT_FOUND refusals (0/9 -> 4/9).

Even at 0.70 most NOT_FOUND questions still pass the gate (15/25 on TUNE, 5/9 on HOLDOUT). Many sit at distances close
to the answerable ones (TUNE NOT_FOUND median 0.598 vs answerable p90 0.628), so a distance threshold alone cannot
separate them; the answer policy behind the gate handles those.

```mermaid
xychart-beta
    title "TUNE: answerable recall (rising) vs NOT_FOUND recall (falling), %"
    x-axis "max-distance" [0.50, 0.54, 0.58, 0.62, 0.64, 0.66, 0.70, 0.74, 0.78, 0.82, 0.86, 0.90]
    y-axis "%" 0 --> 100
    line [76, 83, 83, 90, 97, 97, 100, 100, 100, 100, 100, 100]
    line [92, 80, 56, 44, 40, 40, 40, 36, 28, 16, 4, 0]
```

(First line: TUNE answerable recall. Second line: TUNE NOT_FOUND recall. The full 0.02-step tables are in the appendix.)

## Data

- **dataset-v1** (`eval/answer/dataset-v1.json`, unchanged): 50 questions, 36 answerable and 14 NOT_FOUND.
  - **Drift check** (read-only, `cs_readonly`, `BEGIN READ ONLY`): for each answerable question, are all its
    `expectedFiles` among repo 3's indexed file paths? **50/50 still match; none drifted; exclusion list: empty.**
    The harness repeats this check on every run.
- **Extra NOT_FOUND questions** (`eval/answer/gate-calibration-not-found-v1.json`, new): 20 questions, 7 Hinglish;
  6 out-of-repository (OFF_TOPIC) and 14 hard negatives (NEAR_MISS: plausible clinic features PetClinic does not have);
  14 TUNE, 6 HOLDOUT. Absence was checked read-only: no indexed chunk of repo 3 contains the key term of any of them.
- **rag-quality-v2 was skipped:** its repository (CodeSentinel-AI) is not connected in this database, and the code has
  changed a lot since the dataset's commit, so its labels would not match the index.

| id | lang | kind | split | question |
|---|---|---|---|---|
| UX01 | en | OFF_TOPIC | TUNE | How are push notifications sent to the mobile app with Firebase? |
| UX02 | en | OFF_TOPIC | TUNE | Where are the Terraform modules for the AWS infrastructure? |
| UX03 | en | OFF_TOPIC | HOLDOUT | How does the service publish events to RabbitMQ? |
| UX04 | en | OFF_TOPIC | TUNE | How is two-factor authentication with TOTP implemented? |
| UX05 | en | NEAR_MISS | TUNE | How does the clinic generate a PDF invoice after a visit? |
| UX06 | en | NEAR_MISS | TUNE | How are vet working hours and shift schedules stored? |
| UX07 | en | NEAR_MISS | HOLDOUT | How is a pet's vaccination history tracked with due dates? |
| UX08 | en | NEAR_MISS | TUNE | How can an owner upload a photo of their pet? |
| UX09 | en | NEAR_MISS | TUNE | How is the audit log of changes to owner records written? |
| UX10 | en | NEAR_MISS | HOLDOUT | How does the application support multiple clinic branches as separate tenants? |
| UX11 | en | NEAR_MISS | TUNE | How are microchip IDs of pets validated? |
| UX12 | en | NEAR_MISS | TUNE | How is the pharmacy inventory of medicines managed? |
| UX13 | en | NEAR_MISS | HOLDOUT | How does an owner rate or review a vet? |
| UX14 | hi-en | NEAR_MISS | TUNE | Owner ka password reset kaise hota hai, email link se? |
| UX15 | hi-en | NEAR_MISS | TUNE | Pet ka vaccination reminder SMS kaise bheja jata hai? |
| UX16 | hi-en | NEAR_MISS | HOLDOUT | Vet ki salary aur payroll kaha calculate hoti hai? |
| UX17 | hi-en | OFF_TOPIC | TUNE | Is project mein Elasticsearch index kaise banaya gaya hai? |
| UX18 | hi-en | OFF_TOPIC | TUNE | Visit ka online payment UPI se kaise hota hai? |
| UX19 | hi-en | OFF_TOPIC | HOLDOUT | Is service mein gRPC API kaise define ki gayi hai? |
| UX20 | hi-en | NEAR_MISS | TUNE | Pet ko adopt karne ka flow kaise kaam karta hai? |

## Cost

| Step | Calls | Spend |
|---|---|---|
| Question embeddings (run by the user, text-embedding-3-small) | 70 | about $0.00002 (about 1,000 tokens) |
| Re-run from the cache (this report) | 0 | $0 |
| **Total** | | **about $0.00002 of the $0.25 cap** |

## Limits

- One repository and 70 questions; the threshold is not validated on other repositories, sizes or languages.
- Distances depend on the embedding model (text-embedding-3-small); a model change needs a new calibration.
- The answer quality of the questions the gate lets through was not measured here (no answer-model calls).
- Labels for the 20 new questions were written by us and checked only by term absence.

## Reproduce

```powershell
# read-only DB user; DB_PASSWORD may be omitted (the driver reads pgpass); the key is needed only if the cache is empty
$env:DB_USERNAME = "cs_readonly"
.\mvnw -q -B -o surefire:test "-Dtest=GateCalibrationIT" "-Dsurefire.failIfNoSpecifiedTests=false" `
  "-Dcodesentinel.benchmark.live=true" "-Dbenchmark.jdbc-url=jdbc:postgresql://localhost:5432/codesentinel_db" `
  "-Dcalibration.repo=syedayan990/spring-petclinic"
# first run only (paid, about $0.00002): add "-Dbenchmark.embed=true" "-Dcodesentinel.benchmark.paid-embeddings=true"
```

## Appendix: harness output (re-run from the embedding cache with the refined rule)

### Not-found gate calibration (app.rag.max-distance)

- Questions measured: 70 (TUNE 54, HOLDOUT 16)
- Excluded (drift or -Dcalibration.exclude): none
- Current value: 0.8
- Rule: keep 100 % of the TUNE answerable questions, refuse as many NOT_FOUND questions as possible, lowest threshold among ties; chosen on TUNE only, HOLDOUT reported separately

#### Best vector distance

| Split | Set | n | min | p10 | p25 | p50 | p75 | p90 | max |
|---|---|---|---|---|---|---|---|---|---|
| TUNE | answerable | 29 | 0.256 | 0.302 | 0.382 | 0.414 | 0.488 | 0.628 | 0.682 |
| TUNE | NOT_FOUND | 25 | 0.484 | 0.527 | 0.549 | 0.598 | 0.788 | 0.833 | 0.876 |
| HOLDOUT | answerable | 7 | 0.342 | 0.342 | 0.403 | 0.431 | 0.502 | 0.701 | 0.701 |
| HOLDOUT | NOT_FOUND | 9 | 0.601 | 0.601 | 0.625 | 0.658 | 0.726 | 0.793 | 0.793 |

#### TUNE: gate at each threshold (production rules, bypasses included)

| max-distance | answerable kept | answerable recall | NOT_FOUND refused | NOT_FOUND recall | NOT_FOUND precision | model calls saved |
|---|---|---|---|---|---|---|
| 0.30 | 11/29 | 37.9 % | 24/25 | 96.0 % | 57.1 % | 42/54 |
| 0.32 | 11/29 | 37.9 % | 24/25 | 96.0 % | 57.1 % | 42/54 |
| 0.34 | 12/29 | 41.4 % | 24/25 | 96.0 % | 58.5 % | 41/54 |
| 0.36 | 13/29 | 44.8 % | 24/25 | 96.0 % | 60.0 % | 40/54 |
| 0.38 | 14/29 | 48.3 % | 24/25 | 96.0 % | 61.5 % | 39/54 |
| 0.40 | 17/29 | 58.6 % | 24/25 | 96.0 % | 66.7 % | 36/54 |
| 0.42 | 20/29 | 69.0 % | 24/25 | 96.0 % | 72.7 % | 33/54 |
| 0.44 | 20/29 | 69.0 % | 24/25 | 96.0 % | 72.7 % | 33/54 |
| 0.46 | 21/29 | 72.4 % | 24/25 | 96.0 % | 75.0 % | 32/54 |
| 0.48 | 21/29 | 72.4 % | 24/25 | 96.0 % | 75.0 % | 32/54 |
| 0.50 | 22/29 | 75.9 % | 23/25 | 92.0 % | 76.7 % | 30/54 |
| 0.52 | 22/29 | 75.9 % | 23/25 | 92.0 % | 76.7 % | 30/54 |
| 0.54 | 24/29 | 82.8 % | 20/25 | 80.0 % | 80.0 % | 25/54 |
| 0.56 | 24/29 | 82.8 % | 16/25 | 64.0 % | 76.2 % | 21/54 |
| 0.58 | 24/29 | 82.8 % | 14/25 | 56.0 % | 73.7 % | 19/54 |
| 0.60 | 25/29 | 86.2 % | 12/25 | 48.0 % | 75.0 % | 16/54 |
| 0.62 | 26/29 | 89.7 % | 11/25 | 44.0 % | 78.6 % | 14/54 |
| 0.64 | 28/29 | 96.6 % | 10/25 | 40.0 % | 90.9 % | 11/54 |
| 0.66 | 28/29 | 96.6 % | 10/25 | 40.0 % | 90.9 % | 11/54 |
| 0.68 | 28/29 | 96.6 % | 10/25 | 40.0 % | 90.9 % | 11/54 |
| **0.70** | 29/29 | 100.0 % | 10/25 | 40.0 % | 100.0 % | 10/54 |
| 0.72 | 29/29 | 100.0 % | 10/25 | 40.0 % | 100.0 % | 10/54 |
| 0.74 | 29/29 | 100.0 % | 9/25 | 36.0 % | 100.0 % | 9/54 |
| 0.76 | 29/29 | 100.0 % | 7/25 | 28.0 % | 100.0 % | 7/54 |
| 0.78 | 29/29 | 100.0 % | 7/25 | 28.0 % | 100.0 % | 7/54 |
| 0.80 | 29/29 | 100.0 % | 6/25 | 24.0 % | 100.0 % | 6/54 |
| 0.82 | 29/29 | 100.0 % | 4/25 | 16.0 % | 100.0 % | 4/54 |
| 0.84 | 29/29 | 100.0 % | 2/25 | 8.0 % | 100.0 % | 2/54 |
| 0.86 | 29/29 | 100.0 % | 1/25 | 4.0 % | 100.0 % | 1/54 |
| 0.88 | 29/29 | 100.0 % | 0/25 | 0.0 % | n/a | 0/54 |
| 0.90 | 29/29 | 100.0 % | 0/25 | 0.0 % | n/a | 0/54 |

```mermaid
xychart-beta
    title "TUNE: answerable recall (rising) vs NOT_FOUND recall (falling)"
    x-axis "max-distance" [0.30, 0.32, 0.34, 0.36, 0.38, 0.40, 0.42, 0.44, 0.46, 0.48, 0.50, 0.52, 0.54, 0.56, 0.58, 0.60, 0.62, 0.64, 0.66, 0.68, 0.70, 0.72, 0.74, 0.76, 0.78, 0.80, 0.82, 0.84, 0.86, 0.88, 0.90]
    y-axis "%" 0 --> 100
    line [38, 38, 41, 45, 48, 59, 69, 69, 72, 72, 76, 76, 83, 83, 83, 86, 90, 97, 97, 97, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 100]
    line [96, 96, 96, 96, 96, 96, 96, 96, 96, 96, 92, 92, 80, 64, 56, 48, 44, 40, 40, 40, 40, 40, 36, 28, 28, 24, 16, 8, 4, 0, 0]
```

#### Recommendation (TUNE only)

Set app.rag.max-distance to 0.70: it keeps 100 % of the TUNE answerable questions and refuses the most NOT_FOUND questions (lowest threshold among ties).

Alternative (earlier rule, not chosen): >= 95 % answerable recall would give 0.64.

TUNE answerable questions refused at the recommended threshold (ids): none

#### HOLDOUT (not used to choose)

At 0.70: answerable recall 85.7 % (6/7), NOT_FOUND recall 44.4 % (4/9), NOT_FOUND precision 80.0 %, model calls saved 5/16.

| max-distance | answerable kept | answerable recall | NOT_FOUND refused | NOT_FOUND recall | NOT_FOUND precision | model calls saved |
|---|---|---|---|---|---|---|
| 0.30 | 3/7 | 42.9 % | 9/9 | 100.0 % | 69.2 % | 13/16 |
| 0.32 | 3/7 | 42.9 % | 9/9 | 100.0 % | 69.2 % | 13/16 |
| 0.34 | 3/7 | 42.9 % | 9/9 | 100.0 % | 69.2 % | 13/16 |
| 0.36 | 3/7 | 42.9 % | 9/9 | 100.0 % | 69.2 % | 13/16 |
| 0.38 | 3/7 | 42.9 % | 9/9 | 100.0 % | 69.2 % | 13/16 |
| 0.40 | 3/7 | 42.9 % | 9/9 | 100.0 % | 69.2 % | 13/16 |
| 0.42 | 4/7 | 57.1 % | 9/9 | 100.0 % | 75.0 % | 12/16 |
| 0.44 | 5/7 | 71.4 % | 9/9 | 100.0 % | 81.8 % | 11/16 |
| 0.46 | 5/7 | 71.4 % | 9/9 | 100.0 % | 81.8 % | 11/16 |
| 0.48 | 5/7 | 71.4 % | 9/9 | 100.0 % | 81.8 % | 11/16 |
| 0.50 | 5/7 | 71.4 % | 9/9 | 100.0 % | 81.8 % | 11/16 |
| 0.52 | 6/7 | 85.7 % | 9/9 | 100.0 % | 90.0 % | 10/16 |
| 0.54 | 6/7 | 85.7 % | 9/9 | 100.0 % | 90.0 % | 10/16 |
| 0.56 | 6/7 | 85.7 % | 9/9 | 100.0 % | 90.0 % | 10/16 |
| 0.58 | 6/7 | 85.7 % | 9/9 | 100.0 % | 90.0 % | 10/16 |
| 0.60 | 6/7 | 85.7 % | 9/9 | 100.0 % | 90.0 % | 10/16 |
| 0.62 | 6/7 | 85.7 % | 8/9 | 88.9 % | 88.9 % | 9/16 |
| 0.64 | 6/7 | 85.7 % | 5/9 | 55.6 % | 83.3 % | 6/16 |
| 0.66 | 6/7 | 85.7 % | 4/9 | 44.4 % | 80.0 % | 5/16 |
| 0.68 | 6/7 | 85.7 % | 4/9 | 44.4 % | 80.0 % | 5/16 |
| **0.70** | 6/7 | 85.7 % | 4/9 | 44.4 % | 80.0 % | 5/16 |
| 0.72 | 7/7 | 100.0 % | 4/9 | 44.4 % | 100.0 % | 4/16 |
| 0.74 | 7/7 | 100.0 % | 2/9 | 22.2 % | 100.0 % | 2/16 |
| 0.76 | 7/7 | 100.0 % | 1/9 | 11.1 % | 100.0 % | 1/16 |
| 0.78 | 7/7 | 100.0 % | 1/9 | 11.1 % | 100.0 % | 1/16 |
| 0.80 | 7/7 | 100.0 % | 0/9 | 0.0 % | n/a | 0/16 |
| 0.82 | 7/7 | 100.0 % | 0/9 | 0.0 % | n/a | 0/16 |
| 0.84 | 7/7 | 100.0 % | 0/9 | 0.0 % | n/a | 0/16 |
| 0.86 | 7/7 | 100.0 % | 0/9 | 0.0 % | n/a | 0/16 |
| 0.88 | 7/7 | 100.0 % | 0/9 | 0.0 % | n/a | 0/16 |
| 0.90 | 7/7 | 100.0 % | 0/9 | 0.0 % | n/a | 0/16 |

HOLDOUT answerable questions refused at the recommended threshold (ids): H05
