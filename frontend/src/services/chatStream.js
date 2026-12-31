import { ApiError, networkError, noSessionError, readApiError } from './apiClient';
import { getAccessToken } from './session';
import { sendWithSession } from './authSession';

/*
 * POST /api/chat/stream is Server-Sent Events over a POST request, so EventSource (GET only, no
 * headers) cannot be used. This adapter reads the response body with fetch and parses the frames
 * the backend writes (rag/api/ChatStreamController, rag/RagStreamEvent):
 *
 *   event: status data: {stage, detail: {excerpts, files} | null, elapsedMs}   (understanding, rewriting,
 *                 searching, reading, thinking (repeated as a heartbeat), writing; counts only)
 *   event: meta   data: {requestId, excerptsSent, vectorHits, keywordHits, bestDistance}
 *   event: token  data: {t}
 *   event: done   data: {found, grounded, citations[], usage, model, latencyMs, answer, answeredBy, truncated}
 *   event: error  data: {code, message}
 *   : heartbeat   (comment, ignored)
 *
 * Errors before the stream starts (validation, injection, 404, 409, 429 rate limit) are ordinary
 * ProblemDetail responses and are thrown as ApiError. Errors after it started arrive as an `error`
 * event: that includes the daily budget, embedding and provider failures, with the same
 * code and message the HTTP error had. Aborting `signal` closes the connection, and the backend cancels the model call.
 *
 * Resolves with {terminal: 'done' | 'error' | null}; null means the stream ended without either,
 * which the caller must treat as an interrupted answer.
 */
export async function streamChat({
  repoId, question, history, imageText, signal, onStatus, onMeta, onToken, onDone, onError,
}) {
  if (!getAccessToken()) throw noSessionError();

  // An expired access token gets one silent refresh and the request is sent once more (a 401 is answered
  // before the stream starts, so nothing was streamed yet)
  let response;
  try {
    response = await sendWithSession((token) =>
      fetch('/api/chat/stream', {
        method: 'POST',
        signal,
        headers: {
          Accept: 'text/event-stream',
          'Content-Type': 'application/json',
          Authorization: `Bearer ${token}`,
        },
        // history (earlier turns of a follow-up) and imageText (read from an attached image) only when present
        body: JSON.stringify({
          repoId,
          question,
          ...(Array.isArray(history) && history.length ? { history } : {}),
          ...(imageText ? { imageText } : {}),
        }),
      }),
    );
  } catch (error) {
    if (error?.name === 'AbortError') throw error;
    throw networkError();
  }

  if (!response.ok) {
    throw await readApiError(response, 'The answer could not be started.');
  }

  const type = response.headers.get('Content-Type') || '';
  if (!type.includes('text/event-stream') || !response.body) {
    throw new ApiError({
      status: response.status,
      code: 'UNEXPECTED_RESPONSE',
      message: 'CodeSentinel did not answer with an event stream. Check that /api is forwarded to the application port.',
    });
  }

  let terminal = null;

  const dispatch = (frame) => {
    let event = 'message';
    const data = [];
    for (const line of frame.split('\n')) {
      if (!line || line.startsWith(':')) continue;
      const colon = line.indexOf(':');
      const field = colon === -1 ? line : line.slice(0, colon);
      const value = colon === -1 ? '' : line.slice(colon + 1).replace(/^ /, '');
      if (field === 'event') event = value;
      else if (field === 'data') data.push(value);
    }
    if (!data.length) return;
    let payload;
    try {
      payload = JSON.parse(data.join('\n'));
    } catch {
      throw new ApiError({ status: response.status, code: 'MALFORMED_STREAM', message: 'The answer stream contained an unreadable event.' });
    }
    if (event === 'status') onStatus?.(payload);
    else if (event === 'meta') onMeta?.(payload);
    else if (event === 'token') {
      if (typeof payload?.t === 'string') onToken?.(payload.t);
    } else if (event === 'done') {
      terminal = 'done';
      onDone?.(payload);
    } else if (event === 'error') {
      terminal = 'error';
      onError?.(payload);
    }
  };

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  const drain = () => {
    // CRLF and lone CR are normalised first, so a "\r\n\r\n" boundary split across chunks still works.
    buffer = buffer.replace(/\r\n?/g, '\n');
    let boundary;
    while ((boundary = buffer.indexOf('\n\n')) !== -1) {
      const frame = buffer.slice(0, boundary);
      buffer = buffer.slice(boundary + 2);
      dispatch(frame);
    }
  };

  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      // A trailing "\r" may be the first half of "\r\n": keep it until the next chunk arrives.
      buffer += decoder.decode(value, { stream: true });
      if (buffer.endsWith('\r')) {
        buffer = buffer.slice(0, -1);
        drain();
        buffer += '\r';
      } else {
        drain();
      }
      if (terminal) break;
    }
    buffer += decoder.decode();
    if (!terminal) {
      drain();
      if (buffer.trim()) dispatch(buffer.replace(/\r\n?/g, '\n'));
    }
  } finally {
    if (terminal) reader.cancel().catch(() => {});
  }
  return { terminal };
}
