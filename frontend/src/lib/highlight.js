/*
 * A small, dependency-free highlighter tuned for the languages CodeSentinel indexes (Java, Python, Go,
 * JavaScript and TypeScript, plus the SQL and YAML that sit next to them). It colours tokens; it does not
 * parse. That is enough for citations and review suggestions, and keeps a full grammar library out of the
 * bundle.
 */

const JAVA_KEYWORDS = new Set(
  (
    'abstract assert boolean break byte case catch char class const continue default do double else enum ' +
    'extends final finally float for goto if implements import instanceof int interface long native new ' +
    'package private protected public record return sealed permits short static strictfp super switch ' +
    'synchronized this throw throws transient try var void volatile while yield true false null'
  ).split(' '),
);

const words = (list) => new Set(list.split(' '));

const PYTHON_KEYWORDS = words(
  'and as assert async await break class continue def del elif else except finally for from global if ' +
    'import in is lambda nonlocal not or pass raise return try while with yield True False None self cls',
);

const GO_KEYWORDS = words(
  'break case chan const continue default defer else fallthrough for func go goto if import interface map ' +
    'package range return select struct switch type var nil true false iota',
);

const SCRIPT_KEYWORDS = words(
  'async await break case catch class const continue debugger default delete do else export extends ' +
    'finally for from function if import in instanceof let new of return static super switch this throw ' +
    'try typeof var void while yield true false null undefined interface type enum implements readonly ' +
    'private protected public abstract declare namespace keyof as',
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
  { type: 'annotation', re: /@[A-Za-z_][\w.]*/y, langs: ['java', 'python', 'typescript'] },
  { type: 'number', re: /\b(?:0x[\da-f_]+|\d[\d_]*(?:\.\d+)?(?:e[+-]?\d+)?)[lfd]?\b/iy, langs: null },
  { type: 'word', re: /[A-Za-z_$][\w$]*/y, langs: null },
];

const KEYWORDS = {
  java: JAVA_KEYWORDS,
  python: PYTHON_KEYWORDS,
  go: GO_KEYWORDS,
  javascript: SCRIPT_KEYWORDS,
  typescript: SCRIPT_KEYWORDS,
};

/** Fence tags an answer may use for the same language. */
const ALIASES = {
  py: 'python',
  golang: 'go',
  js: 'javascript',
  jsx: 'javascript',
  mjs: 'javascript',
  cjs: 'javascript',
  ts: 'typescript',
  tsx: 'typescript',
  yml: 'yaml',
};

export function languageFor(path = '') {
  if (/\.sql$/i.test(path)) return 'sql';
  if (/\.ya?ml$/i.test(path)) return 'yaml';
  if (/\.py$/i.test(path)) return 'python';
  if (/\.go$/i.test(path)) return 'go';
  if (/\.(?:js|jsx|mjs|cjs)$/i.test(path)) return 'javascript';
  if (/\.tsx?$/i.test(path)) return 'typescript';
  return 'java';
}

/** @returns {Array<{type: string|null, text: string}>} tokens for one line */
export function highlightLine(line, language = 'java') {
  const lang = ALIASES[language] ?? language;
  const keywords = KEYWORDS[lang];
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
      // '#' starts a comment in YAML and Python only; '--' in SQL only
      if (rule.type === 'comment') {
        const two = line.slice(i, i + 2);
        if (line[i] === '#' && lang !== 'yaml' && lang !== 'python') continue;
        if (two === '--' && lang !== 'sql') continue;
      }
      rule.re.lastIndex = i;
      const m = rule.re.exec(line);
      if (!m || !m[0]) continue;
      const text = m[0];
      let type = rule.type;
      if (type === 'word') {
        const next = line.slice(i + text.length).match(/^\s*\(/);
        if (keywords?.has(text)) type = 'keyword';
        else if (lang === 'sql' && SQL_KEYWORDS.has(text.toLowerCase())) type = 'keyword';
        // Go capitalises every exported function, so only Java and TypeScript read a capital as a type
        else if ((lang === 'java' || lang === 'typescript') && /^[A-Z]/.test(text))
          type = /^[A-Z0-9_]+$/.test(text) && text.length > 1 ? 'number' : 'type';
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
