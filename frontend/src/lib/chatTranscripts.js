/*
 * The chat transcript survives a reload of this tab.
 *
 * sessionStorage only (this tab, gone when it closes), one key per signed-in user, per repository the last
 * MAX_TURNS finished turns. Only what the page shows is kept: question, answer text, status, citations and the
 * like. Never a token: the access token lives in memory only and the refresh token in an HttpOnly cookie.
 * Cleared on sign-out and when another user signs in. Corrupted, foreign or oversized data is dropped silently.
 */

const PREFIX = 'codesentinel.chat.v1.';
export const MAX_TURNS = 20;
/** Characters of JSON per user; above it the oldest turns are dropped, and if that is not enough nothing is kept. */
export const MAX_CHARS = 1_500_000;
const FINISHED = new Set(['done', 'error', 'stopped']);

function storage() {
  try {
    return window.sessionStorage;
  } catch {
    return null;
  }
}

const keyFor = (userId) => `${PREFIX}${userId}`;

function keys(s) {
  const out = [];
  for (let i = 0; i < s.length; i += 1) {
    const k = s.key(i);
    if (k && k.startsWith(PREFIX)) out.push(k);
  }
  return out;
}

/** The parts of a finished turn that are shown again after a reload. */
function slim(turn) {
  return {
    question: turn.question,
    // the file name only: an image preview never goes into storage
    image: typeof turn.image?.name === 'string' ? { name: turn.image.name } : null,
    status: turn.status,
    text: typeof turn.text === 'string' ? turn.text : '',
    meta: turn.meta ?? null,
    result: turn.result ?? null,
    error: turn.error ? { code: turn.error.code ?? null, message: turn.error.message ?? null, retryAfterSeconds: null } : null,
    steps: Array.isArray(turn.steps) ? turn.steps : [],
    startedAt: typeof turn.startedAt === 'number' ? turn.startedAt : null,
  };
}

function valid(turn) {
  return (
    turn && typeof turn === 'object' && typeof turn.question === 'string' && FINISHED.has(turn.status) && typeof turn.text === 'string'
  );
}

/** Saves the finished turns of every repository for this user (in progress turns are not saved). */
export function saveChatTranscripts(userId, threads) {
  const s = storage();
  if (!s || userId == null) return;
  const data = {};
  for (const [repoId, turns] of Object.entries(threads ?? {})) {
    const done = (Array.isArray(turns) ? turns : []).filter((t) => FINISHED.has(t?.status)).map(slim);
    if (done.length) data[repoId] = done.slice(-MAX_TURNS);
  }
  try {
    let json = JSON.stringify({ v: 1, threads: data });
    // too big: drop the oldest turns of the longest thread until it fits
    while (json.length > MAX_CHARS) {
      const longest = Object.keys(data).sort((a, b) => data[b].length - data[a].length)[0];
      if (!longest || data[longest].length === 0) {
        s.removeItem(keyFor(userId));
        return;
      }
      data[longest] = data[longest].slice(1);
      json = JSON.stringify({ v: 1, threads: data });
    }
    s.setItem(keyFor(userId), json);
  } catch {
    // quota exceeded or storage disabled: the transcript is simply not kept
  }
}

/**
 * The saved transcripts of this user ({repoId: turns[]}, turns get fresh ids), or {} when there are none or the data
 * is unusable. Transcripts of any OTHER user in this tab are deleted.
 */
export function loadChatTranscripts(userId) {
  const s = storage();
  if (!s || userId == null) return {};
  for (const k of keys(s)) {
    if (k !== keyFor(userId)) s.removeItem(k);
  }
  const raw = s.getItem(keyFor(userId));
  if (!raw) return {};
  try {
    if (raw.length > MAX_CHARS) throw new Error('oversized');
    const parsed = JSON.parse(raw);
    if (!parsed || parsed.v !== 1 || typeof parsed.threads !== 'object' || Array.isArray(parsed.threads)) throw new Error('shape');
    const out = {};
    for (const [repoId, turns] of Object.entries(parsed.threads)) {
      if (!/^\d+$/.test(repoId) || !Array.isArray(turns)) continue;
      const ok = turns.filter(valid).slice(-MAX_TURNS).map((t, i) => ({ ...slim(t), id: `saved-${repoId}-${i}` }));
      if (ok.length) out[repoId] = ok;
    }
    return out;
  } catch {
    s.removeItem(keyFor(userId));
    return {};
  }
}

/** Forgets every saved transcript in this tab (sign-out). */
export function clearChatTranscripts() {
  const s = storage();
  if (!s) return;
  for (const k of keys(s)) s.removeItem(k);
}
