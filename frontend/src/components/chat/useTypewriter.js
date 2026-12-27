import { useEffect, useRef, useState } from 'react';
import { cancelFrame, nextFrame } from '../../lib/frame';

/** Normal reveal speed while the buffer is small (characters per second). */
export const BASE_CPS = 45;
/** Never further behind the received text than this (seconds): the rate grows with the backlog. */
export const MAX_LAG_S = 0.3;

/** Where to stop a reveal step: the end of the word it lands in, when that is close. */
function wordEnd(text, at) {
  if (at >= text.length) return text.length;
  for (let i = at; i < Math.min(text.length, at + 12); i++) {
    if (/\s/.test(text[i])) return i;
  }
  // the last word of what has arrived is whole when it ends the buffer close by
  return text.length - at < 12 ? text.length : at;
}

function safeEnd(text, at) {
  const code = text.charCodeAt(at - 1);
  return code >= 0xd800 && code <= 0xdbff ? at + 1 : at; // never split a surrogate pair
}

/**
 * Phase I: reveals `target` smoothly while `active` (a steady rate that speeds up with the backlog, whole words where
 * possible, never more than MAX_LAG_S behind). The full text is returned in the same render when not active, with
 * `reduced` motion, or when the target no longer continues what is shown (a correction at the end of the stream is
 * swapped in place).
 */
export function useTypewriter(target, active, reduced) {
  const text = target ?? '';
  const animate = active && !reduced;
  const [revealed, setRevealed] = useState(animate ? '' : text);
  const loop = useRef({ frame: null, shown: 0, target: '', last: 0, rate: 0 });

  const continues = text.startsWith(revealed);
  const output = !animate || !continues ? text : revealed;

  useEffect(() => {
    const st = loop.current;
    st.target = text;
    if (!animate || !text.startsWith(text.slice(0, st.shown))) {
      cancelFrame(st.frame);
      st.frame = null;
      st.shown = text.length;
      st.rate = 0;
      return undefined;
    }
    if (st.shown > text.length || !text.startsWith(st.target.slice(0, st.shown))) st.shown = 0;
    if (st.shown >= text.length || st.frame) return undefined;
    st.last = 0;
    const step = (now) => {
      const s = loop.current;
      const t = typeof now === 'number' ? now : performance.now();
      const dt = s.last ? Math.min(0.1, (t - s.last) / 1000) : 1 / 60;
      s.last = t;
      const backlog = s.target.length - s.shown;
      // the catch-up rate holds until the backlog is cleared, so a burst is fully shown within MAX_LAG_S
      s.rate = Math.max(s.rate, BASE_CPS, backlog / MAX_LAG_S);
      let next = Math.min(s.target.length, s.shown + Math.max(1, Math.round(s.rate * dt)));
      next = safeEnd(s.target, wordEnd(s.target, next));
      s.shown = Math.min(s.target.length, next);
      setRevealed(s.target.slice(0, s.shown));
      if (s.shown >= s.target.length) s.rate = 0;
      s.frame = s.shown < s.target.length ? nextFrame(step) : null;
    };
    st.frame = nextFrame(step);
    return undefined;
  }, [text, animate]);

  useEffect(() => () => cancelFrame(loop.current.frame), []);

  return output;
}
