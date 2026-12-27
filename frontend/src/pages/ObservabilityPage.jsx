import { Activity, Coins, Database, Gauge, Timer } from 'lucide-react';
import { LineChart, Legend, BarList, Sparkline } from '../components/charts/Charts';
import { AnimatedNumber, Badge, DemoFlag } from '../components/ui/Indicators';
import { answersByRoute, costByModel, costTrend, errorSummary, hourLabels, latency, mcpTools, requestVolume, tokensByOperation } from '../data/metrics';
import { formatCompact, formatNumber, formatUsd } from '../lib/format';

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

export default function ObservabilityPage() {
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
          <p className="page-lede">
            Traffic, latency, answer routing, model usage and MCP activity. The live versions of these panels are in Grafana, which reads
            Prometheus on the management port; this page never contacts that port.
          </p>
        </div>
        <DemoFlag title="Every value on this page is generated in the browser for layout purposes" />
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
                  <AnimatedNumber value={k.value} format={k.format} />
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
                    <td className="num mono">{formatCompact(t.input)}</td>
                    <td className="num mono">{t.output ? formatCompact(t.output) : '—'}</td>
                    <td className="num mono">{(((t.input + t.output) / tokens) * 100).toFixed(1)}%</td>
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
                    <td className="num mono">{t.ok + t.denied + t.error}</td>
                    <td className="num mono">{t.denied || '—'}</td>
                    <td className={`num mono ${t.error ? 'text-danger' : ''}`}>{t.error || '—'}</td>
                    <td className="num mono">{t.p95} ms</td>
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
                  <td className="num mono">{e.count}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
