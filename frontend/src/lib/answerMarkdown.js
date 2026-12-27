/*
 * The Markdown subset CodeSentinel answers use (backend answer-policy v3, rule 10), parsed into plain data.
 * No HTML is ever produced or interpreted here: AnswerText renders the result as React text nodes, so any markup
 * in an answer (for example <img onerror=...>) shows as text.
 *
 * Blocks: headings (#..####), fenced code, the gap line, "-" / "*" / "+" and "1." lists with one nested level,
 * GitHub tables (header row + separator row), paragraphs. Tolerates a half-streamed answer: an unclosed fence is code
 * so far, and a table is a table only once its separator row has arrived.
 * Inline: `code`, **bold**, *italic* / _italic_, and citation markers [n], [n][m], [n, m].
 */

export const GAP_MARKER = 'Not shown in the indexed code:';
const GAP_LINE = /^\s*(?:>\s+|[-*+]\s+|\d+[.)]\s+)?(?:\*\*|__|\*|_)?Not shown in the indexed code:/;
const FENCE = /^\s*```([\w+-]*)\s*$/;
const FENCE_END = /^\s*```\s*$/;
const HEADING = /^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$/;
const LIST_ITEM = /^(\s*)([-*+]|\d{1,3}[.)])\s+(.*)$/;
const TABLE_SEPARATOR = /^\s*\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)*\|?\s*$/;

export function isGapLine(line) {
  return GAP_LINE.test(line);
}

function gapText(line) {
  const start = line.indexOf(GAP_MARKER);
  return line.slice(start + GAP_MARKER.length).replace(/^(?:\*\*|__|\*|_)/, '').trim();
}

function isTableRow(line) {
  const s = line.trim();
  return s.startsWith('|') && s.indexOf('|', 1) > 0;
}

/** Cells of a table row; a pipe inside `inline code` or escaped as \| is not a separator. */
export function splitCells(line) {
  let s = line.trim();
  if (s.startsWith('|')) s = s.slice(1);
  if (s.endsWith('|') && !s.endsWith('\\|')) s = s.slice(0, -1);
  const cells = [];
  let cell = '';
  let inCode = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (ch === '\\' && s[i + 1] === '|') {
      cell += '|';
      i += 1;
    } else if (ch === '`') {
      inCode = !inCode;
      cell += ch;
    } else if (ch === '|' && !inCode) {
      cells.push(cell.trim());
      cell = '';
    } else {
      cell += ch;
    }
  }
  cells.push(cell.trim());
  return cells;
}

function alignments(separator) {
  return splitCells(separator).map((c) => {
    const left = c.startsWith(':');
    const right = c.endsWith(':');
    return left && right ? 'center' : right ? 'right' : left ? 'left' : null;
  });
}

function startsBlock(line, next) {
  return (
    FENCE.test(line) ||
    HEADING.test(line) ||
    LIST_ITEM.test(line) ||
    isGapLine(line) ||
    (isTableRow(line) && next !== undefined && TABLE_SEPARATOR.test(next))
  );
}

function indentOf(s) {
  return s.replace(/\t/g, '    ').length;
}

/** One list (ordered or not) starting at lines[i]; nested items (deeper indent) become children, one level. */
function parseList(lines, i) {
  const first = lines[i].match(LIST_ITEM);
  const baseIndent = indentOf(first[1]);
  const ordered = /\d/.test(first[2]);
  const list = { type: 'list', ordered, start: ordered ? parseInt(first[2], 10) : 1, items: [] };
  while (i < lines.length) {
    const line = lines[i];
    if (isGapLine(line)) break;
    const m = line.match(LIST_ITEM);
    if (m) {
      const indent = indentOf(m[1]);
      const itemOrdered = /\d/.test(m[2]);
      if (indent > baseIndent && list.items.length) {
        const parent = list.items[list.items.length - 1];
        if (!parent.children) parent.children = { ordered: itemOrdered, start: itemOrdered ? parseInt(m[2], 10) : 1, items: [] };
        parent.children.items.push({ text: m[3] });
        i += 1;
        continue;
      }
      if (indent < baseIndent || itemOrdered !== ordered) break;
      list.items.push({ text: m[3] });
      i += 1;
      continue;
    }
    // an indented continuation line belongs to the last item
    if (line.trim() && /^\s+/.test(line) && list.items.length && !startsBlock(line.trim(), lines[i + 1])) {
      const last = list.items[list.items.length - 1];
      const target = last.children ? last.children.items[last.children.items.length - 1] : last;
      target.text += ' ' + line.trim();
      i += 1;
      continue;
    }
    break;
  }
  return { block: list, next: i };
}

