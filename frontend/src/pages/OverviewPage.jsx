import { Link, useNavigate } from 'react-router-dom';
import { Activity, ArrowRight, CircleAlert, FolderGit2, Gauge, GitPullRequest, MessageSquareCode, RefreshCw, ShieldCheck } from 'lucide-react';
import { useWorkspace } from '../context/WorkspaceContext';
import { useAuth } from '../context/AuthContext';
import { AnimatedNumber, Badge, DemoFlag, EmptyState, Progress } from '../components/ui/Indicators';
import { InlineError } from '../components/ui/LoadState';
import { SEVERITIES } from '../components/review/Findings';
import { DEMO_ACTIVITY } from '../data/activity';
import { RECENT_REVIEWS } from '../data/review';
import { answersByRoute, costByModel, tokensByOperation } from '../data/metrics';
import { formatCompact, formatUsd, timeAgo } from '../lib/format';

const FEED_ICON = { review: GitPullRequest, approval: ShieldCheck, index: RefreshCw, chat: MessageSquareCode, error: CircleAlert };

function greeting() {
  const h = new Date().getHours();
  return h < 12 ? 'Good morning' : h < 18 ? 'Good afternoon' : 'Good evening';
}

function QuickAction({ to, icon: Icon, title, hint }) {
  return (
    <Link to={to} className="group flex items-center gap-3 px-[18px] py-3 hover:bg-white/[0.025] hover:no-underline transition-colors border-b border-[var(--line-faint)] last:border-0">
      <span className="feed-icon group-hover:text-accent transition-colors">
        <Icon size={15} />
      </span>
      <span className="min-w-0 flex-1">
        <span className="block text-ink text-[13px] font-medium">{title}</span>
        <span className="block text-xs text-ink-3">{hint}</span>
      </span>
      <ArrowRight size={15} aria-hidden="true" className="text-ink-3 opacity-0 -translate-x-1 group-hover:opacity-100 group-hover:translate-x-0 group-focus-visible:opacity-100 group-focus-visible:translate-x-0 transition-all" />
    </Link>
  );
}

/** A panel whose data has no backend endpoint yet: says so instead of showing invented values. */
function Unavailable({ icon, title, children }) {
  return (
    <EmptyState icon={icon} title={title}>
      {children}
    </EmptyState>
  );
}

