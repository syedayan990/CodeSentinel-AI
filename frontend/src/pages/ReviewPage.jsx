import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { CircleAlert, CircleStop, FileText, GitBranch, GitPullRequest, Play, RotateCcw, ShieldCheck, SquarePen } from 'lucide-react';
import { useReview } from '../context/ReviewContext';
import { useWorkspace } from '../context/WorkspaceContext';
import { RepoSelect } from '../components/common/RepoSelect';
import { RunTimeline } from '../components/review/RunTimeline';
import { FindingGroups, SEVERITIES, SeverityBreakdown } from '../components/review/Findings';
import { Button } from '../components/ui/Button';
import { Badge, DemoFlag, EmptyState, Progress } from '../components/ui/Indicators';
import { InlineError } from '../components/ui/LoadState';
import { Segmented } from '../components/ui/SlidingTabs';
import { formatNumber, pluralize, timeAgo } from '../lib/format';
import { REVIEW_TAINT_TEXT } from '../lib/labels';
import { RUN_STATUS, isActiveRun } from '../lib/reviewMapping';

const BUDGETS = [
  { value: 40000, label: '40k tokens' },
  { value: 80000, label: '80k tokens' },
  { value: 150000, label: '150k tokens' },
];

const END_NOTE = {
  INCOMPLETE: 'The agent stopped before it could finish. Anything it validated is shown below.',
  STEP_LIMIT_REACHED: 'The step limit was reached before the review finished. Raise the limit and run it again for a fuller review.',
  BUDGET_EXCEEDED: 'The token budget ran out before the review finished. Raise the budget and run it again for a fuller review.',
  FAILED: 'The review failed.',
};

function StatusBadge({ status }) {
  const s = RUN_STATUS[status] ?? { label: status, tone: undefined };
  return (
    <Badge tone={s.tone} dot={s.tone === 'info' || s.tone === 'ok'}>
      {s.label}
    </Badge>
  );
}

function ReviewForm({ onStart, running }) {
  const { selectedRepo } = useWorkspace();
  const { isLive, starting, startError } = useReview();
  const [prNumber, setPrNumber] = useState(isLive ? '' : '214');
  const [goal, setGoal] = useState('Review for security, correctness and missing tests.');
  const [maxSteps, setMaxSteps] = useState(8);
  const [budget, setBudget] = useState(80000);
  const pr = Number(prNumber);
  const prValid = prNumber !== '' && Number.isInteger(pr) && pr > 0 && pr <= 999_999_999;
  const ready = selectedRepo?.status === 'READY';

  return (
    <form
      className="panel"
      onSubmit={(e) => {
        e.preventDefault();
        if (prValid && ready && goal.trim() && !starting) {
          onStart({ repoId: selectedRepo.id, repoFullName: selectedRepo.fullName, prNumber: pr, goal: goal.trim(), maxSteps, maxTokens: budget });
        }
      }}
    >
      <div className="panel-head">
        <h2 className="panel-title">New review</h2>
        {!isLive && <DemoFlag>Simulated</DemoFlag>}
      </div>
      <div className="panel-body flex flex-col gap-4">
        <RepoSelect />
        {selectedRepo && !ready && <span className="field-error -mt-2">Only indexed repositories can be reviewed. Index it from Repositories first.</span>}
        <div className="field">
          <label htmlFor="pr-number" className="field-label">
            Pull request
          </label>
          <div className="input-group">
            <GitPullRequest size={14} />
            <input
              id="pr-number"
              className="input mono"
              inputMode="numeric"
              value={prNumber}
              aria-invalid={prNumber !== '' && !prValid}
              onChange={(e) => setPrNumber(e.target.value.replace(/[^\d]/g, ''))}
              placeholder="214"
            />
          </div>
          {!prValid && <span className="field-error">Enter the pull request number.</span>}
        </div>
        <div className="field">
          <label htmlFor="goal" className="field-label">
            Focus
          </label>
          <textarea id="goal" className="textarea" rows={3} maxLength={500} value={goal} onChange={(e) => setGoal(e.target.value)} />
          <span className="field-hint">Tell the reviewer what matters for this change.</span>
        </div>
        <div className="field">
          <div className="flex justify-between">
            <label htmlFor="steps" className="field-label">
              Step limit
            </label>
            <span className="mono text-xs text-ink-2">{maxSteps}</span>
          </div>
          <input id="steps" type="range" min={1} max={15} value={maxSteps} onChange={(e) => setMaxSteps(Number(e.target.value))} className="w-full accent-[var(--blue-500)]" />
        </div>
        <div className="field">
          <label htmlFor="budget" className="field-label">
            Token budget
          </label>
          <select id="budget" className="select" value={budget} onChange={(e) => setBudget(Number(e.target.value))}>
            {BUDGETS.map((b) => (
              <option key={b.value} value={b.value}>
                {b.label}
              </option>
            ))}
          </select>
        </div>
        {startError && (
          <InlineError
            error={{
              ...startError,
              message: startError.fieldErrors ? Object.values(startError.fieldErrors).join(' ') || startError.message : startError.message,
            }}
          />
        )}
        <Button type="submit" variant="primary" disabled={!prValid || !ready || running || !goal.trim()} loading={starting}>
          <Play size={14} /> Start review
        </Button>
        <p className="text-xs text-ink-3 leading-relaxed">The reviewer only reads. Anything it wants to post to GitHub is saved as a proposal and waits for your approval.</p>
      </div>
    </form>
  );
}

