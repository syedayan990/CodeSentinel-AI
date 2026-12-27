import fs from 'node:fs';
import { handoff } from './support/handoff.js';
import { inspect } from './support/inspection.js';

/*
 * Refuses to run unless the isolated harness is up and the safety settings are intact. Never prints secrets.
 */
export default async function globalSetup(config) {
  const project = config.projects[0];
  const use = project?.use ?? {};
  const traceMode = typeof use.trace === 'object' ? use.trace.mode : use.trace;
  const videoMode = typeof use.video === 'object' ? use.video.mode : use.video;
  if ((traceMode ?? 'off') !== 'off' || (videoMode ?? 'off') !== 'off' || use.recordHar || use.contextOptions?.recordHar) {
    throw new Error('refusing: trace, video and HAR must be off (they would record the JWT)');
  }
  if (config.workers !== 1) throw new Error('refusing: E2E runs with exactly one worker');
  if (use.channel !== 'chrome' || !fs.existsSync('C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe')) {
    throw new Error('refusing: the installed system Chrome is required (no browser download)');
  }
  const h = handoff();
  const health = await inspect.health();
  if (!health.ok) throw new Error('the test backend inspection server is not healthy');
  const egress = await inspect.egress();
  if (Object.values(egress.selfTest).some((v) => v !== 'BLOCKED')) throw new Error('refusing: the backend egress self-test did not pass');
  if (egress.violations.length) throw new Error('refusing: the backend already recorded refused outbound connections');
  if (!h.users['e2e-user']) throw new Error('refusing: the seeded users are missing');
}