export default function OverviewPage() {
  const { isLive, repos, reposStatus, reposError, reloadRepos, pendingApprovals } = useWorkspace();
  const { identity, mode } = useAuth();
  const navigate = useNavigate();
  const indexed = repos.filter((r) => r.status === 'READY').length;
  const indexing = repos.filter((r) => r.status === 'INDEXING');
  const firstName = mode === 'session' ? (identity?.name || identity?.login || '').split(' ')[0] : '';

  const answers = answersByRoute.reduce((a, r) => a + r.value, 0);
  const noModel = answers - answersByRoute.find((r) => r.route === 'llm').value;
  const tokens = tokensByOperation.reduce((a, t) => a + t.input + t.output, 0);
  const cost = costByModel.reduce((a, c) => a + c.value, 0);

  const reposKnown = reposStatus === 'ready';
  const stats = [
    { label: 'Connected repositories', value: reposKnown ? repos.length : null, icon: FolderGit2, to: '/repositories', foot: reposKnown ? `${repos.filter((r) => r.isPrivate).length} private` : 'loading…' },
    { label: 'Indexed and searchable', value: reposKnown ? indexed : null, icon: RefreshCw, to: '/repositories', foot: !reposKnown ? 'loading…' : indexing.length ? `${indexing.length} indexing now` : 'none indexing now' },
    {
      label: 'Waiting for approval',
      value: pendingApprovals,
      icon: ShieldCheck,
      to: '/approvals',
      foot: pendingApprovals == null ? 'not loaded' : pendingApprovals ? 'nothing posts without you' : 'nothing pending',
      warn: pendingApprovals > 0,
    },
    isLive
      ? { label: 'PR reviews', value: null, icon: GitPullRequest, to: '/review', foot: 'no run history API yet', title: 'CodeSentinel has no endpoint that lists past agent runs.' }
      : { label: 'PR reviews this week', value: RECENT_REVIEWS.length, icon: GitPullRequest, to: '/review', foot: '2 with high or critical findings' },
  ];

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1 className="page-title">
            {greeting()}
            {firstName ? `, ${firstName}` : ''}
          </h1>
          <p className="page-lede">
            {pendingApprovals == null
              ? 'Your repositories and proposals at a glance.'
              : pendingApprovals
              ? `${pendingApprovals} proposed GitHub ${pendingApprovals === 1 ? 'action is' : 'actions are'} waiting for your decision.`
              : 'Nothing is waiting on you. Here is what changed across your repositories.'}
          </p>
        </div>
        {isLive ? (
          <Badge tone="ok" dot title="Counts are read from the CodeSentinel API. Panels without an API say so.">
            Live
          </Badge>
        ) : (
          <DemoFlag />
        )}
      </div>

      {isLive && reposError && <InlineError error={reposError} onRetry={reloadRepos} className="mb-4" />}

      <section className="panel" aria-label="Workspace summary">
        <div className="stat-strip">
          {stats.map((s) => (
            <button key={s.label} type="button" onClick={() => navigate(s.to)} title={s.title} className="stat text-left hover:bg-white/[0.02] transition-colors">
              <div className="stat-label">
                <s.icon size={13} aria-hidden="true" />
                {s.label}
              </div>
              <div className={`stat-value ${s.warn ? 'text-warn' : ''}`}>
                {s.value == null ? <span className="text-ink-3">—</span> : <AnimatedNumber value={s.value} />}
              </div>
              <div className="stat-foot">{s.foot}</div>
            </button>
          ))}
        </div>
      </section>

      <div className="grid gap-5 mt-5 @4xl/content:grid-cols-[minmax(0,1.55fr)_minmax(0,1fr)]">
        <div className="flex flex-col gap-5 min-w-0">
          <section className="panel" aria-label="Recent activity">
            <div className="panel-head">
              <h2 className="panel-title">Recent activity</h2>
            </div>
            {isLive ? (
              <Unavailable icon={Activity} title="No activity feed yet">
                CodeSentinel records an audit log, but has no API that lists recent activity for the browser.
              </Unavailable>
            ) : (
            <ul className="feed stagger">
              {DEMO_ACTIVITY.map((item, i) => {
                const Icon = FEED_ICON[item.kind];
                return (
                  <li key={item.id} className="feed-item" style={{ '--i': i }}>
                    <span className="feed-icon" style={item.kind === 'error' ? { color: 'var(--danger)' } : undefined}>
                      <Icon size={14} />
                    </span>
                    <div className="feed-text">
                      <Link to={item.to} className="text-ink-2 hover:text-ink hover:no-underline">
                        {item.text}
                      </Link>
                      <div className="mono text-[11.5px] text-ink-3 mt-0.5">{item.repo}</div>
                    </div>
                    <span className="feed-time">{timeAgo(item.at)}</span>
                  </li>
                );
              })}
            </ul>
            )}
          </section>

          <section className="panel" aria-label="Recent PR reviews">
            <div className="panel-head">
              <h2 className="panel-title">Recent PR reviews</h2>
              <Link to="/review" className="text-xs">
                Start a review
              </Link>
            </div>
            {isLive ? (
              <Unavailable icon={GitPullRequest} title="Run history isn't available">
                There is no endpoint that lists past reviews. A run you start is shown on the PR Review page in this tab.
              </Unavailable>
            ) : (
            <div>
              {RECENT_REVIEWS.map((r) => (
                <div key={r.id} className="flex items-center gap-4 px-[18px] py-3 border-b border-[var(--line-faint)] last:border-0">
                  <GitPullRequest size={15} className="text-teal flex-none" />
                  <div className="min-w-0 flex-1">
                    <div className="text-[13px] text-ink truncate">
                      <span className="mono text-ink-3">#{r.prNumber}</span> {r.title}
                    </div>
                    <div className="text-xs text-ink-3 mono truncate mt-0.5">{r.repo}</div>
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
                </div>
              ))}
            </div>
            )}
          </section>
        </div>

        <div className="flex flex-col gap-5 min-w-0">
          <section className="panel" aria-label="Quick actions">
            <div className="panel-head">
              <h2 className="panel-title">Jump back in</h2>
            </div>
            <QuickAction to="/chat" icon={MessageSquareCode} title="Ask about a codebase" hint="Answers cite files and lines" />
            <QuickAction to="/review" icon={GitPullRequest} title="Review a pull request" hint="Findings by severity, with fixes" />
            <QuickAction to="/approvals" icon={ShieldCheck} title="Decide on proposals" hint={pendingApprovals == null ? 'Approvals' : `${pendingApprovals} pending`} />
          </section>

          <section className="panel" aria-label="Indexing">
            <div className="panel-head">
              <h2 className="panel-title">Indexing</h2>
              {indexing.length > 0 && <span className="live-dot" aria-label="In progress" />}
            </div>
            <div className="panel-body flex flex-col gap-4">
              {indexing.length === 0 && <p className="text-[13px] text-ink-3">No jobs running. Pushes to connected repositories re-index changed files automatically.</p>}
              {isLive && <p className="text-[11.5px] text-ink-3">Indexing history is not available: there is no endpoint for a repository's past jobs.</p>}
              {indexing.map((r) => (
                <div key={r.id}>
                  <div className="flex justify-between gap-3 text-[13px] mb-2">
                    <span className="mono truncate">{r.fullName}</span>
                    <span className="mono text-ink-3 tabular">{r.lastJob ? `${r.lastJob.progressPercent}%` : 'progress unavailable'}</span>
                  </div>
                  <Progress value={r.lastJob?.progressPercent} indeterminate={!r.lastJob} label={`Indexing ${r.fullName}`} />
                </div>
              ))}
            </div>
          </section>

          <section className="panel" aria-label="Usage">
            <div className="panel-head">
              <h2 className="panel-title">Usage</h2>
              <Link to="/observability" className="text-xs">
                Details
              </Link>
            </div>
            {isLive ? (
              <Unavailable icon={Gauge} title="Usage isn't available here">
                Usage metrics are only exported to Prometheus on the management port, which the browser never contacts. The Observability page shows
                labelled demo data.
              </Unavailable>
            ) : (
            <dl className="grid grid-cols-3">
              {[
                ['Tokens', formatCompact(tokens)],
                ['Est. cost', formatUsd(cost)],
                ['No model call', `${Math.round((noModel / answers) * 100)}%`],
              ].map(([k, v], i) => (
                <div key={k} className={`px-[18px] py-4 ${i ? 'border-l border-[var(--line-faint)]' : ''}`}>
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