function DraftActions() {
  const { actions, draftActions } = useReview();
  const navigate = useNavigate();
  const [goal, setGoal] = useState('Post the critical and high findings as a pull request comment.');
  const busy = actions.status === 'starting' || actions.status === 'running';

  return (
    <section className="panel enter-rise" aria-label="Draft GitHub actions">
      <div className="panel-head">
        <h2 className="panel-title">Propose GitHub actions</h2>
        <Badge outline>Approval required</Badge>
      </div>
      <div className="panel-body flex flex-col gap-3">
        <p className="text-[13px] text-ink-2">
          The agent can draft a pull request comment or an issue from this review. Drafts are saved as proposals and wait on the Approvals page;
          nothing is posted to GitHub unless you approve one there.
        </p>
        {actions.status === 'settled' ? (
          <div className="gate gate--info items-center flex-wrap">
            <ShieldCheck size={18} className="text-accent flex-none" />
            <p className="flex-1 min-w-[220px] text-ink-2 text-[13px]">
              {actions.proposals == null
                ? 'Drafting finished. Open Approvals to see what was proposed.'
                : actions.proposals === 0
                  ? 'Drafting finished without a proposal.'
                  : `${pluralize(actions.proposals, 'proposal')} drafted. Nothing is posted until you approve.`}
              <span className="block text-xs text-ink-3 mt-0.5">Drafting run status: {RUN_STATUS[actions.run?.status]?.label ?? actions.run?.status}</span>
            </p>
            <Button size="sm" onClick={() => navigate('/approvals')}>
              Review proposed actions
            </Button>
          </div>
        ) : (
          <>
            <textarea className="textarea" rows={2} maxLength={500} value={goal} onChange={(e) => setGoal(e.target.value)} aria-label="What to draft" disabled={busy} />
            {actions.error && <InlineError error={actions.error} />}
            <div className="flex items-center justify-end gap-2">
              {busy && <span className="mr-auto text-xs text-ink-3">Drafting…</span>}
              <Button onClick={() => draftActions(goal.trim())} disabled={!goal.trim() || busy} loading={busy}>
                <SquarePen size={14} /> Draft proposals
              </Button>
            </div>
          </>
        )}
      </div>
    </section>
  );
}