export function parseBlocks(text) {
  const blocks = [];
  const lines = String(text ?? '').replace(/\r\n?/g, '\n').split('\n');
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (!line.trim()) {
      i += 1;
      continue;
    }
    if (isGapLine(line)) {
      blocks.push({ type: 'gap', text: gapText(line) });
      i += 1;
      continue;
    }
    const fence = line.match(FENCE);
    if (fence) {
      const body = [];
      i += 1;
      while (i < lines.length && !FENCE_END.test(lines[i])) body.push(lines[i++]);
      blocks.push({ type: 'code', lang: fence[1] || 'java', code: body.join('\n'), open: i >= lines.length });
      i += 1;
      continue;
    }
    const heading = line.match(HEADING);
    if (heading) {
      // Phase I: a heading is a label: a trailing period (not an ellipsis) is dropped ("### Purpose." -> "Purpose")
      blocks.push({ type: 'heading', level: heading[1].length >= 4 ? 4 : 3, text: heading[2].replace(/(?<!\.)\.\s*$/, '') });
      i += 1;
      continue;
    }
    if (isTableRow(line) && i + 1 < lines.length && TABLE_SEPARATOR.test(lines[i + 1])) {
      const header = splitCells(line);
      const align = alignments(lines[i + 1]);
      const rows = [];
      i += 2;
      while (i < lines.length && isTableRow(lines[i])) rows.push(splitCells(lines[i++]));
      blocks.push({ type: 'table', header, align, rows });
      continue;
    }
    if (LIST_ITEM.test(line)) {
      const { block, next } = parseList(lines, i);
      blocks.push(block);
      i = next;
      continue;
    }
    const para = [];
    while (i < lines.length && lines[i].trim() && (para.length === 0 || !startsBlock(lines[i], lines[i + 1]))) {
      para.push(lines[i].trim());
      i += 1;
    }
    blocks.push({ type: 'p', text: para.join(' ') });
  }
  return blocks;
}

/*
 * Inline tokens. Citations: one run of adjacent groups ("[1][4][5]", "[1, 4]") becomes one 'cites' token with every
 * number, so the renderer can draw separate chips. Italic needs a non-space just inside the markers, so "a * b * c"
 * and snake_case_names stay plain.
 */
const INLINE =
  /(`[^`]+`|\*\*(?=\S)[^*]+?\*\*|(?<![\w*])\*(?=[^\s*])[^*]+?(?<=\S)\*(?!\*)|(?<![\w_])_(?=[^\s_])[^_]+?(?<=\S)_(?![\w_])|(?<![\w\])}])(?:\[\d+(?:\s*,\s*\d+)*\])+)/g;

export function parseInline(text) {
  const out = [];
  for (const part of String(text ?? '').split(INLINE)) {
    if (!part) continue;
    if (part.length > 1 && part.startsWith('`') && part.endsWith('`')) out.push({ type: 'code', text: part.slice(1, -1) });
    else if (part.length > 4 && part.startsWith('**') && part.endsWith('**')) out.push({ type: 'bold', text: part.slice(2, -2) });
    else if (part.length > 2 && /^\*[^*].*\*$/s.test(part)) out.push({ type: 'italic', text: part.slice(1, -1) });
    else if (part.length > 2 && /^_[^_].*_$/s.test(part)) out.push({ type: 'italic', text: part.slice(1, -1) });
    else if (/^(?:\[\d+(?:\s*,\s*\d+)*\])+$/.test(part)) out.push({ type: 'cites', ids: (part.match(/\d+/g) ?? []).map(Number) });
    else out.push({ type: 'text', text: part });
  }
  return out;
}

/**
 * The answer as plain text for "Copy answer": citation markers removed (outside code), Markdown kept as written,
 * whitespace before a removed marker dropped. Fenced code is copied unchanged.
 */
export function plainAnswer(text) {
  const lines = String(text ?? '').replace(/\r\n?/g, '\n').split('\n');
  let inFence = false;
  return lines
    .map((line) => {
      if (FENCE.test(line) || (inFence && FENCE_END.test(line))) {
        inFence = !inFence;
        return line;
      }
      if (inFence) return line;
      return line
        .split(/(`[^`]+`)/)
        .map((seg) =>
          seg.startsWith('`')
            ? seg
            : seg
                // in a table cell keep one space before the closing pipe, so cells never run together
                .replace(/[ \t]*(?<![\w\])}])(?:\[\d+(?:\s*,\s*\d+)*\])+(?=[ \t]+\|)/g, '')
                .replace(/[ \t]*(?<![\w\])}])(?:\[\d+(?:\s*,\s*\d+)*\])+(?=\|)/g, ' ')
                .replace(/[ \t]*(?<![\w\])}])(?:\[\d+(?:\s*,\s*\d+)*\])+/g, ''),
        )
        .join('');
    })
    .join('\n')
    .trim();
}

