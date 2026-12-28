import { useCountUp } from '../../hooks/useCountUp';
import { formatNumber } from '../../lib/format';

const cx = (...parts) => parts.filter(Boolean).join(' ');

export function Badge({ tone, dot = false, mono = false, outline = false, className, children, ...rest }) {
  return (
    <span className={cx('badge', tone && `badge--${tone}`, dot && 'badge--dot', mono && 'badge--mono', outline && 'badge--outline', className)} {...rest}>
      {children}
    </span>
  );
}

/** Marks a surface whose numbers are generated, so nobody mistakes them for production data. */
export function DemoFlag({ children = 'Sample data', title = 'Made up in your browser. Nothing here is sent to GitHub or CodeSentinel.' }) {
  return (
    <span className="demo-flag" title={title}>
      {children}
    </span>
  );
}

/** Smallest visible width (percent) of a bar whose value is above zero but would round to nothing. */
const MIN_VISIBLE = 2;

/** Bar width in percent: 0 for 0 (or no value), a minimal visible sliver for a tiny non-zero value, at most 100. */
function progressWidth(value) {
  const v = Number.isFinite(value) ? Math.min(100, value) : 0;
  return v <= 0 ? 0 : Math.max(MIN_VISIBLE, v);
}

/** aria-valuenow: the real value (0..100); one decimal below 1 so a tiny value is not announced as 0. */
function ariaValue(value) {
  const v = Number.isFinite(value) ? Math.max(0, Math.min(100, value)) : 0;
  return v > 0 && v < 1 ? Number(v.toFixed(1)) : Math.round(v);
}

export function Progress({ value, indeterminate = false, label, className }) {
  return (
    <div
      className={cx('progress', indeterminate && 'progress--indeterminate', className)}
      role="progressbar"
      aria-label={label}
      aria-valuemin={0}
      aria-valuemax={100}
      aria-valuenow={indeterminate ? undefined : ariaValue(value)}
    >
      {/* Phase L3: 0 is an empty bar (it used to show a 2% sliver) */}
      <div className="progress-fill" style={{ width: `${indeterminate ? Math.max(MIN_VISIBLE, Math.min(100, value ?? 0)) : progressWidth(value)}%` }} />
    </div>
  );
}

export function Skeleton({ width = '100%', height = 12, radius, className, style }) {
  return <span className={cx('skeleton', className)} style={{ display: 'block', width, height, borderRadius: radius, ...style }} aria-hidden="true" />;
}

export function AnimatedNumber({ value, format = formatNumber, className }) {
  const shown = useCountUp(value);
  return <span className={cx('tabular', className)}>{format(Number.isInteger(value) ? Math.round(shown) : shown)}</span>;
}

export function EmptyState({ icon: Icon, title, children, action }) {
  return (
    <div className="empty">
      {Icon && (
        <div className="empty-icon">
          <Icon size={20} />
        </div>
      )}
      <h3>{title}</h3>
      {children && <p>{children}</p>}
      {action && <div className="mt-3">{action}</div>}
    </div>
  );
}

export function Switch({ checked, onChange, label, id }) {
  return (
    <button type="button" id={id} role="switch" aria-checked={checked} aria-label={label} className="switch" onClick={() => onChange(!checked)} />
  );
}

/** Animates open/closed height without measuring, using a 0fr -> 1fr grid row. */
export function Reveal({ open, children, id }) {
  return (
    <div id={id} className={cx('reveal', open && 'is-open')} aria-hidden={!open}>
      <div>{children}</div>
    </div>
  );
}