export default function ReviewPage() {
  const { isLive, run, start, cancel, canCancel, reset, pollError } = useReview();
  const navigate = useNavigate();
  const [filter, setFilter] = useState('ALL');
  const live = isActiveRun(run.status);
  const findings = run.result?.findings ?? [];
  const finished = run.status !== 'IDLE' && !live;
  const done = run.status === 'IDLE' ? 0 : run.steps.filter((s) => s.state === 'done' || s.state === 'failed').length;
  const total = run.maxSteps || run.steps?.length || 1;
  const validation = run.result?.validation;

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1 className="page-title">PR Review</h1>
          <p className="page-lede">An agent reads the diff, opens the files it needs and reports validated findings with exact locations.</p>
        </div>
      </div>

      <div className="review">
        <div className="review-config">
          <ReviewForm onStart={start} running={live} />
        </div>

        <div className="flex flex-col gap-5 min-w-0">
          {run.status === 'IDLE' ? (
            <div className="panel">
              <EmptyState icon={GitPullRequest} title="No review running">
                Pick a repository and a pull request number, then start a review. Progress, findings and suggested fixes appear here.
                {isLive ? ' Past runs are not listed: CodeSentinel has no run-history endpoint yet, so a run is shown only in the tab that started it.' : ''}
              </EmptyState>
            </div>
          ) : (
            <>
              <section className="panel enter-rise" aria-label="Review run">
                <div className="run-head">
                  <span className="run-pr">
                    <GitPullRequest size={18} />
                  </span>
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2 flex-wrap">
                      <h2 className="run-title">
                        #{run.prNumber} {run.meta?.prTitle ?? ''}
                      </h2>
                      <StatusBadge status={run.status} />
                    </div>
                    <div className="run-sub">
                      {run.meta ? (
                        <>
                          <span className="inline-flex items-center gap-1 mono">
                            <GitBranch size={12} /> {run.meta.headBranch} → {run.meta.baseBranch}
                          </span>
                          <span>{pluralize(run.meta.changedFiles, 'file')} changed</span>
                          <span className="mono">
                            <span className="text-ok">+{run.meta.additions}</span> <span className="text-danger">−{run.meta.deletions}</span>
                          </span>
                        </>
                      ) : (
                        <>
                          {run.repoFullName && <span className="mono">{run.repoFullName}</span>}
                          {run.id && (
                            <span className="mono" title={run.id}>
                              run {String(run.id).slice(0, 8)}
                            </span>
                          )}
                          {run.createdAt && <span>started {timeAgo(run.createdAt)}</span>}
                        </>
                      )}
                    </div>
                  </div>
                  {live && canCancel ? (
                    <Button size="sm" onClick={cancel}>
                      <CircleStop size={14} /> Cancel
                    </Button>
                  ) : finished ? (
                    <Button variant="ghost" size="sm" onClick={reset} title={isLive ? 'Hide this run here. It stays recorded on the server.' : undefined}>
                      <RotateCcw size={14} /> Clear
                    </Button>
                  ) : null}
                </div>
                {run.goal && !run.meta && <p className="px-5 pb-3 text-[13px] text-ink-2">{run.goal}</p>}
                <div className="px-5 pb-3">
                  <div className="flex justify-between text-xs text-ink-3 mb-2">
                    <span>
                      {isLive ? `${pluralize(run.stepsUsed ?? 0, 'step')} of up to ${total}` : `Step ${Math.min(done + (live ? 1 : 0), total)} of ${total}`}
                    </span>
                    {finished && (run.model || run.totalTokens != null) && (
                      <span className="mono">
                        {run.model}
                        {run.model && run.totalTokens != null ? ' · ' : ''}
                        {run.totalTokens != null ? `${formatNumber(run.totalTokens)} tokens` : ''}
                      </span>
                    )}
                  </div>
                  <Progress
                    value={finished ? 100 : (done / total) * 100}
                    indeterminate={run.status === 'QUEUED'}
                    label="Review progress"
                  />
                </div>
                <RunTimeline steps={run.steps} />
                {isLive && live && canCancel && (
                  <p className="px-5 pb-4 -mt-2 text-xs text-ink-3">Cancel stops the run before its next step; nothing it already posted to GitHub is undone.</p>
                )}
                {pollError && <InlineError error={pollError} className="mx-5 mb-4" />}
              </section>

              {END_NOTE[run.status] && (
                <div className="gate text-[13px] enter-rise" role="status">
                  <CircleAlert size={16} className="text-warn flex-none mt-0.5" />
                  <span className="text-ink-2">
                    {END_NOTE[run.status]}
                    {run.errorCode ? <span className="mono text-ink-3"> · {run.errorCode}</span> : null}
                  </span>
                </div>
              )}

              {finished && run.result && (
                <>
                  <section className="panel enter-rise" aria-label="Summary">
                    <div className="panel-head">
                      <h2 className="panel-title">Summary</h2>
                      <div className="flex flex-wrap gap-1.5 justify-end">
                        {run.taintLabels?.map((t) => (
                          <Badge key={t} tone={t === 'INJECTION_SUSPECTED' ? 'warn' : 'teal'} title={`${t}: the run's model saw repository content, which is treated as untrusted`}>
                            {REVIEW_TAINT_TEXT[t] ?? t}
                          </Badge>
                        ))}
                      </div>
                    </div>
                    <div className="panel-body flex flex-col gap-5">
                      {run.result.summary ? (
                        <p className="text-ink-2 leading-relaxed whitespace-pre-line">{run.result.summary}</p>
                      ) : (
                        <p className="text-ink-3 text-[13px] inline-flex items-center gap-1.5">
                          <FileText size={14} /> No summary was returned.
                        </p>
                      )}
                      <SeverityBreakdown findings={findings} />
                    </div>
                    {validation && (
                      <dl className="validation">
                        <div>
                          <dt>Findings proposed</dt>
                          <dd>{validation.received}</dd>
                        </div>
                        <div>
                          <dt>Kept after validation</dt>
                          <dd className="text-ok">{validation.accepted}</dd>
                        </div>
                        <div>
                          <dt>Rejected</dt>
                          <dd title={Object.entries(validation.rejected).map(([k, v]) => `${v} ${k}`).join(', ')}>
                            {validation.received - validation.accepted}
                            <span className="block mt-1 text-[11.5px] font-normal text-ink-3">
                              {Object.entries(validation.rejected)
                                .map(([k, v]) => `${v} ${k.toLowerCase().replaceAll('_', ' ')}`)
                                .join(' · ')}
                            </span>
                          </dd>
                        </div>
                      </dl>
                    )}
                  </section>

                  <section aria-label="Findings" className="enter-rise">
                    <div className="flex items-center justify-between gap-3 flex-wrap mb-4">
                      <h2 className="text-[15px] font-semibold">Findings</h2>
                      <Segmented
                        label="Filter by severity"
                        value={filter}
                        onChange={setFilter}
                        options={[{ value: 'ALL', label: 'All' }, ...SEVERITIES.map((s) => ({ value: s.key, label: s.label }))]}
                      />
                    </div>
                    {findings.length === 0 && <p className="text-ink-3 text-sm py-6 text-center">No validated findings in this review.</p>}
                    <FindingGroups findings={findings} filter={filter} />
                    {findings.length > 0 && filter !== 'ALL' && !findings.some((f) => f.severity === filter) && (
                      <p className="text-ink-3 text-sm py-6 text-center">No {filter.toLowerCase()} findings in this review.</p>
                    )}
                  </section>

                  {isLive ? (
                    run.status === 'COMPLETED' && <DraftActions />
                  ) : (
                    <div className="gate gate--info items-center flex-wrap">
                      <ShieldCheck size={18} className="text-accent flex-none" />
                      <p className="flex-1 min-w-[220px] text-ink-2 text-[13px]">
                        Two GitHub actions were drafted from this review. They are not posted until you approve them.
                      </p>
                      <Button size="sm" onClick={() => navigate('/approvals')}>
                        Review proposed actions
                      </Button>
                    </div>
                  )}
                </>
              )}
            </>
          )}
        </div>
      </div>
    </div>
  );
}
