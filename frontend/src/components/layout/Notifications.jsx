import { useNavigate } from 'react-router-dom';
import { Bell } from 'lucide-react';
import { useWorkspace } from '../../context/WorkspaceContext';
import { Popover } from '../ui/Popover';
import { Button } from '../ui/Button';
import { DemoFlag } from '../ui/Indicators';
import { timeAgo } from '../../lib/format';

const TONE_COLOR = { warn: 'var(--warn)', ok: 'var(--ok)', danger: 'var(--danger)' };

export function Notifications() {
  const { notifications, notificationsAvailable, markNotificationsRead } = useWorkspace();
  const navigate = useNavigate();
  const unread = notifications.filter((n) => !n.read).length;

  return (
    <Popover
      label="Notifications"
      width={330}
      renderTrigger={(props) => (
        <Button variant="ghost" icon {...props} aria-label={unread ? `Notifications, ${unread} unread` : 'Notifications'} className="relative">
          <Bell size={17} />
          {unread > 0 && <span className="absolute top-[7px] right-[8px] w-[7px] h-[7px] rounded-full bg-warn ring-2 ring-[var(--bg)]" />}
        </Button>
      )}
    >
      {(close) => (
        <>
          <div className="flex items-center justify-between px-2.5 pt-1.5 pb-2">
            <span className="text-[13px] font-semibold">Notifications</span>
            {notificationsAvailable && <DemoFlag />}
          </div>
          {!notificationsAvailable && (
            <p className="px-2.5 pb-3 text-xs text-ink-3 leading-relaxed">
              CodeSentinel has no notification feed yet. Pending proposals are counted on Approvals in the sidebar.
            </p>
          )}
          {notifications.map((n) => (
            <button
              key={n.id}
              type="button"
              role="menuitem"
              className="menu-item !h-auto py-2.5 items-start"
              onClick={() => {
                close();
                navigate(n.to);
              }}
            >
              <span className="mt-1.5 w-1.5 h-1.5 rounded-full flex-none" style={{ background: n.read ? 'transparent' : TONE_COLOR[n.tone] }} />
              <span className="min-w-0 flex-1">
                <span className="block text-ink">{n.title}</span>
                <span className="block text-xs text-ink-3 mt-0.5">{n.body}</span>
              </span>
              <span className="text-[11px] text-ink-3 whitespace-nowrap">{timeAgo(n.at)}</span>
            </button>
          ))}
          {notificationsAvailable && (
            <>
              <div className="menu-sep" />
              <button type="button" role="menuitem" className="menu-item justify-center text-xs" onClick={markNotificationsRead} disabled={!unread}>
                {unread ? 'Mark all as read' : 'All caught up'}
              </button>
            </>
          )}
        </>
      )}
    </Popover>
  );
}
