import '@testing-library/jest-dom/vitest';
import { afterAll, afterEach, beforeAll, beforeEach, expect, vi } from 'vitest';
import { cleanup } from '@testing-library/react';
import { server } from './server';
import { clearAccessToken } from '../services/session';

/*
 * Network safety: MSW answers every request. `onUnhandledRequest: 'error'` makes any request without a
 * handler fail instead of passing through, and the fetch guard below refuses anything that is not a
 * same-origin /api path, so tests can never reach a development backend, GitHub or OpenAI.
 */
export const fetchCalls = [];
export const guardViolations = [];

beforeAll(() => {
  server.listen({ onUnhandledRequest: 'error' });
  const mswFetch = globalThis.fetch;
  globalThis.fetch = (input, init) => {
    const url = typeof input === 'string' ? input : input?.url ?? String(input);
    const parsed = new URL(url, window.location.href);
    if (parsed.origin !== window.location.origin || !parsed.pathname.startsWith('/api/')) {
      guardViolations.push(parsed.href);
      return Promise.reject(new TypeError(`Test fetch guard: refused request to ${parsed.href}`));
    }
    fetchCalls.push({ url: parsed.pathname + parsed.search, method: (init?.method ?? 'GET').toUpperCase(), headers: init?.headers ?? {} });
    return mswFetch(input, init);
  };
});

beforeEach(() => {
  fetchCalls.length = 0;
  guardViolations.length = 0;
  window.location.hash = '';
  localStorage.clear();
  sessionStorage.clear();
  // Animations off (reduced motion) keeps route transitions instant in tests.
  localStorage.setItem('codesentinel.preferences', JSON.stringify({ motion: 'reduced' }));
});

afterEach(() => {
  cleanup();
  expect(guardViolations, 'requests outside same-origin /api').toEqual([]);
  server.resetHandlers();
  clearAccessToken();
  vi.useRealTimers();
});

afterAll(() => server.close());

// jsdom lacks these browser APIs used by the UI.
if (!window.matchMedia) {
  window.matchMedia = (query) => ({
    matches: query.includes('prefers-reduced-motion'),
    media: query,
    onchange: null,
    addEventListener() {},
    removeEventListener() {},
    addListener() {},
    removeListener() {},
    dispatchEvent: () => false,
  });
}
if (!globalThis.ResizeObserver) {
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
}
Element.prototype.scrollTo = Element.prototype.scrollTo || function scrollTo() {};
Element.prototype.scrollIntoView = Element.prototype.scrollIntoView || function scrollIntoView() {};
window.open = () => null;
