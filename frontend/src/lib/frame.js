/** requestAnimationFrame where available (browsers), else a ~60 fps timer (tests without a visual window). */
export function nextFrame(callback) {
  if (typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
    return { raf: window.requestAnimationFrame(callback) };
  }
  return { timer: setTimeout(() => callback(Date.now()), 16) };
}

export function cancelFrame(handle) {
  if (!handle) return;
  if (handle.raf != null && typeof window !== 'undefined' && typeof window.cancelAnimationFrame === 'function') {
    window.cancelAnimationFrame(handle.raf);
  }
  if (handle.timer != null) clearTimeout(handle.timer);
}
