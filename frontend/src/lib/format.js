const rtf = new Intl.RelativeTimeFormat('en', { numeric: 'auto', style: 'short' });

export function timeAgo(iso) {
  if (!iso) return '';
  const seconds = Math.round((new Date(iso).getTime() - Date.now()) / 1000);
  const abs = Math.abs(seconds);
  if (abs < 45) return seconds <= 0 ? 'just now' : 'in a moment';
  if (abs < 3600) return rtf.format(Math.round(seconds / 60), 'minute');
  if (abs < 86400) return rtf.format(Math.round(seconds / 3600), 'hour');
  return rtf.format(Math.round(seconds / 86400), 'day');
}

export function dateTime(iso) {
  if (!iso) return '';
  return new Date(iso).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
}

/** "1h 12m", "4m 05s", "38s" */
export function remaining(ms) {
  if (ms <= 0) return 'expired';
  const total = Math.floor(ms / 1000);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h) return `${h}h ${String(m).padStart(2, '0')}m`;
  if (m) return `${m}m ${String(s).padStart(2, '0')}s`;
  return `${s}s`;
}

export const shortSha = (sha) => (sha ? sha.slice(0, 7) : '');

export function splitRepo(fullName) {
  const [owner, ...rest] = (fullName || '').split('/');
  return { owner, name: rest.join('/') };
}

/** Splits a path into a dimmed directory and an emphasised file name. */
export function splitPath(path) {
  const i = path.lastIndexOf('/');
  return i === -1 ? { dir: '', file: path } : { dir: path.slice(0, i + 1), file: path.slice(i + 1) };
}

const compact = new Intl.NumberFormat('en', { notation: 'compact', maximumFractionDigits: 1 });
const plain = new Intl.NumberFormat('en');

export const formatCompact = (n) => compact.format(n);
export const formatNumber = (n) => plain.format(n);

export function formatUsd(value, digits = 2) {
  return `$${value.toFixed(digits)}`;
}

export function lineRange(start, end) {
  if (start == null) return 'whole file';
  return end && end !== start ? `L${start}–L${end}` : `L${start}`;
}

export function pluralize(n, word, plural = `${word}s`) {
  return `${n} ${n === 1 ? word : plural}`;
}
