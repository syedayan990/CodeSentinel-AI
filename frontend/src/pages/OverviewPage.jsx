import { Link } from 'react-router-dom';
import { CircleAlert, GitPullRequest, MessageSquareCode, RefreshCw, ShieldCheck } from 'lucide-react';
import { useWorkspace } from '../context/WorkspaceContext';
import { useAuth } from '../context/AuthContext';
import { Badge, DemoFlag, Progress } from '../components/ui/Indicators';
import { InlineError } from '../components/ui/LoadState';
import { SEVERITIES } from '../components/review/Findings';
import { REPO_STATUS } from '../components/repos/RepoRow';
import { DEMO_ACTIVITY } from '../data/activity';
import { RECENT_REVIEWS } from '../data/review';
import { answersByRoute, costByModel, tokensByOperation } from '../data/metrics';
import { formatCompact, formatUsd, splitRepo, timeAgo } from '../lib/format';

const FEED_ICON = { review: GitPullRequest, approval: ShieldCheck, index: RefreshCw, chat: MessageSquareCode, error: CircleAlert };
const OVERVIEW_REPO_LIMIT = 5;

function greeting() {
  const h = new Date().getHours();
  return h < 12 ? 'Good morning' : h < 18 ? 'Good afternoon' : 'Good evening';
}

function QuickAction({ to, title, hint }) {
  return (
    <Link to={to} className="quick-action">
      <span className="block text-ink text-[13px] font-medium">{title}</span>
      <span className="block text-xs text-ink-3">{hint}</span>
    </Link>
  );
}

/** A section whose data has no backend endpoint yet: one plain sentence instead of invented values. */
function Unavailable({ title, children }) {
  return (
    <div className="py-2">
      <p className="text-[13px] text-ink-2">{title}</p>
      <p className="text-xs text-ink-3 mt-1 max-w-[var(--prose)]">{children}</p>
    </div>
  );
}

