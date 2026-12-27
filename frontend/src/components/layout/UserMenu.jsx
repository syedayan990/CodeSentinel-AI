import { useNavigate } from 'react-router-dom';
import { ChevronDown, ExternalLink, LogIn, LogOut, RefreshCw, Settings, UserRound } from 'lucide-react';
import { useAuth } from '../../context/AuthContext';
import { Popover } from '../ui/Popover';
import { Avatar } from '../ui/Avatar';
import { Skeleton } from '../ui/Indicators';

/*
 * Header identity. In a signed-in session every value comes from GET /api/me (login, name,
 * avatarUrl); nothing is hard-coded. Demo mode shows a striped avatar and says plainly that it is
 * not a GitHub account.
 */
export function UserMenu() {
  const { mode, identity, profileStatus, profileError, retryProfile, signOut, enterDemo } = useAuth();
  const navigate = useNavigate();

  if (mode === 'session' && profileStatus === 'loading') {
    return (
      <div className="flex items-center gap-2.5 pl-1" aria-live="polite" aria-busy="true">
        <Skeleton width={30} height={30} radius="50%" />
        <div className="hidden sm:flex flex-col gap-1.5">
          <Skeleton width={104} height={10} />
          <Skeleton width={68} height={8} />
        </div>
        <span className="sr-only">Loading your GitHub profile</span>
      </div>
    );
  }

  const failed = mode === 'session' && profileStatus === 'error';
  const expired = profileError?.code === 'SESSION_EXPIRED' || profileError?.status === 401;
  const isDemo = mode === 'demo';
  const displayName = failed ? 'Profile unavailable' : identity?.name || identity?.login || 'Signed in';
  const handle = failed ? (expired ? 'Session expired' : "Couldn't reach CodeSentinel") : isDemo ? 'Not a GitHub account' : `@${identity?.login}`;

  const signOutAndLeave = () => {
    signOut();
    navigate('/login');
  };

  return (
    <Popover
      label="Account"
      width={260}
      renderTrigger={(props, open) => (
        <button
          type="button"
          className="group flex items-center gap-2.5 h-10 pl-1 pr-2 rounded-lg border border-transparent hover:bg-white/[0.04] hover:border-line transition-colors"
          {...props}
          aria-label={`Account menu for ${displayName}`}
        >
          <Avatar src={identity?.avatarUrl} name={identity?.name} login={identity?.login} demo={isDemo} error={failed} size={30} />
          <span className="hidden sm:flex flex-col items-start leading-tight text-left min-w-0">
            <span className="text-[13px] font-medium text-ink max-w-[160px] truncate">{displayName}</span>
            <span className={`text-[11.5px] font-mono max-w-[160px] truncate ${failed || isDemo ? 'text-warn' : 'text-ink-3'}`}>{handle}</span>
          </span>
          <ChevronDown size={14} className={`text-ink-3 transition-transform duration-200 ${open ? 'rotate-180' : ''}`} />
        </button>
      )}
    >
      {(close) => (
        <>
          <div className="flex items-center gap-3 px-2.5 pt-2 pb-3">
            <Avatar src={identity?.avatarUrl} name={identity?.name} login={identity?.login} demo={isDemo} error={failed} size={36} />
            <div className="min-w-0">
              <div className="font-medium truncate">{displayName}</div>
              <div className="text-xs text-ink-3 font-mono truncate">{handle}</div>
            </div>
          </div>

          {failed && <p className="px-2.5 pb-2 text-xs text-ink-2">{profileError?.message}</p>}
          {isDemo && <p className="px-2.5 pb-2 text-xs text-ink-2">You are exploring sample data. Sign in with GitHub to see your own identity here.</p>}

          <div className="menu-sep" />

          {failed && !expired && (
            <button type="button" role="menuitem" className="menu-item" onClick={() => { close(); retryProfile(); }}>
              <RefreshCw size={15} /> Try again
            </button>
          )}
          {(failed && expired) || isDemo ? (
            <button type="button" role="menuitem" className="menu-item" onClick={() => { close(); signOut(); navigate('/login'); }}>
              <LogIn size={15} /> Sign in with GitHub
            </button>
          ) : null}
          {!isDemo && !failed && identity?.login && (
            <a role="menuitem" className="menu-item" href={`https://github.com/${encodeURIComponent(identity.login)}`} target="_blank" rel="noreferrer" onClick={close}>
              <UserRound size={15} /> GitHub profile <ExternalLink size={12} className="ml-auto text-ink-3" />
            </a>
          )}
          <button type="button" role="menuitem" className="menu-item" onClick={() => { close(); navigate('/settings'); }}>
            <Settings size={15} /> Account and settings
          </button>
          {mode === 'session' && (
            <button type="button" role="menuitem" className="menu-item" onClick={() => { close(); enterDemo(); }}>
              <UserRound size={15} /> Switch to demo data
            </button>
          )}

          <div className="menu-sep" />
          <button type="button" role="menuitem" className="menu-item menu-item--danger" onClick={signOutAndLeave}>
            <LogOut size={15} /> {isDemo ? 'Leave demo' : 'Sign out'}
          </button>
        </>
      )}
    </Popover>
  );
}
