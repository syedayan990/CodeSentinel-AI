/*
 * Shell breakpoints (viewport based: they decide how much room the sidebar itself takes).
 * Keep in sync with styles/layout.css. Page content uses container queries on the main area instead,
 * so it reacts to the space actually left next to the sidebar.
 *
 *   > 960px      sidebar expanded or collapsed (your choice, remembered)
 *   641 - 960px  sidebar always the icon rail
 *   <= 640px     sidebar is an off-canvas drawer opened from the header
 */
export const RAIL_QUERY = '(min-width: 641px) and (max-width: 960px)';
export const DRAWER_QUERY = '(max-width: 640px)';
export const SIDEBAR_ID = 'app-sidebar';
