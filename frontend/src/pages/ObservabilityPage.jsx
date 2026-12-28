import { Activity, Coins, Database, Gauge, Info, Timer } from 'lucide-react';
import { LineChart, Legend, BarList, Sparkline } from '../components/charts/Charts';
import { Badge, DemoFlag } from '../components/ui/Indicators';
import { answersByRoute, costByModel, costTrend, errorSummary, hourLabels, latency, mcpTools, requestVolume, tokensByOperation } from '../data/metrics';
import { formatCompact, formatNumber, formatUsd } from '../lib/format';
import { useEffect, useState } from 'react';
import { useAuth } from '../context/AuthContext';
import { getObservability } from '../services/codesentinelApi';
import { InlineError, LoadState } from '../components/ui/LoadState';
import { Segmented } from '../components/ui/SlidingTabs';
import { HoverCard } from '../components/ui/Tooltip';
import { Link } from 'react-router-dom';

const sum = (arr) => arr.reduce((a, b) => a + b, 0);

function Panel({ title, sub, children, aside }) {
  return (
    <section className="panel">
      <div className="panel-head">
        <div>
          <h2 className="panel-title">{title}</h2>
          {sub && <div className="panel-sub mt-0.5">{sub}</div>}
        </div>
        {aside}
      </div>
      <div className="panel-body">{children}</div>
    </section>
  );
}

/**
 * Phase L: live mode shows the signed-in user's own numbers (GET /api/me/observability); demo mode keeps the generated
 * dashboard below, unchanged.
 */
export default function ObservabilityPage() {
  const { mode } = useAuth();
  return mode === 'session' ? <LiveObservability /> : <DemoObservability />;
}

