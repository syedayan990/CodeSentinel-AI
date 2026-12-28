import { useEffect, useRef } from 'react';

/** True while the user is typing in a field, where a bare key such as "/" must stay a character. */
export const isTypingTarget = (el) => Boolean(el && (el.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(el.tagName)));

/** "/" with no modifier, outside text fields. */
export const slashKey = (e) => e.key === '/' && !e.ctrlKey && !e.metaKey && !e.altKey && !isTypingTarget(e.target);

/** Ctrl+K (Windows, Linux) or Cmd+K (macOS); works from inside text fields too. */
export const modKKey = (e) => (e.ctrlKey || e.metaKey) && !e.altKey && !e.shiftKey && typeof e.key === 'string' && e.key.toLowerCase() === 'k';

/**
 * Calls `handler(event)` for every keydown on the document that `match(event)` accepts, while `enabled`.
 * `match` should be a stable function (the module-level matchers above); the handler may change freely.
 */
export function useHotkey(match, handler, { enabled = true } = {}) {
  const latest = useRef(handler);
  useEffect(() => {
    latest.current = handler;
  });

  useEffect(() => {
    if (!enabled) return undefined;
    const onKey = (event) => {
      if (event.defaultPrevented || event.isComposing || !match(event)) return;
      latest.current(event);
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [match, enabled]);
}
