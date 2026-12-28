import { cloneElement, useCallback, useEffect, useId, useRef, useState } from 'react';
import { createPortal } from 'react-dom';

const SHOW_DELAY_MS = 120;
const HOVER_CARD_DELAY_MS = 300;
const GAP = 10;
const CARD_MAX_W = 320;

/**
 * Small text tooltip for an icon-only control. It opens on pointer hover AND on keyboard focus, closes on
 * blur, pointer leave and Escape, and is rendered into <body> with fixed positioning, so a parent with
 * overflow: hidden (the collapsed sidebar) can never clip it. The child gets aria-describedby while it is
 * open; give the child its own accessible name too (a tooltip is a hint, not the only label).
 *
 * `disabled` renders the child untouched (for example the expanded sidebar, where the label is visible).
 */
export function Tooltip({ label, side = 'right', disabled = false, delay = SHOW_DELAY_MS, className, children }) {
  const id = useId();
  const anchor = useRef(null);
  const timer = useRef(null);
  const [pos, setPos] = useState(null);

  const hide = useCallback(() => {
    clearTimeout(timer.current);
    setPos(null);
  }, []);

  const place = useCallback(() => {
    const el = anchor.current;
    if (!el) return;
    const r = el.getBoundingClientRect();
    setPos(
      side === 'bottom'
        ? { top: r.bottom + GAP, left: r.left + r.width / 2, side }
        : side === 'top'
        ? { top: r.top - GAP, left: r.left + r.width / 2, side }
        : side === 'bottom-start'
        ? { top: r.bottom + 6, left: Math.max(8, Math.min(r.left, window.innerWidth - CARD_MAX_W - 8)), side }
        : { top: r.top + r.height / 2, left: r.right + GAP, side },
    );
  }, [side]);

  const show = useCallback(
    (immediate) => {
      clearTimeout(timer.current);
      if (immediate) place();
      else timer.current = setTimeout(place, delay);
    },
    [place, delay],
  );

  useEffect(() => {
    if (!pos) return undefined;
    const onKey = (e) => e.key === 'Escape' && hide();
    document.addEventListener('keydown', onKey);
    window.addEventListener('scroll', hide, true);
    window.addEventListener('resize', hide);
    return () => {
      document.removeEventListener('keydown', onKey);
      window.removeEventListener('scroll', hide, true);
      window.removeEventListener('resize', hide);
    };
  }, [pos, hide]);

  useEffect(() => () => clearTimeout(timer.current), []);

  if (disabled || !label) return children;

  const own = children.props;
  return (
    <>
      {cloneElement(children, {
        ref: anchor,
        'aria-describedby': pos ? id : own['aria-describedby'],
        onPointerEnter: (e) => {
          own.onPointerEnter?.(e);
          if (e.pointerType !== 'touch') show(false);
        },
        onPointerLeave: (e) => {
          own.onPointerLeave?.(e);
          hide();
        },
        onFocus: (e) => {
          own.onFocus?.(e);
          show(true);
        },
        onBlur: (e) => {
          own.onBlur?.(e);
          hide();
        },
        onClick: (e) => {
          own.onClick?.(e);
          hide();
        },
      })}
      {pos &&
        createPortal(
          <div id={id} role="tooltip" className={`tooltip tooltip--${pos.side}${className ? ` ${className}` : ''}`} style={{ top: pos.top, left: pos.left }}>
            {label}
          </div>,
          document.body,
        )}
    </>
  );
}

/**
 * A richer hint (several lines) shown after a short pause on hover, or at once on keyboard focus; Escape closes it.
 * Its content is read-only: anything you can do from it must also be a real control (see CommitSha).
 */
export function HoverCard({ content, children, disabled = false }) {
  return (
    <Tooltip label={content} side="bottom-start" delay={HOVER_CARD_DELAY_MS} className="hovercard" disabled={disabled}>
      {children}
    </Tooltip>
  );
}
