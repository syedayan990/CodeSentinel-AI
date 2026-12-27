/*
 * DEMO DATA for the Observability screen. The series names mirror the real Prometheus metrics
 * (codesentinel_chat_answers_total, codesentinel_llm_tokens_total, codesentinel_llm_cost_usd_total,
 * codesentinel_mcp_tool_seconds_*, http_server_requests_seconds_*), but every value here is
 * generated. The browser never reads the management port.
 */

// Deterministic pseudo-random numbers so the charts look the same on every load.
function seeded(seed) {
  let s = seed;
  return () => {
    s = (s * 16807) % 2147483647;
    return (s - 1) / 2147483646;
  };
}

const rand = seeded(42);
const HOURS = 24;

// Office-hours shape: quiet at night, a morning ramp, a post-lunch peak.
const dayShape = (h) => 0.25 + 0.75 * Math.max(0, Math.sin(((h - 6) / 15) * Math.PI));

export const hourLabels = Array.from({ length: HOURS }, (_, i) => {
  const d = new Date();
  d.setMinutes(0, 0, 0);
  d.setHours(d.getHours() - (HOURS - 1 - i));
  return `${String(d.getHours()).padStart(2, '0')}:00`;
});

const hourOfDay = (i) => (new Date().getHours() - (HOURS - 1 - i) + 48) % 24;

export const requestVolume = Array.from({ length: HOURS }, (_, i) => {
  const base = 180 * dayShape(hourOfDay(i));
  return {
    ok: Math.round(base + rand() * 40),
    clientErr: Math.round(base * 0.03 + rand() * 4),
    serverErr: Math.round(rand() < 0.2 ? rand() * 5 : 0),
  };
});

export const latency = Array.from({ length: HOURS }, (_, i) => {
  const load = dayShape(hourOfDay(i));
  const p50 = 140 + load * 60 + rand() * 25;
  return {
    p50: Math.round(p50),
    p95: Math.round(p50 * 3.1 + rand() * 120),
    p99: Math.round(p50 * 5.4 + rand() * 300),
  };
});

export const answersByRoute = [
  { route: 'llm', label: 'Model answered', value: 412, color: 'var(--blue-400)' },
  { route: 'cache', label: 'Exact cache', value: 138, color: 'var(--teal-400)' },
  { route: 'semantic_cache', label: 'Semantic cache', value: 71, color: 'var(--teal-300)' },
  { route: 'symbol_index', label: 'Symbol index', value: 64, color: 'var(--indigo-400)' },
  { route: 'not_found_gate', label: 'Not found (no model call)', value: 37, color: 'var(--text-3)' },
];

export const tokensByOperation = [
  { label: 'chat', input: 1_284_000, output: 96_400 },
  { label: 'review', input: 612_000, output: 41_800 },
  { label: 'action_draft', input: 88_000, output: 9_600 },
  { label: 'embedding', input: 214_000, output: 0 },
];

export const costByModel = [
  { label: 'gpt-5.4-mini', value: 1.8434, color: 'var(--blue-400)' },
  { label: 'gpt-5.4-nano', value: 0.1127, color: 'var(--teal-400)' },
  { label: 'text-embedding-3-small', value: 0.0043, color: 'var(--indigo-400)' },
];

export const costTrend = Array.from({ length: HOURS }, (_, i) => +(0.02 + dayShape(hourOfDay(i)) * 0.13 + rand() * 0.02).toFixed(4));

export const mcpTools = [
  { tool: 'searchCode', ok: 186, denied: 4, error: 0, p95: 84 },
  { tool: 'readFileLines', ok: 121, denied: 9, error: 2, p95: 412 },
  { tool: 'findSymbol', ok: 77, denied: 1, error: 0, p95: 31 },
  { tool: 'listRepos', ok: 42, denied: 0, error: 0, p95: 18 },
];

export const errorSummary = [
  { status: 429, uri: '/api/chat', count: 23, note: 'Per-user chat rate limit' },
  { status: 404, uri: '/api/repos/{repoId}/index', count: 11, note: 'Unknown or foreign repository' },
  { status: 409, uri: '/api/chat', count: 6, note: 'Repository not indexed yet' },
  { status: 502, uri: '/api/agent/runs', count: 2, note: 'GitHub API unavailable' },
];

export const sparkFrom = (arr, key) => arr.map((d) => (key ? d[key] : d));
