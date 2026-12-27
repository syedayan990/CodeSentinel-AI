import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { ExternalLink, KeyRound, LogOut, RefreshCw, SlidersHorizontal, UserRound } from 'lucide-react';
import { useAuth } from '../context/AuthContext';
import { usePreferences } from '../context/PreferencesContext';
import { useToast } from '../context/ToastContext';
import { useNow } from '../hooks/useNow';
import { Avatar } from '../components/ui/Avatar';
import { Button } from '../components/ui/Button';
import { Badge, Skeleton, Switch } from '../components/ui/Indicators';
import { Segmented, Tabs } from '../components/ui/SlidingTabs';
import { dateTime, remaining } from '../lib/format';

function Row({ title, hint, children, htmlFor }) {
  return (
    <div className="flex items-center justify-between gap-6 py-4 border-b border-[var(--line-faint)] last:border-0 flex-wrap">
      <div className="min-w-0 max-w-[52ch]">
        <label htmlFor={htmlFor} className="block text-[13.5px] font-medium">
          {title}
        </label>
        {hint && <p className="text-xs text-ink-3 mt-0.5">{hint}</p>}
      </div>
      {children}
    </div>
  );
}

function AccountTab() {
  const { mode, identity, profileStatus, profileError, retryProfile } = useAuth();
  const isDemo = mode === 'demo';

  if (profileStatus === 'loading') {
    return (
      <div className="flex items-center gap-4 py-2">
        <Skeleton width={56} height={56} radius="50%" />
        <div className="flex flex-col gap-2">
          <Skeleton width={160} height={12} />
          <Skeleton width={100} height={10} />
        </div>
      </div>
    );
  }

  if (mode === 'session' && profileStatus === 'error') {
    return (
      <div className="gate">
        <div className="flex-1">
          <p className="font-medium">Your profile could not be loaded</p>
          <p className="text-[13px] text-ink-2 mt-1">{profileError?.message}</p>
        </div>
        {profileError?.code !== 'SESSION_EXPIRED' && (
          <Button size="sm" onClick={retryProfile}>
            <RefreshCw size={14} /> Try again
          </Button>
        )}
      </div>
    );
  }

  if (!identity) return null;

  return (
    <>
      <div className="flex items-center gap-4 pb-5">
        <Avatar src={identity.avatarUrl} name={identity.name} login={identity.login} demo={isDemo} size={56} />
        <div className="min-w-0">
          <div className="text-[17px] font-semibold">{identity.name || identity.login}</div>
          <div className="mono text-[13px] text-ink-3">{isDemo ? 'Demo identity, not a GitHub account' : `@${identity.login}`}</div>
        </div>
        {!isDemo && (
          <a className="btn btn--sm ml-auto" href={`https://github.com/${encodeURIComponent(identity.login)}`} target="_blank" rel="noreferrer">
            View on GitHub <ExternalLink size={12} />
          </a>
        )}
      </div>
      <dl className="kv border-t border-[var(--line-faint)] pt-5">
        <dt>GitHub login</dt>
        <dd className="mono">{isDemo ? '—' : identity.login}</dd>
        <dt>Display name</dt>
        <dd>{identity.name || <span className="text-ink-3">Not set on GitHub</span>}</dd>
        <dt>GitHub user ID</dt>
        <dd className="mono">{identity.githubId ?? '—'}</dd>
        <dt>CodeSentinel ID</dt>
        <dd className="mono">{identity.id ?? '—'}</dd>
        <dt>Role</dt>
        <dd>
          <Badge mono>{identity.role}</Badge>
        </dd>
        <dt>Email</dt>
        <dd className="text-ink-3">Not shared with this app (the profile API does not return it)</dd>
      </dl>
    </>
  );
}

