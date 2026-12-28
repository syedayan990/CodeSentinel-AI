import { useEffect, useRef, useState } from 'react';
import { Navigate, Route, Routes, useLocation } from 'react-router-dom';
import { Sidebar } from '../components/layout/Sidebar';
import { Header } from '../components/layout/Header';
import { useAuth } from '../context/AuthContext';
import { useReducedMotion } from '../context/PreferencesContext';
import { useMediaQuery } from '../hooks/useMediaQuery';
import { DRAWER_QUERY, SIDEBAR_ID } from './breakpoints';
import OverviewPage from '../pages/OverviewPage';
import RepositoriesPage from '../pages/RepositoriesPage';
import ChatPage from '../pages/ChatPage';
import ReviewPage from '../pages/ReviewPage';
import ApprovalsPage from '../pages/ApprovalsPage';
import ObservabilityPage from '../pages/ObservabilityPage';
import SettingsPage from '../pages/SettingsPage';
import NotFoundPage from '../pages/NotFoundPage';

const EXIT_MS = 0; // Phase M: no route transition; the view swaps at once

const FOCUSABLE = 'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

/** Keyboard-reachable elements inside `root`, in DOM (tab) order. */
function focusableIn(root) {
  return [...root.querySelectorAll(FOCUSABLE)].filter((el) => !el.closest('[inert]') && el.getAttribute('aria-hidden') !== 'true');
}
export const COLLAPSE_KEY = 'codesentinel.sidebar.collapsed';

/** First visit: expanded. Afterwards whatever was chosen last (storage can be unavailable: then expanded). */
function readCollapsed() {
  try {
    return localStorage.getItem(COLLAPSE_KEY) === '1';
  } catch {
    return false;
  }
}

/*
 * Route transitions: the outgoing view sinks out (150ms), then the incoming view rises in (240ms).
 * The previous location is kept rendered until its exit finishes, so there is never a blank frame.
 * App state lives in providers above this component, so nothing resets when the view swaps.
 */
function AnimatedRoutes({ scrollRef }) {
  const location = useLocation();
  const reduced = useReducedMotion();
  const [shown, setShown] = useState(location);
  const [leaving, setLeaving] = useState(false);

  if (location.pathname !== shown.pathname && !leaving) setLeaving(true);

  useEffect(() => {
    if (!leaving) return undefined;
    const id = setTimeout(
      () => {
        setShown(location);
        setLeaving(false);
        scrollRef.current?.scrollTo({ top: 0 });
      },
      reduced ? 0 : EXIT_MS,
    );
    return () => clearTimeout(id);
  }, [leaving, location, reduced, scrollRef]);

  return (
    <div key={shown.pathname} className={`route-view${leaving ? ' is-leaving' : ''}`}>
      <Routes location={shown}>
        <Route index element={<OverviewPage />} />
        <Route path="repositories" element={<RepositoriesPage />} />
        <Route path="chat" element={<ChatPage />} />
        <Route path="review" element={<ReviewPage />} />
        <Route path="approvals" element={<ApprovalsPage />} />
        <Route path="observability" element={<ObservabilityPage />} />
        <Route path="settings" element={<SettingsPage />} />
        <Route path="*" element={<NotFoundPage />} />
      </Routes>
    </div>
  );
}

export default function AppLayout() {
  const { mode } = useAuth();
  const { pathname } = useLocation();
  const isDrawer = useMediaQuery(DRAWER_QUERY);
  const [collapsed, setCollapsed] = useState(readCollapsed);
  const [mobileOpen, setMobileOpen] = useState(false);
  const [lastPath, setLastPath] = useState(pathname);
  const scrollRef = useRef(null);
  const menuButtonRef = useRef(null);
  const closeButtonRef = useRef(null);
  const drawerWasOpen = useRef(false);

  // Close the mobile drawer whenever the route changes.
  if (pathname !== lastPath) {
    setLastPath(pathname);
    if (mobileOpen) setMobileOpen(false);
  }

  // Leaving phone width with the drawer open must not leave it "open" for the next time.
  if (!isDrawer && mobileOpen) setMobileOpen(false);

  useEffect(() => {
    try {
      localStorage.setItem(COLLAPSE_KEY, collapsed ? '1' : '0');
    } catch {
      // private mode or storage disabled: the choice just isn't remembered
    }
  }, [collapsed]);

  /*
   * Open drawer = modal navigation: focus moves into it, Tab / Shift+Tab wrap inside it, focus that
   * escapes some other way is pulled back, and Escape closes it. The rest of the shell is inert
   * meanwhile (see the JSX). Everything is removed again on close, on leaving phone width (which
   * closes the drawer) and on unmount. On close, focus returns to the menu button.
   */
  useEffect(() => {
    if (mobileOpen) {
      drawerWasOpen.current = true;
      const drawer = document.getElementById(SIDEBAR_ID);
      closeButtonRef.current?.focus();

      const onKey = (e) => {
        if (e.key === 'Escape') {
          e.preventDefault();
          setMobileOpen(false);
          return;
        }
        if (e.key !== 'Tab' || !drawer) return;
        const items = focusableIn(drawer);
        if (items.length === 0) {
          e.preventDefault();
          return;
        }
        const first = items[0];
        const last = items[items.length - 1];
        const active = document.activeElement;
        const inside = drawer.contains(active);
        if (e.shiftKey && (active === first || !inside)) {
          e.preventDefault();
          last.focus();
        } else if (!e.shiftKey && (active === last || !inside)) {
          e.preventDefault();
          first.focus();
        }
      };
      const onFocusIn = (e) => {
        if (drawer && !drawer.contains(e.target)) focusableIn(drawer)[0]?.focus();
      };

      document.addEventListener('keydown', onKey);
      document.addEventListener('focusin', onFocusIn);
      return () => {
        document.removeEventListener('keydown', onKey);
        document.removeEventListener('focusin', onFocusIn);
      };
    }
    if (drawerWasOpen.current) {
      drawerWasOpen.current = false;
      // back to the menu button (not when the drawer closed because the window grew: that button is gone)
      if (isDrawer) menuButtonRef.current?.focus();
    }
    return undefined;
  }, [mobileOpen, isDrawer]);

  if (mode === 'signed-out') return <Navigate to="/login" replace />;
  // Phase K: one refresh call restores the session after a reload; nothing of the workspace is shown meanwhile
  if (mode === 'restoring') {
    return (
      <div className="welcome" role="status" aria-live="polite">
        <div className="welcome-side">
          <div className="welcome-copy text-ink-2">Restoring your session…</div>
        </div>
      </div>
    );
  }

  return (
    <div className={`shell${collapsed ? ' is-collapsed' : ''}${mobileOpen ? ' is-mobile-open' : ''}`}>
      <Sidebar
        collapsed={collapsed}
        onToggleCollapsed={() => setCollapsed((c) => !c)}
        drawerOpen={mobileOpen}
        onCloseDrawer={() => setMobileOpen(false)}
        onNavigate={() => setMobileOpen(false)}
        closeButtonRef={closeButtonRef}
      />
      <div className="mobile-backdrop" onClick={() => setMobileOpen(false)} aria-hidden="true" />
      <div className="shell-main" inert={mobileOpen ? true : undefined}>
        <Header onOpenMobileNav={() => setMobileOpen(true)} mobileNavOpen={mobileOpen} menuButtonRef={menuButtonRef} />
        <main ref={scrollRef} className="shell-content" id="main">
          <AnimatedRoutes scrollRef={scrollRef} />
        </main>
      </div>
    </div>
  );
}