/** Distinct cited files of an answer, in citation order, each with the first citation that points into it. */
export function citedSources(citations) {
  const seen = new Map();
  for (const c of citations ?? []) {
    const key = c.filePath === 'repository-map' && !c.url ? 'repository-map' : c.filePath;
    if (key && !seen.has(key)) seen.set(key, { key, firstId: c.id, citation: c });
  }
  return [...seen.values()];
}

// ---------------------------------------------------------------------------------------------------------------
// Phase I: what a still-streaming answer may show. Incomplete syntax is hidden until it completes, so raw "###",
// "**", "`", table pipes or an open "[1" never flash on screen.

/** Removes the markers of an unclosed `code`, **bold** or *italic* on the last line (their text stays). */
function closeInline(line) {
  // code spans first: an odd number of backticks leaves one unclosed
  let s = line;
  const ticks = (s.match(/`/g) ?? []).length;
  if (ticks % 2 === 1) {
    const at = s.lastIndexOf('`');
    s = s.slice(0, at) + s.slice(at + 1);
  }
  // bold / italic outside code spans
  const parts = s.split(/(`[^`]*`)/);
  const prose = parts.filter((p, i) => i % 2 === 0).join('\u0000');
  const bold = (prose.match(/\*\*/g) ?? []).length;
  let fixed = prose;
  if (bold % 2 === 1) {
    const at = fixed.lastIndexOf('**');
    fixed = fixed.slice(0, at) + fixed.slice(at + 2);
  }
  // a single "*" (not "**", not a list marker at the start of the line)
  const singles = [...fixed.matchAll(/(?<!\*)\*(?!\*)/g)].filter((m) => !(m.index <= 3 && /^\s*\*\s/.test(fixed)));
  if (singles.length % 2 === 1) {
    const at = singles[singles.length - 1].index;
    fixed = fixed.slice(0, at) + fixed.slice(at + 1);
  }
  const back = fixed.split('\u0000');
  return parts.map((p, i) => (i % 2 === 0 ? back[i / 2] : p)).join('');
}

/**
 * The part of a streaming answer that can be shown now, and whether a table is still being built.
 * @returns {{text: string, pendingTable: boolean}}
 */
export function streamingView(text) {
  let t = String(text ?? '').replace(/\r\n?/g, '\n');
  // an unfinished citation marker at the very end ("[", "[1", "[1, "), also right after a complete one ("[1][")
  t = t.replace(/\[\d*(?:\s*,\s*\d*)*$/, '');
  const lines = t.split('\n');

  let inFence = false;
  for (let i = 0; i < lines.length - 1; i++) {
    if (FENCE.test(lines[i]) || (inFence && FENCE_END.test(lines[i]))) inFence = !inFence;
  }
  let pendingTable = false;
  if (!inFence) {
    const lastIndex = lines.length - 1;
    const last = lines[lastIndex];
    if (/^\s{0,3}#{1,6}\s*$/.test(last) || /^\s*`{1,2}$/.test(last) || /^\s*[-*+]$/.test(last) || /^\s*\d{1,3}[.)]?$/.test(last)) {
      lines[lastIndex] = ''; // a heading, fence or list marker with no text yet
    } else if (last.length >= 9 && GAP_MARKER.startsWith(last.trim()) && last.trim() !== GAP_MARKER) {
      lines[lastIndex] = ''; // the gap note appears once its marker is complete
    } else if (!last.trim().startsWith('|')) {
      lines[lastIndex] = closeInline(last);
    }

    // a trailing table: shown only once its separator row is complete, and only complete rows
    let end = lines.length;
    if (end > 0 && lines[end - 1] === '') end--; // a newline just typed after the row
    let k = end;
    while (k > 0 && lines[k - 1].trim().startsWith('|')) k--;
    if (k < end) {
      if (end < lines.length) lines.splice(end); // the open table owns the trailing newline
      const table = lines.slice(k);
      const separatorDone =
        table.length >= 2 && TABLE_SEPARATOR.test(table[1]) && (table.length > 2 || table[1].trim().endsWith('|'));
      if (!separatorDone) {
        lines.splice(k);
        pendingTable = true;
      } else if (table.length > 2) {
        const lastRow = table[table.length - 1];
        // complete only with a closing pipe and as many cells as the header
        if (!lastRow.trim().endsWith('|') || lastRow.trim() === '|' || splitCells(lastRow).length < splitCells(table[0]).length) {
          lines.pop(); // the row being written
          pendingTable = true;
        }
      }
    }
  }
  return { text: lines.join('\n'), pendingTable };
}

