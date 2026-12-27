import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { X } from 'lucide-react';
import { Button } from './Button';

const EXIT_MS = 160;

/**
 * Accessible dialog: focus moves in on open and returns to the trigger on close, Tab stays inside,
 * Escape and the scrim close it. Plays an exit animation before unmounting.
 */
export function Modal({ open, onClose, title, description, children, footer, width = 520, initialFocusRef }) {
  const [mounted, setMounted] = useState(open);
  const [closing, setClosing] = useState(false);
  const panel = useRef(null);
  const returnFocus = useRef(null);
  const titleId = useId();
  const descId = useId();

  if (open && !mounted) {
    setMounted(true);
    setClosing(false);
  }
  if (!open && mounted && !closing) {
    setClosing(true);
  }

  useEffect(() => {
    if (!closing) return undefined;
    const id = setTimeout(() => {
      setMounted(false);
      setClosing(false);
      returnFocus.current?.focus?.();
    }, EXIT_MS);
    return () => clearTimeout(id);
  }, [closing]);

  useEffect(() => {
    if (!open) return undefined;
    returnFocus.current = document.activeElement;
    const target = initialFocusRef?.current ?? panel.current?.querySelector('input, textarea, select, button:not([data-close])') ?? panel.current;
    target?.focus();
    const previousOverflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    return () => {
      document.body.style.overflow = previousOverflow;
    };
  }, [open, initialFocusRef]);

  const onKeyDown = useCallback(
    (event) => {
      if (event.key === 'Escape') {
        event.stopPropagation();
        onClose();
        return;
      }
      if (event.key !== 'Tab' || !panel.current) return;
      const focusable = panel.current.querySelectorAll('a[href], button:not(:disabled), input:not(:disabled), textarea, select, [tabindex]:not([tabindex="-1"])');
      if (!focusable.length) return;
      const first = focusable[0];
      const last = focusable[focusable.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    },
    [onClose],
  );

  if (!mounted) return null;

  return createPortal(
    <div className={`modal-root${closing ? ' is-closing' : ''}`} onKeyDown={onKeyDown}>
      <div className="modal-scrim" onClick={onClose} aria-hidden="true" />
      <div
        ref={panel}
        className="modal"
        style={{ width: `min(${width}px, 100%)` }}
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={description ? descId : undefined}
        tabIndex={-1}
      >
        <div className="modal-head">
          <div>
            <h2 id={titleId} className="modal-title">
              {title}
            </h2>
            {description && (
              <p id={descId} className="modal-desc">
                {description}
              </p>
            )}
          </div>
          <Button variant="ghost" size="sm" icon onClick={onClose} aria-label="Close dialog" data-close>
            <X size={16} />
          </Button>
        </div>
        <div className="modal-body">{children}</div>
        {footer && <div className="modal-foot">{footer}</div>}
      </div>
    </div>,
    document.body,
  );
}
