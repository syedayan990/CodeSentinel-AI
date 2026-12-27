import { handoff } from './handoff.js';

/*
 * Client for the protected inspection server (Node side only; never the browser). Every call carries the per-run
 * secret header; the server refuses browser-shaped requests. Only predefined snapshots and fault controls exist.
 */

async function call(method, path, body) {
  const h = handoff();
  const response = await fetch(new URL(path, h.inspectionUrl), {
    method,
    headers: { 'X-E2E-Inspection': h.inspectionSecret, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!response.ok) throw new Error(`inspection ${method} ${path} answered ${response.status}`);
  return response.json();
}

export const inspect = {
  health: () => call('GET', '/health'),
  github: () => call('GET', '/journal/github'),
  openai: () => call('GET', '/journal/openai'),
  egress: () => call('GET', '/egress'),
  db: (login) => call('GET', `/snapshot/db?login=${encodeURIComponent(login)}`),
  dbGlobal: () => call('GET', '/snapshot/db-global'),
  redis: () => call('GET', '/snapshot/redis'),
  githubFaults: (faults) => call('POST', '/faults/github', faults),
  resetFaults: () => call('POST', '/faults/reset'),
  mintShortToken: () => call('POST', '/tokens/short-lived'),
};

/** Fake GitHub journal entries recorded after `sinceSeq`. */
export async function githubSince(sinceSeq) {
  const j = await inspect.github();
  return j.entries.filter((e) => e.seq > sinceSeq);
}

export async function githubSeq() {
  const j = await inspect.github();
  return j.entries.reduce((max, e) => Math.max(max, e.seq), 0);
}

export async function openaiSince(sinceSeq) {
  const j = await inspect.openai();
  return j.calls.filter((c) => c.seq > sinceSeq);
}

export async function openaiSeq() {
  const j = await inspect.openai();
  return j.calls.reduce((max, c) => Math.max(max, c.seq), 0);
}

/** Polls until `check(value)` is truthy. */
export async function eventually(read, check, { timeout = 60_000, interval = 500, what = 'condition' } = {}) {
  const deadline = Date.now() + timeout;
  let last;
  while (Date.now() < deadline) {
    last = await read();
    if (check(last)) return last;
    await new Promise((r) => setTimeout(r, interval));
  }
  throw new Error(`timed out waiting for ${what}`);
}
