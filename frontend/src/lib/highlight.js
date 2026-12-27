/*
 * A small, dependency-free highlighter tuned for the languages CodeSentinel indexes (Java, plus the
 * SQL and YAML that sit next to it). It colours tokens; it does not parse. That is enough for
 * citations and review suggestions, and keeps a full grammar library out of the bundle.
 */

const JAVA_KEYWORDS = new Set(
  (
    'abstract assert boolean break byte case catch char class const continue default do double else enum ' +
    'extends final finally float for goto if implements import instanceof int interface long native new ' +
    'package private protected public record return sealed permits short static strictfp super switch ' +
    'synchronized this throw throws transient try var void volatile while yield true false null'
  ).split(' '),
);

const SQL_KEYWORDS = new Set(
  (
    'select from where and or not null insert into values update set delete create table alter add column ' +
    'index unique on primary key references varchar integer bigint text boolean timestamp default join left ' +
    'inner order by group limit as constraint drop if exists'
  ).split(' '),
);

const RULES = [
  { type: 'comment', re: /\/\/.*|\/\*[\s\S]*?(?:\*\/|$)|--.*|#.*/y, langs: null },
  { type: 'string', re: /"""[\s\S]*?(?:"""|$)|"(?:\\.|[^"\\])*"?|'(?:\\.|[^'\\])*'?/y, langs: null },
  { type: 'annotation', re: /@[A-Za-z_][\w.]*/y, langs: ['java'] },
  { type: 'number', re: /\b(?:0x[\da-f_]+|\d[\d_]*(?:\.\d+)?(?:e[+-]?\d+)?)[lfd]?\b/iy, langs: null },
  { type: 'word', re: /[A-Za-z_$][\w$]*/y, langs: null },
];

export function languageFor(path = '') {
  if (/\.sql$/i.test(path)) return 'sql';
  if (/\.ya?ml$/i.test(path)) return 'yaml';
  return 'java';
}

/** @returns {Array<{type: string|null, text: string}>} tokens for one line */
export function highlightLine(line, lang = 'java') {
  const tokens = [];
  let plain = '';
  let i = 0;

  const flush = () => {
    if (plain) tokens.push({ type: null, text: plain });
    plain = '';
  };

  outer: while (i < line.length) {
    for (const rule of RULES) {
      if (rule.langs && !rule.langs.includes(lang)) continue;
      // '#' starts a comment in YAML only; '--' in SQL only
      if (rule.type === 'comment') {
        const two = line.slice(i, i + 2);
        if (line[i] === '#' && lang !== 'yaml') continue;
        if (two === '--' && lang !== 'sql') continue;
      }
      rule.re.lastIndex = i;
      const m = rule.re.exec(line);
      if (!m || !m[0]) continue;
      const text = m[0];
      let type = rule.type;
      if (type === 'word') {
        const next = line.slice(i + text.length).match(/^\s*\(/);
        if (lang === 'java' && JAVA_KEYWORDS.has(text)) type = 'keyword';
        else if (lang === 'sql' && SQL_KEYWORDS.has(text.toLowerCase())) type = 'keyword';
        else if (lang === 'java' && /^[A-Z]/.test(text)) type = /^[A-Z0-9_]+$/.test(text) && text.length > 1 ? 'number' : 'type';
        else if (next) type = 'fn';
        else type = null;
      }
      if (type) {
        flush();
        tokens.push({ type, text });
      } else {
        plain += text;
      }
      i += text.length;
      continue outer;
    }
    plain += line[i];
    i += 1;
  }
  flush();
  return tokens;
}
