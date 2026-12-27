import { useEffect, useRef } from 'react';
import { useNavigate } from 'react-router-dom';
import { Loader2 } from 'lucide-react';
import { useAuth } from '../context/AuthContext';
import { Brand } from '../components/brand/Brand';

/**
 * #/auth/callback: where the backend sends the browser after GitHub sign-in. It redeems the single-use,
 * HttpOnly hand-off cookie for a session (POST /api/auth/exchange) and opens the dashboard. Nothing in
 * this URL is secret. On failure you are sent back to sign-in with the reason.
 */
export default function AuthCallbackPage() {
  const { completeGitHubSignIn, signOut } = useAuth();
  const navigate = useNavigate();
  const started = useRef(false);

  useEffect(() => {
    // The hand-off can be redeemed once only; React's development double-invoke must not spend it twice.
    if (started.current) return;
    started.current = true;
    (async () => {
      const result = await completeGitHubSignIn();
      if (result.ok) {
        navigate('/', { replace: true });
        return;
      }
      if (result.aborted) return;
      signOut();
      navigate('/login', {
        replace: true,
        state: { signInError: result.message ?? result.error?.message ?? 'GitHub sign-in could not be completed.' },
      });
    })();
  }, [completeGitHubSignIn, signOut, navigate]);

  return (
    <div className="welcome">
      <div className="welcome-side">
        <Brand large to="/login" />
        <div className="welcome-copy enter-rise" role="status" aria-live="polite">
          <div className="flex items-center gap-3 text-ink-2">
            <Loader2 size={18} className="spinner text-accent" aria-hidden="true" />
            Finishing GitHub sign-in…
          </div>
        </div>
        <span />
      </div>
    </div>
  );
}
