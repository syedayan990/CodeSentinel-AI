import fs from 'node:fs';
import path from 'node:path';

/*
 * Reads the owner-only hand-off file the test backend wrote into the run directory. Tokens stay in this process's
 * memory: they are never logged, never put in a URL, an environment variable or a command line, and errors never
 * include the file's contents.
 */

let cached = null;

function handoffPath() {
  const p = process.env.CODESENTINEL_E2E_HANDOFF;
  if (!p || !path.isAbsolute(p) || !/cs-e2e-\d{8}-\d{6}-[a-f0-9]{6}[\\/]handoff\.json$/.test(p)) {
    throw new Error('CODESENTINEL_E2E_HANDOFF must be the absolute path of the run hand-off file (set by run-e2e.ps1)');
  }
  return p;
}

function isLoopbackUrl(value) {
  try {
    const u = new URL(value);
    return u.protocol === 'http:' && u.hostname === '127.0.0.1';
  } catch {
    return false;
  }
}

export function handoff() {
  if (cached) return cached;
  let data;
  try {
    data = JSON.parse(fs.readFileSync(handoffPath(), 'utf8'));
  } catch (error) {
    // The cause is deliberately not attached: a JSON parse error can quote file content (tokens) into logs.
    // eslint-disable-next-line preserve-caught-error
    throw new Error(`could not read the hand-off file (${error.code ?? 'invalid JSON'})`);
  }
  if (data.version !== 1 || !data.users || typeof data.inspectionSecret !== 'string') {
    throw new Error('the hand-off file is not a version 1 E2E hand-off');
  }
  for (const key of ['appBaseUrl', 'viteBaseUrl', 'inspectionUrl', 'fakeGitHubUrl', 'fakeOpenAiUrl']) {
    if (!isLoopbackUrl(data[key])) throw new Error(`hand-off ${key} is not a 127.0.0.1 URL`);
  }
  cached = Object.freeze(data);
  return cached;
}

/** The seeded user's JWT (memory only). */
export function tokenFor(login) {
  const user = handoff().users[login];
  if (!user?.token) throw new Error(`no seeded user ${login}`);
  return user.token;
}

export function userIdFor(login) {
  return handoff().users[login].userId;
}

/** Reads the 20-second token after POST /tokens/short-lived wrote it; deletes nothing (the backend owns it). */
export function readShortToken() {
  const file = path.join(path.dirname(handoffPath()), 'short-token.json');
  const data = JSON.parse(fs.readFileSync(file, 'utf8'));
  return data.token;
}
