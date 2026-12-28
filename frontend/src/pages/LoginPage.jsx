import { useState } from 'react';
import { Navigate, useLocation, useNavigate } from 'react-router-dom';
import { AlertTriangle, ArrowRight, Clock, Eye, EyeOff, FileCode2, ShieldCheck } from 'lucide-react';
import { useAuth } from '../context/AuthContext';
import { Brand, GitHubMark } from '../components/brand/Brand';
import { Button } from '../components/ui/Button';
import { CodeBlock } from '../components/code/CodeBlock';
import { OAUTH_START_URL } from '../lib/links';

const ART_LINES = [
  [40, '@PostMapping("/payments/{id}/refunds")'],
  [41, 'public Refund refund(@PathVariable PaymentId id, @RequestBody RefundRequest req) {'],
  [42, '    Payment payment = payments.require(id);'],
  [43, '    return refunds.refund(payment.id(), req.amount());'],
  [44, '}'],
];

/* The right-hand illustration is built from the product's own components, not stock art. */
function ProductVignette() {
  return (
    <div className="relative w-full max-w-[520px] stagger" aria-hidden="true">
      <div className="panel overflow-hidden" style={{ '--i': 0 }}>
        <CodeBlock lines={ART_LINES} path="payments/refund/RefundController.java" focus={[42, 42]} numbered />
      </div>

      <div className="panel absolute -right-6 top-[62%] w-[290px] p-3.5" style={{ '--i': 2, boxShadow: 'var(--shadow-pop)' }}>
        <div className="flex items-center justify-between">
          <span className="sev sev--critical">critical</span>
          <span className="mono text-[11px] text-ink-3">RefundController.java:42</span>
        </div>
        <p className="mt-2 text-[13px] font-medium">Refund endpoint does not check payment ownership</p>
        <p className="mt-1 text-xs text-ink-3">Waiting for your approval before anything is posted.</p>
      </div>

      <div className="panel absolute -left-8 -top-10 w-[250px] p-3.5" style={{ '--i': 1, boxShadow: 'var(--shadow-pop)' }}>
        <div className="flex items-center gap-2 text-xs text-teal">
          <ShieldCheck size={13} /> Grounded in 3 sources
        </div>
        <div className="mt-2 flex flex-col gap-1.5">
          {['retry/ChargeRetryPolicy.java  L24–L58', 'PaymentService.java  L87–L112'].map((s, i) => (
            <div key={s} className="flex items-center gap-2 text-[11.5px] mono text-ink-2">
              <span className="citation-num !w-[18px] !h-[18px] !text-[10px]">{i + 1}</span>
              <FileCode2 size={11} className="text-ink-3" />
              <span className="truncate">{s}</span>
            </div>
          ))}
        </div>
      </div>
    </div>
  );
}

/*
 * Token pasting exists only for the isolated E2E test harness, whose fake backend has no GitHub to
 * sign in with. The harness sets VITE_E2E_TOKEN_LOGIN=true when it starts Vite; a normal dev server
 * or production build never shows it.
 */
const E2E_TOKEN_LOGIN = import.meta.env.VITE_E2E_TOKEN_LOGIN === 'true';

/* Fixed codes the backend puts in #/login?error=...; anything else gets the generic message. */
const SIGN_IN_ERRORS = {
  github_access_denied: 'GitHub sign-in was cancelled, so CodeSentinel did not get access. Continue with GitHub to try again.',
  github_login_failed: 'GitHub sign-in could not be completed. Please try again.',
};

