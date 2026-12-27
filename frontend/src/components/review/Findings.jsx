import { useState } from 'react';
import { ChevronDown, FileCode2, Lightbulb } from 'lucide-react';
import { splitPath } from '../../lib/format';
import { CodeBlock } from '../code/CodeBlock';
import { Reveal } from '../ui/Indicators';

export const SEVERITIES = [
  { key: 'CRITICAL', label: 'Critical', color: 'var(--sev-critical)', risk: 'Blocks merge' },
  { key: 'HIGH', label: 'High', color: 'var(--sev-high)', risk: 'Fix before merge' },
  { key: 'MEDIUM', label: 'Medium', color: 'var(--sev-medium)', risk: 'Should fix' },
  { key: 'LOW', label: 'Low', color: 'var(--sev-low)', risk: 'Consider' },
];

export function SeverityTag({ severity }) {
  return <span className={`sev sev--${severity.toLowerCase()}`}>{severity.toLowerCase()}</span>;
}

export function SeverityBreakdown({ findings }) {
  const counts = SEVERITIES.map((s) => ({ ...s, n: findings.filter((f) => f.severity === s.key).length }));
  return (
    <div>
      <div className="sev-bar" role="img" aria-label={counts.map((c) => `${c.n} ${c.label}`).join(', ')}>
        {counts.map((c) => (c.n ? <span key={c.key} style={{ flexGrow: c.n, background: c.color }} /> : null))}
      </div>
      <div className="sev-legend">
        {counts.map((c) => (
          <span key={c.key}>
            <i style={{ background: c.color }} />
            {c.n} {c.label.toLowerCase()}
          </span>
        ))}
      </div>
    </div>
  );
}

function FindingCard({ finding, defaultOpen }) {
  const [open, setOpen] = useState(defaultOpen);
  const { dir, file } = splitPath(finding.file);
  const sev = finding.severity.toLowerCase();

  return (
    <article className="finding" style={{ '--sev': `var(--sev-${sev})` }}>
      <button type="button" className="finding-toggle" aria-expanded={open} onClick={() => setOpen((v) => !v)}>
        <span className="min-w-0">
          <span className="finding-title">{finding.title}</span>
          <span className="finding-loc">
            <FileCode2 size={12} aria-hidden="true" />
            <span>
              <span className="opacity-70">{dir}</span>
              <span className="text-ink-2">{file}</span>
              {finding.line != null ? <span className="text-ink-2">:{finding.line}</span> : <span> (whole file)</span>}
            </span>
          </span>
        </span>
        <span className="flex items-center gap-2 self-start">
          <SeverityTag severity={finding.severity} />
          <ChevronDown size={15} className={`text-ink-3 transition-transform duration-200 ${open ? 'rotate-180' : ''}`} aria-hidden="true" />
        </span>
      </button>
      <Reveal open={open}>
        <div className="finding-body">
          <div>
            <div className="finding-label">Why it matters</div>
            <p>{finding.explanation}</p>
          </div>
          {finding.suggestion && (
            <div>
              <div className="finding-label inline-flex items-center gap-1.5">
                <Lightbulb size={12} /> Suggested change
              </div>
              <CodeBlock code={finding.suggestion} path={finding.file} startLine={finding.line ?? 1} numbered={finding.line != null} />
            </div>
          )}
        </div>
      </Reveal>
    </article>
  );
}

/** Findings grouped by severity, most severe first; the critical and high ones start expanded. */
export function FindingGroups({ findings, filter }) {
  return SEVERITIES.filter((s) => filter === 'ALL' || filter === s.key).map((s) => {
    const group = findings.filter((f) => f.severity === s.key);
    if (!group.length) return null;
    return (
      <section key={s.key} className="finding-group" aria-label={`${s.label} findings`}>
        <div className="finding-group-head">
          <SeverityTag severity={s.key} />
          <span>
            {group.length} · {s.risk}
          </span>
        </div>
        {group.map((f, i) => (
          <FindingCard key={`${f.file}:${f.line}:${i}`} finding={f} defaultOpen={s.key === 'CRITICAL' || s.key === 'HIGH'} />
        ))}
      </section>
    );
  });
}