function DemoObservability() {
  const totalRequests = sum(requestVolume.map((d) => d.ok + d.clientErr + d.serverErr));
  const serverErrors = sum(requestVolume.map((d) => d.serverErr));
  const p95Now = latency[latency.length - 1].p95;
  const answers = sum(answersByRoute.map((r) => r.value));
  const cached = sum(answersByRoute.filter((r) => r.route.includes('cache')).map((r) => r.value));
  const tokens = sum(tokensByOperation.map((t) => t.input + t.output));
  const cost = sum(costByModel.map((c) => c.value));

  const kpis = [
    { icon: Activity, label: 'Requests, 24h', value: totalRequests, format: formatNumber, spark: requestVolume.map((d) => d.ok), foot: `${serverErrors} server errors` },
    { icon: Timer, label: 'p95 latency', value: p95Now, format: (v) => `${Math.round(v)}`, unit: 'ms', spark: latency.map((d) => d.p95), foot: 'all API routes' },
    { icon: Database, label: 'Cache hit rate', value: (cached / answers) * 100, format: (v) => v.toFixed(1), unit: '%', foot: `${formatNumber(cached)} of ${formatNumber(answers)} answers` },
    { icon: Gauge, label: 'LLM tokens, 24h', value: tokens, format: formatCompact, foot: 'input + output' },
    { icon: Coins, label: 'Estimated cost', value: cost, format: (v) => formatUsd(v), spark: costTrend, foot: 'since app start' },
  ];

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1 className="page-title">Observability</h1>
          <p className="page-lede">A sample dashboard. In a real deployment, traffic, latency and cost for the whole service are in Grafana.</p>
        </div>
        <DemoFlag title="Every number on this page is made up in your browser. Nothing is sent to GitHub or CodeSentinel." />
      </div>

      <section className="panel mb-5" aria-label="Key figures">
        <div className="stat-strip stat-strip--5">
          {kpis.map((k) => (
            <div key={k.label} className="stat">
              <div className="stat-label">
                <k.icon size={13} aria-hidden="true" />
                {k.label}
              </div>
              <div className="stat-row">
                <div className="stat-value">
                  {k.format(k.value)}
                  {k.unit && <small>{k.unit}</small>}
                </div>
                {k.spark && <Sparkline values={k.spark} width={72} height={24} />}
              </div>
              <div className="stat-foot">{k.foot}</div>
            </div>
          ))}
        </div>
      </section>

      <div className="grid gap-5 @4xl/content:grid-cols-2">
        <Panel title="Request volume" sub="Requests per hour by outcome" aside={<Legend items={[{ label: '2xx–3xx', color: 'var(--blue-400)' }, { label: '4xx', color: 'var(--warn)' }, { label: '5xx', color: 'var(--danger)' }]} />}>
          <LineChart
            labels={hourLabels}
            series={[
              { key: 'ok', label: '2xx–3xx', color: 'var(--blue-400)', values: requestVolume.map((d) => d.ok), area: true },
              { key: 'c4', label: '4xx', color: 'var(--warn)', values: requestVolume.map((d) => d.clientErr) },
              { key: 'c5', label: '5xx', color: 'var(--danger)', values: requestVolume.map((d) => d.serverErr) },
            ]}
          />
        </Panel>

        <Panel title="Response latency" sub="Percentiles across API routes" aside={<Legend items={[{ label: 'p50', color: 'var(--teal-400)' }, { label: 'p95', color: 'var(--blue-400)' }, { label: 'p99', color: 'var(--indigo-400)' }]} />}>
          <LineChart
            labels={hourLabels}
            unit=" ms"
            format={(v) => Math.round(v)}
            series={[
              { key: 'p50', label: 'p50', color: 'var(--teal-400)', values: latency.map((d) => d.p50) },
              { key: 'p95', label: 'p95', color: 'var(--blue-400)', values: latency.map((d) => d.p95) },
              { key: 'p99', label: 'p99', color: 'var(--indigo-400)', values: latency.map((d) => d.p99) },
            ]}
          />
        </Panel>

        <Panel title="How questions were answered" sub="codesentinel_chat_answers_total by route">
          <BarList items={answersByRoute.map((r) => ({ label: r.label, value: r.value, color: r.color }))} format={formatNumber} />
          <p className="mt-4 text-xs text-ink-3">
            {Math.round(((answers - answersByRoute[0].value) / answers) * 100)}% of answers needed no model call.
          </p>
        </Panel>

        <Panel title="Estimated cost by model" sub="Provider-reported tokens × configured prices">
          <BarList items={costByModel} format={(v) => formatUsd(v, 4)} />
          <p className="mt-4 text-xs text-ink-3">Estimates, not an invoice. Cumulative since the application last started.</p>
        </Panel>

        <Panel title="Token usage by operation" sub="Input and output tokens">
          <div className="table-wrap -mx-[18px] -my-4">
            <table className="table">
              <thead>
                <tr>
                  <th>Operation</th>
                  <th className="num">Input</th>
                  <th className="num">Output</th>
                  <th className="num">Share</th>
                </tr>
              </thead>
              <tbody>
                {tokensByOperation.map((t) => (
                  <tr key={t.label}>
                    <td className="mono">{t.label}</td>
                    <td className="num">{formatCompact(t.input)}</td>
                    <td className="num">{t.output ? formatCompact(t.output) : '—'}</td>
                    <td className="num">{(((t.input + t.output) / tokens) * 100).toFixed(1)}%</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Panel>

        <Panel title="MCP tool activity" sub="RepoSage read-only tools, last 24h">
          <div className="table-wrap -mx-[18px] -my-4">
            <table className="table">
              <thead>
                <tr>
                  <th>Tool</th>
                  <th className="num">Calls</th>
                  <th className="num">Denied</th>
                  <th className="num">Errors</th>
                  <th className="num">p95</th>
                </tr>
              </thead>
              <tbody>
                {mcpTools.map((t) => (
                  <tr key={t.tool}>
                    <td className="mono">{t.tool}</td>
                    <td className="num">{t.ok + t.denied + t.error}</td>
                    <td className="num">{t.denied || '—'}</td>
                    <td className={`num ${t.error ? 'text-danger' : ''}`}>{t.error || '—'}</td>
                    <td className="num">{t.p95} ms</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Panel>
      </div>

      <section className="panel mt-5">
        <div className="panel-head">
          <div>
            <h2 className="panel-title">Errors worth a look</h2>
            <div className="panel-sub mt-0.5">Most frequent error responses, last 24h</div>
          </div>
        </div>
        <div className="table-wrap">
          <table className="table">
            <thead>
              <tr>
                <th>Status</th>
                <th>Route</th>
                <th>Likely cause</th>
                <th className="num">Count</th>
              </tr>
            </thead>
            <tbody>
              {errorSummary.map((e) => (
                <tr key={`${e.status}${e.uri}`}>
                  <td>
                    <Badge tone={e.status >= 500 ? 'danger' : 'warn'} mono>
                      {e.status}
                    </Badge>
                  </td>
                  <td className="mono text-ink-2">{e.uri}</td>
                  <td className="text-ink-2">{e.note}</td>
                  <td className="num">{e.count}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}

const DAY_OPTIONS = [
  { value: 7, label: '7 days' },
  { value: 14, label: '14 days' },
  { value: 30, label: '30 days' },
];

/** Global metrics that exist only in Prometheus / Grafana (Part 12), never per account. */
const NOT_TRACKED = [
  ['Requests and errors', 'HTTP traffic is measured for the whole service, not per account.'],
  ['Response latency', 'Latency percentiles are service-wide.'],
  ['How questions were answered', 'Answer routes (model, cache, symbol index, not found) are counted service-wide.'],
  ['Estimated cost', 'Cost is estimated in memory per server since its start, so it would not be reliable per account.'],
  ['MCP tool activity', 'RepoSage tool calls are counted service-wide.'],
  ['Daily chat tokens', 'Only today’s chat total is kept (the daily budget); earlier days are not stored.'],
];

const RUN_STATUS_COLORS = {
  COMPLETED: 'var(--ok)',
  INCOMPLETE: 'var(--warn)',
  STEP_LIMIT_REACHED: 'var(--warn)',
  BUDGET_EXCEEDED: 'var(--warn)',
  FAILED: 'var(--danger)',
  CANCELLED: 'var(--text-3)',
  QUEUED: 'var(--accent)',
  RUNNING: 'var(--accent)',
  WAITING_APPROVAL: 'var(--indigo-400)',
  EXECUTING: 'var(--indigo-400)',
};

/** Bar colours of the approval statuses (a BarList item without a colour draws an invisible bar). */
const APPROVAL_STATUS_COLORS = {
  PENDING: 'var(--accent)',
  APPROVED: 'var(--ok)',
  REJECTED: 'var(--danger)',
  EXPIRED: 'var(--text-3)',
};

const titleCase = (key) => key.charAt(0) + key.slice(1).toLowerCase().replace(/_/g, ' ');
const dayLabel = (iso) => iso.slice(5); // MM-DD of a UTC day

function LiveObservability() {
  const [days, setDays] = useState(7);
  const [state, setState] = useState({ status: 'loading', data: null, error: null });
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    getObservability(days, { signal: controller.signal })
      .then((data) => setState({ status: 'ready', data, error: null }))
      .catch((error) => {
        if (error?.name !== 'AbortError') setState({ status: 'error', data: null, error });
      });
    return () => controller.abort();
  }, [days, attempt]);

  const head = (
    <div className="page-head">
      <div>
        <h1 className="page-title">Observability</h1>
        <p className="page-lede flex items-center gap-1.5">
          What you indexed, reviewed and spent in the last {days} days.
          <HoverCard
            content={
              <>
                <span className="block">Days are UTC days, from 00:00 to 24:00 UTC.</span>
                <span className="block mt-1">Traffic, latency and cost for the whole service are in Grafana, not on this page.</span>
              </>
            }
          >
            <button type="button" className="btn btn--ghost btn--icon btn--sm" aria-label="About these numbers">
              <Info size={14} aria-hidden="true" />
            </button>
          </HoverCard>
        </p>
      </div>
      <Segmented
        label="Time range"
        options={DAY_OPTIONS}
        value={days}
        onChange={(d) => {
          setState((s) => ({ ...s, status: 'loading' }));
          setDays(d);
        }}
      />
    </div>
  );

  if (state.status === 'error') {
    return (
      <div className="page">
        {head}
        <InlineError
          error={state.error}
          onRetry={() => {
            setState({ status: 'loading', data: null, error: null });
            setAttempt((a) => a + 1);
          }}
        />
      </div>
    );
  }
  if (!state.data) {
    return (
      <div className="page">
        {head}
        <section className="panel">
          <LoadState status="loading" what="your activity" />
        </section>
      </div>
    );
  }

  const { indexing, agentRuns, approvals, today, repos } = state.data;
  const chunks = indexing.chunksReused + indexing.chunksEmbedded;
  const reuseRate = chunks ? (indexing.chunksReused / chunks) * 100 : null;
  const indexLabels = indexing.perDay.map((d) => dayLabel(d.day));
  const runLabels = agentRuns.perDay.map((d) => dayLabel(d.day));
  const runStatus = Object.entries(agentRuns.byStatus);
  const approvalStatus = Object.entries(approvals.byStatus);
  const nothing = indexing.jobs === 0 && agentRuns.total === 0 && approvalStatus.length === 0;
  const repoCount = Object.values(repos).reduce((a, b) => a + b, 0);

  const kpis = [
    { icon: Database, label: `Index jobs, ${days} days`, value: indexing.jobs, format: formatNumber, foot: `${indexing.done} done, ${indexing.failed} failed` },
    {
      icon: Gauge,
      label: 'Reused from last index',
      value: reuseRate ?? 0,
      format: (v) => (reuseRate == null ? '—' : v.toFixed(1)),
      unit: reuseRate == null ? '' : '%',
      foot: `${formatCompact(indexing.chunksReused)} of ${formatCompact(chunks)} code sections`,
      exact: `${formatNumber(indexing.chunksReused)} code sections reused, ${formatNumber(indexing.chunksEmbedded)} new or changed and embedded.`,
    },
    {
      icon: Coins,
      label: `Indexing tokens, ${days} days`,
      value: indexing.embeddingTokens,
      format: formatCompact,
      foot: 'Only new or changed code costs tokens.',
      exact: `${formatNumber(indexing.embeddingTokens)} tokens`,
    },
    { icon: Activity, label: `Agent runs, ${days} days`, value: agentRuns.total, format: formatNumber, foot: `${formatCompact(agentRuns.tokens)} tokens`, exact: `${formatNumber(agentRuns.tokens)} tokens` },
    {
      icon: Timer,
      label: 'Chat tokens today',
      value: today.chat.used ?? 0,
      format: (v) => (today.chat.used == null ? '—' : formatCompact(v)),
      foot: `of ${formatCompact(today.chat.limit)}, resets at 00:00 UTC`,
      exact: today.chat.used == null ? null : `${formatNumber(today.chat.used)} of ${formatNumber(today.chat.limit)} tokens`,
    },
  ];

  return (
    <div className="page">
      {head}

      <section className="panel mb-5" aria-label="Key figures">
        <div className="stat-strip stat-strip--5">
          {kpis.map((k) => (
            <div key={k.label} className="stat">
              <div className="stat-label">
                <k.icon size={13} aria-hidden="true" />
                {k.label}
              </div>
              <div className="stat-row">
                <HoverCard content={k.exact} disabled={!k.exact}>
                  <div className="stat-value w-fit" tabIndex={k.exact ? 0 : undefined}>
                    {k.format(k.value)}
                    {k.unit && <small>{k.unit}</small>}
                  </div>
                </HoverCard>
              </div>
              <div className="stat-foot">{k.foot}</div>
            </div>
          ))}
        </div>
      </section>

      {nothing && (
        <p className="text-sm text-ink-2 mb-5" role="status">
          Nothing in the last {days} days.{' '}
          {repoCount ? 'Index a repository or start a review and it shows up here.' : <><Link to="/repositories">Connect a repository</Link> to get started.</>}
        </p>
      )}

      <div className="grid gap-5 @4xl/content:grid-cols-2">
        <Panel
          title="Embedding work per day"
          sub="Code sections reused and newly embedded, per UTC day"
          aside={<Legend items={[{ label: 'Reused', color: 'var(--teal-400)' }, { label: 'Embedded', color: 'var(--blue-400)' }]} />}
        >
          <LineChart
            labels={indexLabels}
            series={[
              { key: 'reused', label: 'Reused', color: 'var(--teal-400)', values: indexing.perDay.map((d) => d.chunksReused), area: true },
              { key: 'embedded', label: 'Embedded', color: 'var(--blue-400)', values: indexing.perDay.map((d) => d.chunksEmbedded) },
            ]}
          />
          <p className="mt-3 text-xs text-ink-3">
            {formatNumber(indexing.skippedFiles)} files skipped by the file limit, {formatNumber(indexing.skippedBinary)} binary files skipped.
          </p>
        </Panel>

        <Panel title="Agent runs per day" sub="Tokens used by agent runs, per UTC day" aside={<Legend items={[{ label: 'Tokens', color: 'var(--indigo-400)' }]} />}>
          <LineChart
            labels={runLabels}
            format={formatCompact}
            series={[{ key: 'tokens', label: 'Tokens', color: 'var(--indigo-400)', values: agentRuns.perDay.map((d) => d.tokens), area: true }]}
          />
          <p className="mt-3 text-xs text-ink-3">{formatNumber(agentRuns.total)} runs in this range.</p>
        </Panel>

        <Panel title="Agent runs by outcome" sub={`Last ${days} UTC days`}>
          {runStatus.length ? (
            <BarList
              items={runStatus.map(([status, n]) => ({ label: titleCase(status), value: n, color: RUN_STATUS_COLORS[status] ?? 'var(--blue-400)' }))}
              format={formatNumber}
            />
          ) : (
            <p className="text-sm text-ink-3">No agent runs in this range.</p>
          )}
        </Panel>

        <Panel title="Tokens by operation" sub={`Totals, last ${days} UTC days (today for chat)`}>
          <div className="table-wrap -mx-[18px] -my-4">
            <table className="table">
              <thead>
                <tr>
                  <th>Operation</th>
                  <th className="num">Tokens</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td>chat (today)</td>
                  <td className="num">{today.chat.used == null ? '—' : formatCompact(today.chat.used)}</td>
                </tr>
                <tr>
                  <td>agent runs</td>
                  <td className="num">{formatCompact(agentRuns.tokens)}</td>
                </tr>
                <tr>
                  <td>embedding</td>
                  <td className="num">{formatCompact(indexing.embeddingTokens)}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </Panel>

        <Panel title="Approvals" sub={`Proposed GitHub actions, last ${days} UTC days`}>
          {approvalStatus.length ? (
            <BarList
              items={approvalStatus.map(([status, n]) => ({ label: titleCase(status), value: n, color: APPROVAL_STATUS_COLORS[status] ?? 'var(--indigo-400)' }))}
              format={formatNumber}
            />
          ) : (
            <p className="text-sm text-ink-3">No approvals in this range.</p>
          )}
          {Object.keys(approvals.executions).length > 0 && (
            <p className="mt-3 text-xs text-ink-3">
              Posted to GitHub: {formatNumber(approvals.executions.DONE ?? 0)}, failed: {formatNumber(approvals.executions.FAILED ?? 0)}
            </p>
          )}
        </Panel>

        <Panel title="Not tracked per user" sub="Tracked for the whole service in Grafana, not per account">
          <ul className="flex flex-col gap-3 text-[13px]">
            {NOT_TRACKED.map(([title, why]) => (
              <li key={title}>
                <span className="block text-ink">{title}</span>
                <span className="block text-ink-3">{why}</span>
              </li>
            ))}
          </ul>
        </Panel>
      </div>
    </div>
  );
}
