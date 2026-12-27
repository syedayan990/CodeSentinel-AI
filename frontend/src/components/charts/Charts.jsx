import { useLayoutEffect, useMemo, useRef, useState } from 'react';

function useWidth() {
  const ref = useRef(null);
  const [width, setWidth] = useState(0);
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el) return undefined;
    const observer = new ResizeObserver(([entry]) => setWidth(Math.floor(entry.contentRect.width)));
    observer.observe(el);
    setWidth(el.clientWidth);
    return () => observer.disconnect();
  }, []);
  return [ref, width];
}

function niceMax(value) {
  if (value <= 0) return 1;
  const exp = 10 ** Math.floor(Math.log10(value));
  const n = value / exp;
  return (n <= 1 ? 1 : n <= 2 ? 2 : n <= 2.5 ? 2.5 : n <= 5 ? 5 : 10) * exp;
}

function linePath(points) {
  return points.map(([x, y], i) => `${i ? 'L' : 'M'}${x.toFixed(1)},${y.toFixed(1)}`).join('');
}

/**
 * Time-series chart. series: [{ key, label, color, values: number[], area?: boolean }]
 * Hovering shows every series at that point. Drawn at the container's real pixel width, so text and
 * strokes never stretch.
 */
export function LineChart({ series, labels, height = 200, format = (v) => v, unit = '' }) {
  const [ref, width] = useWidth();
  const [hover, setHover] = useState(null);
  const pad = { top: 10, right: 8, bottom: 22, left: 40 };
  const n = labels.length;
  const max = useMemo(() => niceMax(Math.max(...series.flatMap((s) => s.values))), [series]);
  const innerW = Math.max(0, width - pad.left - pad.right);
  const innerH = height - pad.top - pad.bottom;
  const x = (i) => pad.left + (n === 1 ? 0 : (i / (n - 1)) * innerW);
  const y = (v) => pad.top + innerH - (v / max) * innerH;
  const ticks = [0, 0.25, 0.5, 0.75, 1].map((t) => t * max);

  const onMove = (event) => {
    const box = event.currentTarget.getBoundingClientRect();
    const i = Math.round(((event.clientX - box.left - pad.left) / innerW) * (n - 1));
    setHover(Math.max(0, Math.min(n - 1, i)));
  };

  return (
    <div ref={ref} className="chart" style={{ height }}>
      {width > 0 && (
        <svg width={width} height={height} onMouseMove={onMove} onMouseLeave={() => setHover(null)} role="img" aria-label={series.map((s) => s.label).join(', ')}>
          <defs>
            {series.map((s) => (
              <linearGradient key={s.key} id={`fill-${s.key}`} x1="0" x2="0" y1="0" y2="1">
                <stop offset="0" stopColor={s.color} stopOpacity="0.22" />
                <stop offset="1" stopColor={s.color} stopOpacity="0" />
              </linearGradient>
            ))}
          </defs>
          <g className="chart-grid">
            {ticks.map((t) => (
              <line key={t} x1={pad.left} x2={width - pad.right} y1={y(t)} y2={y(t)} />
            ))}
          </g>
          <g className="chart-axis">
            {ticks.map((t) => (
              <text key={t} x={pad.left - 8} y={y(t) + 3.5} textAnchor="end">
                {format(t)}
              </text>
            ))}
            {labels.map((label, i) =>
              i % Math.ceil(n / Math.max(2, Math.floor(innerW / 70))) === 0 ? (
                <text key={label + i} x={x(i)} y={height - 5} textAnchor="middle">
                  {label}
                </text>
              ) : null,
            )}
          </g>
          {series.map((s) => {
            const pts = s.values.map((v, i) => [x(i), y(v)]);
            return (
              <g key={s.key}>
                {s.area && <path className="chart-area" d={`${linePath(pts)}L${x(n - 1)},${y(0)}L${x(0)},${y(0)}Z`} fill={`url(#fill-${s.key})`} />}
                <path className="chart-line" d={linePath(pts)} stroke={s.color} pathLength={1} style={{ '--len': 1 }} />
              </g>
            );
          })}
          {hover != null && (
            <g>
              <line className="chart-cursor" x1={x(hover)} x2={x(hover)} y1={pad.top} y2={pad.top + innerH} />
              {series.map((s) => (
                <circle key={s.key} cx={x(hover)} cy={y(s.values[hover])} r={3.5} fill="var(--bg)" stroke={s.color} strokeWidth={2} />
              ))}
            </g>
          )}
        </svg>
      )}
      {hover != null && (
        <div className="chart-tip" style={{ left: Math.min(Math.max(x(hover), 80), width - 80) }}>
          <div className="text-ink-3 mb-1 mono">{labels[hover]}</div>
          {series.map((s) => (
            <div key={s.key} className="chart-tip-row">
              <span>
                <i className="swatch" style={{ background: s.color }} />
                {s.label}
              </span>
              <span className="mono">
                {format(s.values[hover])}
                {unit}
              </span>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

export function Legend({ items }) {
  return (
    <div className="legend">
      {items.map((s) => (
        <span key={s.label}>
          <i className="swatch" style={{ background: s.color }} />
          {s.label}
        </span>
      ))}
    </div>
  );
}

/** Ranked horizontal bars. items: [{ label, value, color, hint? }] */
export function BarList({ items, format = (v) => v }) {
  const max = Math.max(...items.map((i) => i.value), 1);
  return (
    <div className="bar-list">
      {items.map((item, i) => (
        <div key={item.label}>
          <div className="bar-row-head">
            <span className="text-ink-2 truncate">{item.label}</span>
            <span className="mono tabular">{format(item.value)}</span>
          </div>
          <div className="bar-track">
            <div className="bar-fill" style={{ width: `${(item.value / max) * 100}%`, background: item.color, animationDelay: `${i * 60}ms` }} />
          </div>
        </div>
      ))}
    </div>
  );
}

export function Sparkline({ values, color = 'var(--blue-400)', width = 96, height = 28 }) {
  const max = Math.max(...values);
  const min = Math.min(...values);
  const pts = values.map((v, i) => [(i / (values.length - 1)) * width, height - 2 - ((v - min) / (max - min || 1)) * (height - 4)]);
  return (
    <svg className="sparkline" width={width} height={height} aria-hidden="true">
      <path d={linePath(pts)} stroke={color} />
    </svg>
  );
}
