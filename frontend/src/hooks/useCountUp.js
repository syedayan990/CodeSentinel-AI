import { useEffect, useRef, useState } from 'react';
import { useReducedMotion } from '../context/PreferencesContext';

/** Eases a number from its previous value to `target`. Shows the target directly when motion is reduced. */
export function useCountUp(target, duration = 700) {
  const reduced = useReducedMotion();
  const [animated, setAnimated] = useState(0);
  const fromRef = useRef(0);

  useEffect(() => {
    if (reduced) {
      fromRef.current = target;
      return undefined;
    }
    const from = fromRef.current;
    const start = performance.now();
    let frame;
    const tick = (now) => {
      const t = Math.min(1, (now - start) / duration);
      const eased = 1 - (1 - t) ** 3;
      setAnimated(from + (target - from) * eased);
      if (t < 1) frame = requestAnimationFrame(tick);
      else fromRef.current = target;
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [target, duration, reduced]);

  return reduced ? target : animated;
}
