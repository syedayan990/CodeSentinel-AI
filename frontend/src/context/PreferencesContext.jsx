import { createContext, useCallback, useContext, useEffect, useMemo, useState } from 'react';
import { usePrefersReducedMotion } from '../hooks/useMediaQuery';

// Display preferences only. They are not sensitive, so they are kept in localStorage.
const STORAGE_KEY = 'codesentinel.preferences';

const DEFAULTS = {
  motion: 'system', // 'system' | 'reduced' | 'full'
  density: 'comfortable', // 'comfortable' | 'compact'
  codeLineNumbers: true,
  citationExcerpts: true,
  citationNumbers: false, // Numbered pills in answers instead of one quiet source chip per paragraph
  voiceLang: 'en-IN', // 'en-IN' | 'hi-IN'
};

function load() {
  try {
    return { ...DEFAULTS, ...JSON.parse(localStorage.getItem(STORAGE_KEY) || '{}') };
  } catch {
    return DEFAULTS;
  }
}

const PreferencesContext = createContext(null);

export function PreferencesProvider({ children }) {
  const [prefs, setPrefs] = useState(load);
  const systemReduced = usePrefersReducedMotion();
  const reducedMotion = prefs.motion === 'reduced' || (prefs.motion === 'system' && systemReduced);

  useEffect(() => {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(prefs));
  }, [prefs]);

  useEffect(() => {
    const root = document.documentElement;
    root.classList.toggle('reduce-motion', reducedMotion);
    root.dataset.density = prefs.density;
  }, [reducedMotion, prefs.density]);

  const update = useCallback((patch) => setPrefs((current) => ({ ...current, ...patch })), []);
  const reset = useCallback(() => setPrefs(DEFAULTS), []);

  const value = useMemo(() => ({ prefs, update, reset, reducedMotion }), [prefs, update, reset, reducedMotion]);
  return <PreferencesContext.Provider value={value}>{children}</PreferencesContext.Provider>;
}

export function usePreferences() {
  return useContext(PreferencesContext);
}

export function useReducedMotion() {
  return useContext(PreferencesContext)?.reducedMotion ?? false;
}
