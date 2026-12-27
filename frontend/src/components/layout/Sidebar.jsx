import { useLayoutEffect, useRef, useState } from 'react';
import { NavLink, useLocation } from 'react-router-dom';
import { PanelLeftClose, PanelLeftOpen, X } from 'lucide-react';
import { NAV_SECTIONS } from '../../layouts/navigation';
import { DRAWER_QUERY, RAIL_QUERY, SIDEBAR_ID } from '../../layouts/breakpoints';
import { useMediaQuery } from '../../hooks/useMediaQuery';
import { useWorkspace } from '../../context/WorkspaceContext';
import { useAuth } from '../../context/AuthContext';
import { Brand } from '../brand/Brand';
import { Tooltip } from '../ui/Tooltip';

/**
 * Global navigation.
 *  - Desktop: expanded or collapsed (icons only). The toggle is a labelled row at the bottom that stays
 *    visible in both states; collapsed icons show their names as tooltips on hover and keyboard focus.
 *  - 641-960px: always the icon rail (no toggle; there isn't room for the expanded sidebar).
 *  - <= 640px: an off-canvas drawer opened from the header, with its own close button. While closed it
 *    is inert, so its links can't be reached with Tab.
 */
export function Sidebar({ collapsed, onToggleCollapsed, drawerOpen, onCloseDrawer, onNavigate, closeButtonRef }) {
  const { pendingApprovals } = useWorkspace();
  const { mode } = useAuth();
  const { pathname } = useLocation();
  const isRail = useMediaQuery(RAIL_QUERY);
  const isDrawer = useMediaQuery(DRAWER_QUERY);
  const iconOnly = !isDrawer && (collapsed || isRail);
  const nav = useRef(null);
  const [rail, setRail] = useState(null);
  const counts = { pendingApprovals };

  // One indicator that glides to the active link instead of each link drawing its own.
  useLayoutEffect(() => {
    const active = nav.current?.querySelector('.nav-link.is-active');
    setRail(active ? active.offsetTop + (active.offsetHeight - 18) / 2 : null);
  }, [pathname, collapsed, isRail, isDrawer]);

  return (
    <aside
      id={SIDEBAR_ID}
      className={`sidebar${iconOnly ? ' is-icon-only' : ''}`}
      aria-label="Main navigation"
      inert={isDrawer && !drawerOpen ? true : undefined}
    >
      <div className="sidebar-top">
        <Brand />
        {isDrawer && (
          <button ref={closeButtonRef} type="button" className="sidebar-close" onClick={onCloseDrawer} aria-label="Close navigation">
            <X size={17} />
          </button>
        )}
      </div>

      <nav ref={nav} className="sidebar-nav">
        <span className="nav-indicator" style={{ transform: `translateY(${rail ?? 0}px)`, opacity: rail == null ? 0 : 1, top: 0 }} aria-hidden="true" />
        {NAV_SECTIONS.map((section) => (
          <div key={section.label} className="sidebar-group">
            <div className="sidebar-section" aria-hidden={iconOnly || undefined}>
              {section.label}
            </div>
            {section.items.map(({ to, label, icon: Icon, end, badge }) => {
              const count = badge ? counts[badge] : 0;
              const tip = count > 0 ? `${label} (${count} pending)` : label;
              return (
                <Tooltip key={to} label={tip} disabled={!iconOnly}>
                  <NavLink to={to} end={end} onClick={onNavigate} className={({ isActive }) => `nav-link${isActive ? ' is-active' : ''}`}>
                    <Icon size={18} strokeWidth={1.75} aria-hidden="true" />
                    <span className="nav-label">{label}</span>
                    {count > 0 && (
                      <span className="nav-count" aria-label={`${count} pending`}>
                        {count}
                      </span>
                    )}
                  </NavLink>
                </Tooltip>
              );
            })}
          </div>
        ))}
      </nav>

      <div className="sidebar-foot">
        {!isDrawer && !isRail && (
          <Tooltip label="Expand sidebar" disabled={!collapsed}>
            <button
              type="button"
              className="sidebar-toggle"
              onClick={onToggleCollapsed}
              aria-expanded={!collapsed}
              aria-controls={SIDEBAR_ID}
              aria-label={collapsed ? 'Expand sidebar' : 'Collapse sidebar'}
            >
              {collapsed ? <PanelLeftOpen size={18} aria-hidden="true" /> : <PanelLeftClose size={18} aria-hidden="true" />}
              <span className="nav-label">Collapse</span>
            </button>
          </Tooltip>
        )}
        <div className="sidebar-foot-text">{mode === 'demo' ? 'Demo workspace' : 'Signed in with GitHub'}</div>
      </div>
    </aside>
  );
}
