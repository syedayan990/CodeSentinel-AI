import { describe, expect, it, vi } from 'vitest';
import { http, HttpResponse } from 'msw';
import { server } from '../../test/server';
import { frame, splitEvery, sseResponse } from '../../test/sse';
import { problem } from '../../test/fixtures';
import { streamChat } from '../chatStream';
import { onUnauthorized, setAccessToken } from '../session';

const META = { requestId: 'r-1', excerptsSent: 3, vectorHits: 5, keywordHits: 2, bestDistance: 0.21 };
const DONE = {
  found: true,
  grounded: true,
  citations: [{ id: 1, filePath: 'src/A.java', startLine: 3, endLine: 9, symbol: 'A.run', url: 'https://github.com/o/r/blob/abc/src/A.java#L3-L9' }],
  usage: { promptTokens: 100, completionTokens: 20, totalTokens: 120 },
  model: 'gpt-test',
  latencyMs: 812,
  answer: 'Héllo wörld [1]',
  answeredBy: 'llm',
};

function collect() {
  const events = { meta: [], tokens: [], done: [], errors: [] };
  return {
    events,
    handlers: {
      onMeta: (m) => events.meta.push(m),
      onToken: (t) => events.tokens.push(t),
      onDone: (d) => events.done.push(d),
      onError: (e) => events.errors.push(e),
    },
  };
}

function serve(pieces, options) {
  let body = null;
  server.use(
    http.post('/api/chat/stream', async ({ request }) => {
      body = await request.json();
      return sseResponse(pieces, options);
    }),
  );
  return () => body;
}

const FULL = frame('meta', META) + ': heartbeat\n\n' + frame('token', { t: 'Héllo ' }) + frame('token', { t: 'wörld' }) + frame('done', DONE);