// ---------------------------------------------------------------------------------------------------------------
// Phase I (I2): quiet citations.

/** A run of citation markers outside code: "[1]", "[1][4]", "[1, 4]" (not a subscript such as arr[0]). */
const MARKER_RUN_SOURCE = String.raw`(?<![\w\])}])(?:\[\d+(?:\s*,\s*\d+)*\])+`;

/**
 * One citation unit (a paragraph, list item, heading or table cell) in the chosen mode:
 *  - 'compact' (default): the markers are removed from the text (with the blank before them) and their numbers
 *    returned, in order, for one source chip after the unit;
 *  - 'inline': the markers stay as numbered pills but move after the sentence's final punctuation
 *    ("fact [1][2]." becomes "fact.[1][2]"), so no "." ever sits alone after the pills.
 * Code spans are never touched.
 * @returns {{text: string, ids: number[]}}
 */
export function citationUnit(text, mode = 'compact') {
  const ids = [];
  const parts = String(text ?? '').split(/(`[^`]*`)/);
  const out = parts.map((part, i) => {
    if (i % 2 === 1) return part; // inline code
    if (mode === 'inline') {
      return part.replace(new RegExp(String.raw`[ \t]*(${MARKER_RUN_SOURCE})[ \t]*([.!?;:,])`, 'g'), '$2$1');
    }
    return part.replace(new RegExp(String.raw`[ \t]*${MARKER_RUN_SOURCE}`, 'g'), (run) => {
      for (const n of run.match(/\d+/g) ?? []) {
        const id = Number(n);
        if (!ids.includes(id)) ids.push(id);
      }
      return '';
    });
  });
  return { text: out.join(''), ids };
}

/**
 * Short labels for cited files: the file name, with as many parent folders as it takes to tell two files with the
 * same name apart ("Analytics-Service/pom.xml" and "API-Management-Service/pom.xml").
 * @returns {Map<string, string>} path -> label
 */
export function sourceLabels(paths) {
  const unique = [...new Set(paths)];
  const labels = new Map();
  const segments = new Map(unique.map((p) => [p, p.split('/')]));
  let depth = 1;
  let pending = unique;
  while (pending.length && depth <= 12) {
    const byLabel = new Map();
    for (const p of pending) {
      const label = segments.get(p).slice(-depth).join('/');
      byLabel.set(label, [...(byLabel.get(label) ?? []), p]);
    }
    const clash = [];
    for (const [label, ps] of byLabel) {
      if (ps.length === 1) labels.set(ps[0], label);
      else clash.push(...ps);
    }
    pending = clash;
    depth += 1;
  }
  for (const p of pending) labels.set(p, p);
  return labels;
}
