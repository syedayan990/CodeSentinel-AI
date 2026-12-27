import { createContext, useCallback, useContext, useMemo, useRef, useState } from 'react';
import { CircleAlert, CircleCheck, Info, TriangleAlert, X } from 'lucide-react';

const ToastContext = createContext(null);

const ICONS = {
  info: <Info size={16} className="toast-icon" style={{ color: 'var(--blue-300)' }} />,
  success: <CircleCheck size={16} className="toast-icon" style={{ color: 'var(--ok)' }} />,
  warn: <TriangleAlert size={16} className="toast-icon" style={{ color: 'var(--warn)' }} />,
  error: <CircleAlert size={16} className="toast-icon" style={{ color: 'var(--danger)' }} />,
};

const LIFETIME_MS = 4800;
const EXIT_MS = 180;

export function ToastProvider({ children }) {
  const [toasts, setToasts] = useState([]);
  const seq = useRef(0);

  const dismiss = useCallback((id) => {
    setToasts((list) => list.map((t) => (t.id === id ? { ...t, leaving: true } : t)));
    setTimeout(() => setToasts((list) => list.filter((t) => t.id !== id)), EXIT_MS);
  }, []);

  const notify = useCallback(
    ({ tone = 'info', title, body }) => {
      const id = ++seq.current;
      setToasts((list) => [...list.slice(-3), { id, tone, title, body }]);
      setTimeout(() => dismiss(id), LIFETIME_MS);
      return id;
    },
    [dismiss],
  );

  const value = useMemo(() => ({ notify, dismiss }), [notify, dismiss]);

  return (
    <ToastContext.Provider value={value}>
      {children}
      <div className="toasts" role="region" aria-label="Notifications" aria-live="polite">
        {toasts.map((t) => (
          <div key={t.id} className={`toast${t.leaving ? ' is-leaving' : ''}`} role="status">
            {ICONS[t.tone]}
            <div className="min-w-0 flex-1">
              <div className="toast-title">{t.title}</div>
              {t.body && <div className="toast-body">{t.body}</div>}
            </div>
            <button type="button" className="btn btn--ghost btn--icon btn--sm -mr-1 -mt-1" onClick={() => dismiss(t.id)} aria-label="Dismiss">
              <X size={14} />
            </button>
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  );
}

export function useToast() {
  return useContext(ToastContext);
}
