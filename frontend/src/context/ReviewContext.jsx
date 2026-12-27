import { useAuth } from './AuthContext';
import { DemoReviewProvider } from './DemoReview';
import { LiveReviewProvider } from './LiveReview';

export { useReview } from './reviewStore';

/** Simulated review in demo mode, POST/GET /api/agent/runs in an authenticated session. */
export function ReviewProvider({ children }) {
  const { mode, sessionKey } = useAuth();
  if (mode === 'session') return <LiveReviewProvider key={`live-${sessionKey}`}>{children}</LiveReviewProvider>;
  return <DemoReviewProvider key={`demo-${sessionKey}`}>{children}</DemoReviewProvider>;
}
