import { useEffect } from 'react';

/** Calls onDismiss on Escape or on a pointer press outside every given ref, while `active`. */
export function useDismiss(active, refs, onDismiss) {
  useEffect(() => {
    if (!active) return undefined;

    const onKey = (event) => {
      if (event.key === 'Escape') onDismiss();
    };
    const onPointer = (event) => {
      const inside = refs.some((ref) => ref.current && ref.current.contains(event.target));
      if (!inside) onDismiss();
    };

    document.addEventListener('keydown', onKey);
    document.addEventListener('pointerdown', onPointer);
    return () => {
      document.removeEventListener('keydown', onKey);
      document.removeEventListener('pointerdown', onPointer);
    };
    // refs are stable ref objects
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active, onDismiss]);
}