/** Overview: what needs you first (only when something does), then your repositories, then the rest. */
export default function OverviewPage() {
  const { isLive, repos, reposStatus, reposError, reloadRepos, pendingApprovals } = useWorkspace();
  const { identity, mode } = useAuth();
  const ready = repos.filter((r) => r.status === 'READY').length;
  const indexing = repos.filter((r) => r.status === 'INDEXING');
  const firstName = mode === 'session' ? (identity?.name || identity?.login || '').split(' ')[0] : '';
  const reposKnown = reposStatus === 'ready';

  const answers = answersByRoute.reduce((a, r) => a + r.value, 0);
  const noModel = answers - answersByRoute.find((r) => r.route === 'llm').value;
  const tokens = tokensByOperation.reduce((a, t) => a + t.input + t.output, 0);
  const cost = costByModel.reduce((a, c) => a + c.value, 0);

  const repoSummary = !reposKnown
    ? 'Loading…'
    : [`${repos.length} connected`, `${ready} ready to ask`, indexing.length ? `${indexing.length} indexing` : null].filter(Boolean).join(', ');

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1 className="page-title">
            {greeting()}
            {firstName ? `, ${firstName}` : ''}
          </h1>
        </div>
        {isLive ? (
          <Badge tone="ok" dot title="These numbers come from your CodeSentinel account.">
            Live
          </Badge>
        ) : (
          <DemoFlag />
        )}
      </div>

      {isLive && reposError && <InlineError error={reposError} onRetry={reloadRepos} className="mb-4" />}

      {pendingApprovals > 0 && (
        <section className="panel decision-card mb-6" aria-label="Needs your decision">
          <div className="panel-body flex flex-wrap items-center gap-x-6 gap-y-3">
            <div className="min-w-0 flex-1">
              <h2 className="panel-title">Needs your decision</h2>
              <p className="text-[13px] text-ink-2 mt-0.5">
                <span className="text-warn font-semibold tabular">{pendingApprovals}</span> proposed GitHub{' '}
                {pendingApprovals === 1 ? 'action is' : 'actions are'} waiting. Nothing is posted until you approve.
              </p>
            </div>
            <Link to="/approvals" className="btn btn--primary">
              Review proposals
            </Link>
          </div>
        </section>
      )}

      <section className="panel panel--plain" aria-label="Repositories">
        <div className="panel-head">
          <div>
            <h2 className="panel-title">Repositories</h2>
            <p className="text-xs text-ink-3 mt-0.5">{repoSummary}</p>
          </div>
          <Link to="/repositories" className="text-[13px]">
            {reposKnown && repos.length > OVERVIEW_REPO_LIMIT ? `All ${repos.length} repositories` : 'Manage repositories'}
          </Link>
        </div>
        {reposKnown && repos.length === 0 ? (
          <p className="text-[13px] text-ink-3 pb-4">
            No repositories yet. <Link to="/repositories">Connect one</Link> to start asking questions about it.
          </p>
        ) : (
          <ul className="overview-repos">
            {repos.slice(0, OVERVIEW_REPO_LIMIT).map((r) => {
              const { owner, name } = splitRepo(r.fullName);
              const status = REPO_STATUS[r.status] ?? { tone: undefined, label: r.status };
              return (
                <li key={r.id} className="overview-repo">
                  <div className="min-w-0 flex-1">
                    <div className="repo-name">
                      {owner}/<b>{name}</b>
                    </div>
                    {r.status === 'INDEXING' && (
                      <Progress className="mt-2 max-w-[260px]" value={r.lastJob?.progressPercent} indeterminate={!r.lastJob} label={`Indexing ${r.fullName}`} />
                    )}
                  </div>
                  <Badge tone={status.tone} dot>
                    {status.label}
                  </Badge>
                </li>
              );
            })}
          </ul>
        )}
      </section>

      <div className="grid gap-x-10 gap-y-6 mt-6 @4xl/content:grid-cols-[minmax(0,1.55fr)_minmax(0,1fr)]">
        <div className="flex flex-col gap-6 min-w-0">
          <section className="panel panel--plain" aria-label="Recent activity">
            <div className="panel-head">
              <h2 className="panel-title">Recent activity</h2>
            </div>
            {isLive ? (
              <Unavailable title="No activity feed yet">CodeSentinel keeps an audit log, but the app can't show it yet.</Unavailable>
            ) : (
              <ul className="feed">
                {DEMO_ACTIVITY.map((item) => {
                  const Icon = FEED_ICON[item.kind];
                  return (
                    <li key={item.id} className="feed-item">
                      <span className="feed-icon" style={item.kind === 'error' ? { color: 'var(--danger)' } : undefined}>
                        <Icon size={14} />
                      </span>
                      <div className="feed-text">
                        <Link to={item.to} className="text-ink-2 hover:text-ink hover:no-underline">
                          {item.text}
                        </Link>
                        <div className="text-xs text-ink-3 mt-0.5">{item.repo}</div>
                      </div>
                      <span className="feed-time">{timeAgo(item.at)}</span>
                    </li>
                  );
                })}
              </ul>
            )}
          </section>

          <section className="panel panel--plain" aria-label="Recent PR reviews">
            <div className="panel-head">
              <h2 className="panel-title">Recent PR reviews</h2>
              <Link to="/review" className="text-[13px]">
                Start a review
              </Link>
            </div>
            {isLive ? (
              <Unavailable title="Run history isn't available">
                Past reviews aren't listed yet. A review you start shows on the PR Review page while this tab is open.
              </Unavailable>
            ) : (
              <ul className="feed">
                {RECENT_REVIEWS.map((r) => (
                  <li key={r.id} className="feed-item">
                    <div className="min-w-0 flex-1">
                      <div className="text-[13px] text-ink truncate">
                        <span className="text-ink-3 tabular">#{r.prNumber}</span> {r.title}
                      </div>
                      <div className="text-xs text-ink-3 truncate mt-0.5">{r.repo}</div>
                    </div>
                    <div className="flex items-center gap-1 max-[560px]:hidden" aria-label="Findings by severity">
                      {SEVERITIES.map((s) =>
                        r.counts[s.key] ? (
                          <span key={s.key} className={`sev sev--${s.key.toLowerCase()}`} title={`${r.counts[s.key]} ${s.label}`}>
                            {r.counts[s.key]} {s.key[0]}
                          </span>
                        ) : null,
                      )}
                    </div>
                    {r.status === 'INCOMPLETE' && <Badge tone="warn">Partial</Badge>}
                    <span className="feed-time w-16 text-right">{timeAgo(r.at)}</span>
                  </li>
                ))}
              </ul>
            )}
          </section>
        </div>

        <div className="flex flex-col gap-6 min-w-0">
          <section className="panel panel--plain" aria-label="Quick actions">
            <div className="panel-head">
              <h2 className="panel-title">Start something</h2>
            </div>
            <QuickAction to="/chat" title="Ask about a repository" hint="Answers point to files and lines" />
            <QuickAction to="/review" title="Review a pull request" hint="Findings by severity, with suggested fixes" />
            <QuickAction to="/approvals" title="Decide on proposals" hint={pendingApprovals == null ? 'Approvals' : `${pendingApprovals} waiting`} />
          </section>

          <section className="panel panel--plain" aria-label="Usage">
            <div className="panel-head">
              <h2 className="panel-title">Usage</h2>
              <Link to={isLive ? '/settings' : '/observability'} className="text-[13px]">
                Details
              </Link>
            </div>
            {isLive ? (
              <Unavailable title="Usage isn't available here">Your daily limits are under Settings, Usage. Activity for the week is on Observability.</Unavailable>
            ) : (
              <dl className="grid grid-cols-3 gap-4 pb-4">
                {[
                  ['Tokens', formatCompact(tokens)],
                  ['Est. cost', formatUsd(cost)],
                  ['No model call', `${Math.round((noModel / answers) * 100)}%`],
                ].map(([k, v]) => (
                  <div key={k}>
                    <dt className="text-xs text-ink-3">{k}</dt>
                    <dd className="m-0 mt-1 text-lg font-semibold tabular">{v}</dd>
                  </div>
                ))}
              </dl>
            )}
          </section>
        </div>
      </div>
    </div>
  );
}
