/**
 * Phase I: brings `el` into view inside its nearest scrolling container only (for example the evidence panel's list).
 * Unlike scrollIntoView, it never scrolls the page or the conversation, so selecting a source at the end of an answer
 * cannot make the page jump.
 */
export function scrollIntoContainer(el) {
  if (!el || typeof window === 'undefined') return;
  for (let p = el.parentElement; p && p !== document.body && p !== document.documentElement; p = p.parentElement) {
    const { overflowY } = window.getComputedStyle(p);
    if (/(auto|scroll)/.test(overflowY) && p.scrollHeight > p.clientHeight) {
      const box = el.getBoundingClientRect();
      const view = p.getBoundingClientRect();
      if (box.top < view.top) p.scrollTop -= view.top - box.top + 8;
      else if (box.bottom > view.bottom) p.scrollTop += box.bottom - view.bottom + 8;
      return;
    }
  }
}
