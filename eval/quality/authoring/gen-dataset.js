// node eval/quality/authoring/gen-dataset.js . eval/quality/rag-quality-v2.json   (run from the repository root)
// Resolves every anchor in dataset-spec.js against git objects at COMMIT and refuses to write on any problem.
const { execFileSync } = require("child_process");
const fs = require("fs");
const path = require("path");
const [repoDir, outFile] = process.argv.slice(2);
const COMMIT = "4457f024a827964bae38abda9cf7d07745ae8db0";
const REPO = "syedayan990/CodeSentinel-AI";
const spec = require("./dataset-spec.js");
const git = (args) => execFileSync("git", args, { cwd: repoDir, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
const cache = new Map();
const lines = (p) => {
  if (!cache.has(p)) cache.set(p, git(["show", `${COMMIT}:${p}`]).replace(/\r\n/g, "\n").split("\n"));
  return cache.get(p);
};
const isCommented = (l) => /^\s*\/\//.test(l);
const errors = [];

function braceEnd(ls, startIdx) {
  let depth = 0, seen = false, inBlock = false, inText = false;
  for (let i = startIdx; i < ls.length; i++) {
    const l = ls[i];
    for (let j = 0; j < l.length; j++) {
      const c = l[j], rest = l.slice(j);
      if (inText) { if (rest.startsWith('"""')) { inText = false; j += 2; } continue; }
      if (inBlock) { if (rest.startsWith("*/")) { inBlock = false; j++; } continue; }
      if (rest.startsWith('"""')) { inText = true; j += 2; continue; }
      if (rest.startsWith("//")) break;
      if (rest.startsWith("/*")) { inBlock = true; j++; continue; }
      if (c === '"' || c === "'") { const q = c; j++; while (j < l.length && l[j] !== q) { if (l[j] === "\\") j++; j++; } continue; }
      if (c === "{") { depth++; seen = true; }
      if (c === "}") { depth--; if (seen && depth === 0) return i; }
    }
  }
  return -1;
}

function resolve(ev, ctx) {
  const ls = lines(ev.path);
  const hits = [];
  ls.forEach((l, i) => { if (l.includes(ev.anchor) && !isCommented(l)) hits.push(i); });
  if (hits.length === 0) { errors.push(`${ctx}: anchor not found in ${ev.path}: ${ev.anchor}`); return null; }
  if (hits.length > 1) { errors.push(`${ctx}: anchor not unique (${hits.length}x) in ${ev.path}: ${ev.anchor}`); return null; }
  const s = hits[0];
  let e;
  if (ev.span === "block") e = braceEnd(ls, s);
  else if (typeof ev.span === "number") e = s + ev.span - 1;
  else { e = -1; for (let i = s; i < ls.length; i++) if (ls[i].includes(ev.span.end) && !isCommented(ls[i])) { e = i; break; } }
  if (e < s || e >= ls.length) { errors.push(`${ctx}: cannot resolve end in ${ev.path} for ${ev.anchor}`); return null; }
  return { path: ev.path, startLine: s + 1, endLine: e + 1, anchor: ev.anchor };
}
const text = (r) => lines(r.path).slice(r.startLine - 1, r.endLine).join("\n");

const scopeFiles = git(["ls-tree", "-r", "--name-only", COMMIT, "--", "src/main", "pom.xml", "scripts"]).split("\n").filter(Boolean);
function absenceMatches(pattern) {
  const re = new RegExp(pattern, "i");
  const out = [];
  for (const p of scopeFiles) {
    const ls = lines(p);
    ls.forEach((l, i) => { if (re.test(l)) out.push(`${p}:${i + 1}`); });
  }
  return out;
}

const perCat = {};
const questions = spec.map((it) => {
  perCat[it.category] = (perCat[it.category] || 0) + 1;
  const split = perCat[it.category] <= 7 ? "TUNE" : "HOLDOUT";
  const base = { id: it.id, category: it.category, split, question: it.q, repository: REPO, commitSha: COMMIT, reviewStatus: "NEEDS_HUMAN_REVIEW" };
  if (it.absent) {
    const m = absenceMatches(it.absent);
    if (m.length) errors.push(`${it.id}: absence pattern /${it.absent}/i matches ${m.slice(0, 3).join(", ")}`);
    return { ...base, answerable: false, absenceReason: it.why,
      absenceEvidence: { pattern: it.absent, caseInsensitive: true, scope: ["src/main", "scripts", "pom.xml"], expectedMatches: 0 } };
  }
  const req = it.req.map((ev, k) => resolve(ev, `${it.id} req${k}`)).filter(Boolean);
  const acc = it.acc.map((ev, k) => resolve(ev, `${it.id} acc${k}`)).filter(Boolean);
  const reqText = req.map(text).join("\n");
  for (const fact of it.facts) for (const tok of fact.evidenceTokens) {
    if (!reqText.includes(tok)) errors.push(`${it.id}: fact token not in required evidence: ${tok}`);
  }
  return { ...base, answerable: true, requiredEvidence: req, acceptableEvidence: acc,
    expectedFacts: it.facts.map((x) => ({ text: x.text, evidenceTokens: x.evidenceTokens })) };
});

if (errors.length) { console.error(errors.join("\n")); process.exit(1); }
const ids = new Set(questions.map((q) => q.id));
if (ids.size !== questions.length) { console.error("duplicate ids"); process.exit(1); }
const dataset = {
  version: "rag-quality-v2-draft",
  sourceRepository: REPO,
  commitSha: COMMIT,
  labelPolicy: "Every label is a DRAFT written from the pinned source by an assistant (reviewStatus NEEDS_HUMAN_REVIEW) and mechanically verified (files, line ranges, anchors, fact tokens, absence patterns) against git objects at commitSha. A label becomes ground truth only when the project owner sets reviewStatus to HUMAN_VERIFIED and records reviewedBy.",
  indexingNote: "At this commit the indexer stores only .java files. Items whose required evidence is pom.xml, application.yml or SQL are labelled from source and are EXPECTED to fail retrieval until configuration indexing exists; they measure that gap.",
  splitPolicy: "Per category the first 7 items are TUNE and the last 3 are HOLDOUT. Never tune on HOLDOUT.",
  categories: ["ARCHITECTURE", "AUTHENTICATION", "DATABASE_CONFIG", "SPECIFIC_METHOD", "CROSS_FILE_FLOW", "DEBUGGING", "OUT_OF_REPOSITORY", "HARD_NEGATIVE"],
  questions,
};
fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, JSON.stringify(dataset, null, 2) + "\n");
const counts = {};
for (const q of questions) { const k = `${q.category}/${q.split}`; counts[k] = (counts[k] || 0) + 1; }
console.log("ok", questions.length, JSON.stringify(counts));