describe('streamChat (POST /api/chat/stream)', () => {
  it('parses meta, token and done frames and posts {repoId, question}', async () => {
    const sent = serve([FULL]);
    setAccessToken('t.t.t');
    const { events, handlers } = collect();
    const result = await streamChat({ repoId: 11, question: 'How does it work?', ...handlers });
    expect(sent()).toEqual({ repoId: 11, question: 'How does it work?' });
    expect(events.meta).toEqual([META]);
    expect(events.tokens.join('')).toBe('Héllo wörld');
    expect(events.done).toEqual([DONE]);
    expect(result).toEqual({ terminal: 'done' });
  });

  it('handles frames split at every possible chunk boundary, including inside UTF-8 characters', async () => {
    const bytes = new TextEncoder().encode(FULL);
    for (const size of [1, 2, 3, 7, 64]) {
      const chunks = [];
      for (let i = 0; i < bytes.length; i += size) chunks.push(bytes.slice(i, i + size));
      serve(chunks);
      setAccessToken('t.t.t');
      const { events, handlers } = collect();
      await streamChat({ repoId: 1, question: 'abc', ...handlers });
      expect(events.tokens.join(''), `chunk size ${size}`).toBe('Héllo wörld');
      expect(events.done).toHaveLength(1);
      expect(events.meta).toHaveLength(1);
    }
  });

  it('accepts CRLF line endings, also when a CRLF pair is split across chunks', async () => {
    const crlf = frame('meta', META, '\r\n') + frame('token', { t: 'ok' }, '\r\n') + frame('done', DONE, '\r\n');
    for (const size of [1, 5, 13]) {
      serve(splitEvery(crlf, size));
      setAccessToken('t.t.t');
      const { events, handlers } = collect();
      const result = await streamChat({ repoId: 1, question: 'abc', ...handlers });
      expect(events.tokens, `chunk size ${size}`).toEqual(['ok']);
      expect(result.terminal).toBe('done');
    }
  });

  it('passes status events (Phase I) to onStatus in order, counts only', async () => {
    const statuses = [];
    server.use(
      http.post('/api/chat/stream', () =>
        sseResponse([
          frame('status', { stage: 'understanding', detail: null, elapsedMs: 2 }),
          frame('status', { stage: 'reading', detail: { excerpts: 12, files: 7 }, elapsedMs: 900 }),
          frame('meta', { requestId: 'r', excerptsSent: 12 }),
          frame('status', { stage: 'thinking', detail: null, elapsedMs: 950 }),
          frame('done', { found: true, answer: 'x' }),
        ]),
      ),
    );
    setAccessToken('t.t.t');
    const result = await streamChat({ repoId: 1, question: 'q?', onStatus: (s) => statuses.push(s) });
    expect(result.terminal).toBe('done');
    expect(statuses.map((s) => s.stage)).toEqual(['understanding', 'reading', 'thinking']);
    expect(statuses[1].detail).toEqual({ excerpts: 12, files: 7 });
  });

  it('reports an error event from the backend after the stream started', async () => {
    serve([frame('meta', META), frame('token', { t: 'partial' }), frame('error', { code: 'LLM_UNAVAILABLE', message: 'The AI model is unavailable.' })]);
    setAccessToken('t.t.t');
    const { events, handlers } = collect();
    const result = await streamChat({ repoId: 1, question: 'abc', ...handlers });
    expect(events.errors).toEqual([{ code: 'LLM_UNAVAILABLE', message: 'The AI model is unavailable.' }]);
    expect(events.done).toHaveLength(0);
    expect(result.terminal).toBe('error');
  });

  it('returns terminal null when the connection closes without done or error', async () => {
    serve([frame('meta', META), frame('token', { t: 'cut' })]);
    setAccessToken('t.t.t');
    const { handlers } = collect();
    await expect(streamChat({ repoId: 1, question: 'abc', ...handlers })).resolves.toEqual({ terminal: null });
  });

  it('throws the ProblemDetail of a request refused before streaming (rate limit)', async () => {
    server.use(
      http.post('/api/chat/stream', () => HttpResponse.json(problem(429, 'RATE_LIMITED', 'Too many questions.', { retryAfterSeconds: 20 }), { status: 429 })),
    );
    setAccessToken('t.t.t');
    await expect(streamChat({ repoId: 1, question: 'abc' })).rejects.toMatchObject({ status: 429, code: 'RATE_LIMITED', retryAfterSeconds: 20, message: 'Too many questions.' });
  });

  it('reports a 401 so the session ends', async () => {
    const listener = vi.fn();
    const off = onUnauthorized(listener);
    server.use(http.post('/api/chat/stream', () => HttpResponse.json(problem(401, 'INVALID_TOKEN', 'Bad token.'), { status: 401 })));
    setAccessToken('t.t.t');
    await expect(streamChat({ repoId: 1, question: 'abc' })).rejects.toMatchObject({ status: 401 });
    expect(listener).toHaveBeenCalledTimes(1);
    off();
  });

  it('refuses a 200 response that is not an event stream', async () => {
    server.use(http.post('/api/chat/stream', () => new HttpResponse('<html></html>', { headers: { 'Content-Type': 'text/html' } })));
    setAccessToken('t.t.t');
    await expect(streamChat({ repoId: 1, question: 'abc' })).rejects.toMatchObject({ code: 'UNEXPECTED_RESPONSE' });
  });

  it('aborts mid-stream: the promise rejects with AbortError and the server sees the disconnect', async () => {
    const cancelled = vi.fn();
    serve([frame('meta', META), frame('token', { t: 'first' })], { hold: true, onCancel: cancelled });
    setAccessToken('t.t.t');
    const controller = new AbortController();
    const { events, handlers } = collect();
    const pending = streamChat({ repoId: 1, question: 'abc', signal: controller.signal, ...handlers });
    await vi.waitFor(() => expect(events.tokens).toEqual(['first']));
    controller.abort();
    await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
    await vi.waitFor(() => expect(cancelled).toHaveBeenCalled());
    expect(events.done).toHaveLength(0);
  });

  it('never sends a request without a session', async () => {
    await expect(streamChat({ repoId: 1, question: 'abc' })).rejects.toMatchObject({ code: 'NO_SESSION' });
  });
});
