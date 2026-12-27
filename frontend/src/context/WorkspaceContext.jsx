import { useAuth } from './AuthContext';
import { DemoWorkspaceProvider } from './DemoWorkspace';
import { LiveWorkspaceProvider } from './LiveWorkspace';

export { useWorkspace } from './workspaceStore';

/*
 * Chooses the workspace implementation from the auth mode:
 *  - 'session'  -> LiveWorkspaceProvider (CodeSentinel API only)
 *  - otherwise  -> DemoWorkspaceProvider (sample data, never calls the backend)
 * Keyed on the session, so switching modes or signing in again starts from a clean state and
 * demo values can never appear in an authenticated session (or the other way round).
 */
export function WorkspaceProvider({ children }) {
  const { mode, sessionKey } = useAuth();
  if (mode === 'session') return <LiveWorkspaceProvider key={`live-${sessionKey}`}>{children}</LiveWorkspaceProvider>;
  return <DemoWorkspaceProvider key={`demo-${sessionKey}`}>{children}</DemoWorkspaceProvider>;
}