export default function LoginPage() {
  const { mode, enterDemo, sessionNotice } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();

  // (a test-harness token being checked keeps this page up until the profile answers, as before)
  const [harnessBusy, setHarnessBusy] = useState(false);
  // Phase K: while the session is being restored the sign-in page stays; a restored session then opens the app
  if (mode !== 'signed-out' && mode !== 'restoring' && !harnessBusy) return <Navigate to="/" replace />;

  const errorCode = new URLSearchParams(location.search).get('error');
  const signInError =
    location.state?.signInError ?? (errorCode ? (SIGN_IN_ERRORS[errorCode] ?? SIGN_IN_ERRORS.github_login_failed) : null);

  return (
    <div className="welcome">
      <div className="welcome-side">
        <Brand large to="/login" />

        <div className="welcome-copy enter-rise">
          <div className="welcome-eyebrow">Code intelligence for your repositories</div>
          <h1 className="welcome-title">
            Understand your codebase. <span>Review with confidence.</span>
          </h1>
          <p className="welcome-text">
            Ask questions and get answers that cite the exact files and lines. Review pull requests with an agent that only proposes, and
            approve anything it wants to post.
          </p>

          {signInError && (
            <div className="gate mb-5 text-[13px]" role="alert">
              <AlertTriangle size={16} className="text-warn flex-none mt-0.5" />
              <span className="text-ink-2">{signInError}</span>
            </div>
          )}
          {sessionNotice && !signInError && (
            <div className="gate mb-5 text-[13px]" role="status">
              <Clock size={16} className="text-warn flex-none mt-0.5" />
              <span className="text-ink-2">{sessionNotice.message}</span>
            </div>
          )}

          <a className="btn btn--primary btn--lg w-full justify-center" href={OAUTH_START_URL}>
            <GitHubMark size={17} /> Continue with GitHub
          </a>
          <p className="mt-3 text-xs text-ink-3 leading-relaxed">
            GitHub asks you to authorize CodeSentinel, then brings you straight back here. CodeSentinel reads your profile and the public
            repositories you choose; private repositories need a separate permission you can grant later. Your GitHub token stays
            encrypted on the server and is never sent to this page.
          </p>

          {E2E_TOKEN_LOGIN && <TestHarnessSignIn onBusy={setHarnessBusy} />}

          <div className="flex items-center gap-3 mt-8 text-[13px] text-ink-3">
            <span className="h-px flex-1 bg-line" />
            or
            <span className="h-px flex-1 bg-line" />
          </div>
          <Button
            variant="ghost"
            block
            className="mt-4"
            onClick={() => {
              enterDemo();
              navigate('/', { replace: true });
            }}
          >
            Explore with sample data <ArrowRight size={15} />
          </Button>
        </div>

        <p className="text-xs text-ink-3">Read-only until you approve. Nothing is posted to GitHub without a person saying yes.</p>
      </div>

      <div className="welcome-art">
        <ProductVignette />
      </div>
    </div>
  );
}

/** E2E test harness only (see E2E_TOKEN_LOGIN): sign in with a token issued by the fake backend. */
function TestHarnessSignIn({ onBusy }) {
  const { signInWithToken, signOut } = useAuth();
  const navigate = useNavigate();
  const [token, setToken] = useState('');
  const [reveal, setReveal] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);

  const submit = async (event) => {
    event.preventDefault();
    setError(null);
    setBusy(true);
    onBusy(true);
    const result = await signInWithToken(token);
    setBusy(false);
    onBusy(false);
    if (result.ok) {
      setToken('');
      navigate('/', { replace: true });
      return;
    }
    if (result.error) signOut();
    setError(result.message ?? result.error?.message ?? 'Sign-in failed.');
  };

  return (
    <form onSubmit={submit} className="mt-6 flex flex-col gap-2 border border-dashed border-line rounded-lg p-3" aria-label="Test harness sign-in">
      <label htmlFor="token" className="field-label">
        Test harness: paste the access token
      </label>
      <div className="flex gap-2">
        <div className="relative flex-1">
          <input
            id="token"
            className="input mono pr-9"
            type={reveal ? 'text' : 'password'}
            autoComplete="off"
            spellCheck={false}
            value={token}
            aria-invalid={Boolean(error)}
            aria-describedby={error ? 'token-error' : undefined}
            onChange={(e) => setToken(e.target.value)}
            placeholder="eyJhbGciOi…"
          />
          <button
            type="button"
            className="absolute right-1.5 top-1/2 -translate-y-1/2 p-1.5 text-ink-3 hover:text-ink rounded"
            onClick={() => setReveal((v) => !v)}
            aria-label={reveal ? 'Hide token' : 'Show token'}
          >
            {reveal ? <EyeOff size={14} /> : <Eye size={14} />}
          </button>
        </div>
        <Button type="submit" loading={busy} disabled={!token.trim()}>
          Continue
        </Button>
      </div>
      {error && (
        <span id="token-error" className="field-error" role="alert">
          {error}
        </span>
      )}
    </form>
  );
}
