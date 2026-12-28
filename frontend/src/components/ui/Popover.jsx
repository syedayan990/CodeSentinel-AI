import { useCallback, useId, useRef, useState } from 'react';
import { useDismiss } from '../../hooks/useDismiss';

/**
 * Trigger + floating panel. `renderTrigger` receives the props to spread on the trigger button;
 * `children` may be a function of `close`. Arrow keys move between [role=menuitem] entries.
 */
export function Popover({ renderTrigger, children, align = 'end', width, className = 'menu', role = 'menu', label }) {
  const [open, setOpen] = useState(false);
  const root = useRef(null);
  const panel = useRef(null);
  const id = useId();

  // Phase M: closing from inside the panel (Escape, or a chosen item) puts focus back on the trigger
  const close = useCallback(() => {
    const panelEl = document.getElementById(id);
    const focusInside = Boolean(panelEl?.contains(document.activeElement));
    const trigger = panelEl?.parentElement?.querySelector('[aria-haspopup]');
    setOpen(false);
    if (focusInside) trigger?.focus();
  }, [id]);
  useDismiss(open, [root], close);

  const onPanelKeyDown = (event) => {
    if (!['ArrowDown', 'ArrowUp'].includes(event.key)) return;
    const items = [...(panel.current?.querySelectorAll('[role="menuitem"]') ?? [])];
    if (!items.length) return;
    event.preventDefault();
    const index = items.indexOf(document.activeElement);
    const next = event.key === 'ArrowDown' ? (index + 1) % items.length : (index - 1 + items.length) % items.length;
    items[next].focus();
  };

  const triggerProps = {
    'aria-haspopup': role === 'menu' ? 'menu' : 'dialog',
    'aria-expanded': open,
    'aria-controls': open ? id : undefined,
    onClick: () => setOpen((v) => !v),
  };

  return (
    <div ref={root} className="relative">
      {renderTrigger(triggerProps, open)}
      {open && (
        <div
          ref={panel}
          id={id}
          role={role}
          aria-label={label}
          className={className}
          onKeyDown={onPanelKeyDown}
          style={{
            top: 'calc(100% + 8px)',
            [align === 'end' ? 'right' : 'left']: 0,
            transformOrigin: align === 'end' ? 'top right' : 'top left',
            ...(width ? { width } : {}),
          }}
        >
          {typeof children === 'function' ? children(close) : children}
        </div>
      )}
    </div>
  );
}
