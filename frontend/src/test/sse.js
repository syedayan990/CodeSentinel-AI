import { HttpResponse } from 'msw';

const encoder = new TextEncoder();

/**
 * An SSE response that delivers the given pieces as separate body chunks (strings or raw bytes).
 * With `hold: true` the stream stays open after the last piece, like a server still generating.
 * `onCancel` is called when the client disconnects.
 */
export function sseResponse(pieces, { hold = false, onCancel, status = 200 } = {}) {
  const stream = new ReadableStream({
    async start(controller) {
      for (const piece of pieces) {
        controller.enqueue(typeof piece === 'string' ? encoder.encode(piece) : piece);
        await Promise.resolve(); // yield, so every piece is read as its own chunk
      }
      if (!hold) controller.close();
    },
    cancel() {
      onCancel?.();
    },
  });
  return new HttpResponse(stream, { status, headers: { 'Content-Type': 'text/event-stream' } });
}

/** One SSE frame as Spring's SseEmitter writes it. */
export function frame(event, data, eol = '\n') {
  return `event:${event}${eol}data:${JSON.stringify(data)}${eol}${eol}`;
}

export function splitEvery(text, size) {
  const parts = [];
  for (let i = 0; i < text.length; i += size) parts.push(text.slice(i, i + size));
  return parts;
}

/**
 * Phase I: an SSE response the test feeds frame by frame (push), to observe what the page shows between events.
 * close() ends the stream.
 */
export function controlledSse() {
  let ctrl;
  const stream = new ReadableStream({
    start(controller) {
      ctrl = controller;
    },
  });
  return {
    response: () => new HttpResponse(stream, { status: 200, headers: { 'Content-Type': 'text/event-stream' } }),
    push: (text) => ctrl.enqueue(encoder.encode(text)),
    close: () => ctrl.close(),
  };
}