function PreferencesTab() {
  const { prefs, update, reset } = usePreferences();
  const { notify } = useToast();
  return (
    <>
      <Row title="Motion" hint="System follows your operating system's reduced-motion setting.">
        <Segmented
          label="Motion"
          value={prefs.motion}
          onChange={(motion) => update({ motion })}
          options={[
            { value: 'system', label: 'System' },
            { value: 'reduced', label: 'Reduced' },
            { value: 'full', label: 'Full' },
          ]}
        />
      </Row>
      <Row title="Density" hint="Compact tightens lists and the chat transcript.">
        <Segmented
          label="Density"
          value={prefs.density}
          onChange={(density) => update({ density })}
          options={[
            { value: 'comfortable', label: 'Comfortable' },
            { value: 'compact', label: 'Compact' },
          ]}
        />
      </Row>
      <Row title="Line numbers in code" hint="Applies to citations and suggested changes." htmlFor="pref-ln">
        <Switch id="pref-ln" checked={prefs.codeLineNumbers} onChange={(v) => update({ codeLineNumbers: v })} label="Line numbers in code" />
      </Row>
      <Row title="Open cited code automatically" hint="Expand a source's excerpt when you click its citation in an answer." htmlFor="pref-cite">
        <Switch id="pref-cite" checked={prefs.citationExcerpts} onChange={(v) => update({ citationExcerpts: v })} label="Open cited code automatically" />
      </Row>
      <Row
        title="Show citation numbers in answers"
        hint="Numbered pills after each sentence. Off: one small source chip at the end of each paragraph, list item or table row."
        htmlFor="pref-cite-numbers"
      >
        <Switch
          id="pref-cite-numbers"
          checked={prefs.citationNumbers}
          onChange={(v) => update({ citationNumbers: v })}
          label="Show citation numbers in answers"
        />
      </Row>
      <div className="flex items-center justify-between pt-5">
        <span className="text-xs text-ink-3">Preferences are saved in this browser only.</span>
        <Button
          size="sm"
          variant="ghost"
          onClick={() => {
            reset();
            notify({ tone: 'info', title: 'Preferences reset' });
          }}
        >
          Reset to defaults
        </Button>
      </div>
    </>
  );
}

function SessionTab() {
  const { mode, expiresAt, signOut, enterDemo } = useAuth();
  const navigate = useNavigate();
  const now = useNow(1000);
  const isDemo = mode === 'demo';

  return (
    <>
      <dl className="kv">
        <dt>Mode</dt>
        <dd>{isDemo ? <Badge tone="warn">Demo, no backend</Badge> : <Badge tone="ok" dot>Signed in with GitHub</Badge>}</dd>
        {!isDemo && (
          <>
            <dt>Session expires</dt>
            <dd>
              {expiresAt ? (
                <>
                  <span className="mono tabular">{remaining(expiresAt.getTime() - now)}</span>
                  <span className="text-ink-3"> · {dateTime(expiresAt.toISOString())}</span>
                </>
              ) : (
                'Unknown'
              )}
            </dd>
          </>
        )}
        <dt>Where the session lives</dt>
        <dd className="text-ink-2">In this tab's memory only. It is never written to storage or put in a URL, so reloading the page signs you out.</dd>
        <dt>GitHub token</dt>
        <dd className="text-ink-2">Never sent to the browser. CodeSentinel keeps it encrypted on the server and uses it on your behalf.</dd>
        <dt>Renewal</dt>
        <dd className="text-ink-2">There is no refresh token. When the session expires, sign in with GitHub again.</dd>
        <dt>Signing out</dt>
        <dd className="text-ink-2">Forgets the token in this tab. CodeSentinel has no server-side sign-out, so a copied token stays valid until it expires.</dd>
      </dl>

      <div className="flex flex-wrap gap-2 pt-6 mt-5 border-t border-[var(--line-faint)]">
        {!isDemo && (
          <Button onClick={enterDemo}>
            <UserRound size={14} /> Switch to demo data
          </Button>
        )}
        <Button
          variant="danger"
          onClick={() => {
            signOut();
            navigate('/login');
          }}
        >
          <LogOut size={14} /> {isDemo ? 'Leave demo' : 'Sign out'}
        </Button>
      </div>
    </>
  );
}

const TABS = [
  { key: 'account', label: 'Account', icon: UserRound },
  { key: 'preferences', label: 'Preferences', icon: SlidersHorizontal },
  { key: 'session', label: 'Session and security', icon: KeyRound },
];

export default function SettingsPage() {
  const [tab, setTab] = useState('account');
  return (
    <div className="page">
      <div className="max-w-[860px]">
        <div className="page-head">
          <div>
            <h1 className="page-title">Settings</h1>
            <p className="page-lede">Your GitHub identity, display preferences and how your session is handled.</p>
          </div>
        </div>
        <Tabs label="Settings sections" items={TABS} value={tab} onChange={setTab} />
        <section className="panel mt-5" key={tab}>
          <div className="panel-body enter-rise" role="tabpanel" aria-label={TABS.find((t) => t.key === tab).label}>
            {tab === 'account' && <AccountTab />}
            {tab === 'preferences' && <PreferencesTab />}
            {tab === 'session' && <SessionTab />}
          </div>
        </section>
      </div>
    </div>
  );
}
