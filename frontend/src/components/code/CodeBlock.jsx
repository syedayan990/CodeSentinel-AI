import { useMemo, useState } from 'react';
import { Check, Copy, FileCode2 } from 'lucide-react';
import { highlightLine, languageFor } from '../../lib/highlight';
import { usePreferences } from '../../context/PreferencesContext';
import { Button } from '../ui/Button';

function Line({ number, text, lang, focus }) {
  const tokens = useMemo(() => highlightLine(text, lang), [text, lang]);
  return (
    <span className={`code-line${focus ? ' is-focus' : ''}`}>
      {number != null && <span className="code-ln">{number}</span>}
      {tokens.map((t, i) =>
        t.type ? (
          <span key={i} className={`tok-${t.type}`}>
            {t.text}
          </span>
        ) : (
          t.text
        ),
      )}
    </span>
  );
}

/**
 * Highlighted code with an optional file header.
 * Pass `code` (a string, numbered from `startLine`) or `lines` ([[number, text], ...]).
 */
export function CodeBlock({ code, lines, startLine = 1, path, lang, label, focus, numbered, compact = false }) {
  const { prefs } = usePreferences();
  const [copied, setCopied] = useState(false);
  const rows = useMemo(() => lines ?? (code ?? '').replace(/\n$/, '').split('\n').map((text, i) => [startLine + i, text]), [code, lines, startLine]);
  const language = lang ?? languageFor(path);
  const showNumbers = numbered ?? prefs.codeLineNumbers;

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(rows.map(([, text]) => text).join('\n'));
      setCopied(true);
      setTimeout(() => setCopied(false), 1400);
    } catch {
      /* clipboard unavailable (insecure context); nothing to do */
    }
  };

  return (
    <div className={`code${showNumbers ? '' : ' code--no-ln'}`}>
      {!compact && (
        <div className="code-head">
          <FileCode2 size={13} aria-hidden="true" />
          <span className="mono">{path || label || language}</span>
          <span className="ml-auto" />
          <Button variant="ghost" size="sm" icon onClick={copy} aria-label={copied ? 'Copied' : 'Copy code'} title={copied ? 'Copied' : 'Copy'}>
            {copied ? <Check size={13} style={{ color: 'var(--ok)' }} /> : <Copy size={13} />}
          </Button>
        </div>
      )}
      <pre>
        <code>
          {rows.map(([number, text]) => (
            <Line key={number} number={showNumbers ? number : null} text={text} lang={language} focus={focus && number >= focus[0] && number <= focus[1]} />
          ))}
        </code>
      </pre>
    </div>
  );
}
