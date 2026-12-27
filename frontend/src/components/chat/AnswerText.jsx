import { Fragment, memo, useMemo } from 'react';
import { FileCode2, Map as MapIcon } from 'lucide-react';
import { CodeBlock } from '../code/CodeBlock';
import { isRepositoryMap } from '../../lib/citations';
import { GAP_MARKER, citationUnit, parseBlocks, parseInline, streamingView } from '../../lib/answerMarkdown';
import { usePreferences } from '../../context/PreferencesContext';

/*
 * Renders an answer (lib/answerMarkdown.js parses it): headings, lists with one nested level, tables, fenced code,
 * the gap-line note, inline code / bold / italic. Everything is rendered as React text nodes, never as HTML, so
 * markup inside an answer is shown as text.
 *
 * Citations (Phase I, I2):
 *  - compact (default): no numbers inside sentences; one source chip after each complete paragraph, list item, heading
 *    or table row, with the number of distinct sources, a list of them on hover / focus, and a click that opens the
 *    first one in the evidence panel. While an answer streams, a paragraph or item gets its chip once it is complete,
 *    so chips never flicker;
 *  - inline (Settings: "Show citation numbers in answers"): numbered pills, after the sentence's final punctuation.
 */

function sourceKey(c) {
  return isRepositoryMap(c) ? 'repository-map' : c.filePath;
}

function fileName(path) {
  return path.slice(path.lastIndexOf('/') + 1);
}

/** Compact mode: one chip for a unit's citations. */
function SourceChip({ ids, citations, activeId, onCite }) {
  const sources = ids.map((id) => citations?.find((c) => c.id === id)).filter(Boolean);
  if (!sources.length) return null;
  const distinct = [...new Map(sources.map((c) => [sourceKey(c), c])).values()];
  const names = distinct.map((c) => (isRepositoryMap(c) ? 'Repository map' : fileName(c.filePath)));
  const active = sources.some((c) => c.id === activeId);
  return (
    <span className="source-chip-wrap">
      <button
        type="button"
        className={`source-pill${active ? ' is-active' : ''}`}
        onClick={() => onCite?.(sources[0].id)}
        aria-label={`Sources: ${names.join(', ')}`}
      >
        <FileCode2 size={11} aria-hidden="true" />
        {distinct.length}
      </button>
      <span className="source-pop" role="tooltip">
        {sources.map((c) => (
          <span key={c.id} className="source-pop-row">
            {isRepositoryMap(c) ? (
              <>
                <MapIcon size={11} aria-hidden="true" /> Repository map
              </>
            ) : (
              <>
                <FileCode2 size={11} aria-hidden="true" />
                <span className="mono">
                  {c.filePath}:{c.startLine}–{c.endLine}
                </span>
              </>
            )}
          </span>
        ))}
      </span>
    </span>
  );
}

/** Inline mode: one numbered pill. */
function CitationChip({ id, citations, activeId, onCite }) {
  const source = citations?.find((c) => c.id === id);
  if (!source) return <>[{id}]</>;
  const map = isRepositoryMap(source);
  return (
    <sup className="cite-sup">
      <button
        type="button"
        className={`cite${activeId === id ? ' is-active' : ''}`}
        onClick={() => onCite?.(id)}
        title={map ? 'Repository map' : `${source.filePath}:${source.startLine}-${source.endLine}`}
        aria-label={map ? `Source ${id}: Repository map` : `Source ${id}: ${source.filePath}, lines ${source.startLine} to ${source.endLine}`}
      >
        {id}
      </button>
    </sup>
  );
}

function Inline({ text, citations, activeId, onCite }) {
  return parseInline(text).map((token, i) => {
    switch (token.type) {
      case 'code':
        return (
          <code key={i} className="inline">
            {token.text}
          </code>
        );
      case 'bold':
        return (
          <strong key={i}>
            <Inline text={token.text} citations={citations} activeId={activeId} onCite={onCite} />
          </strong>
        );
      case 'italic':
        return (
          <em key={i}>
            <Inline text={token.text} citations={citations} activeId={activeId} onCite={onCite} />
          </em>
        );
      case 'cites':
        return (
          <span key={i} className="cite-run">
            {token.ids.map((id, j) => (
              <CitationChip key={j} id={id} citations={citations} activeId={activeId} onCite={onCite} />
            ))}
          </span>
        );
      default:
        return <Fragment key={i}>{token.text}</Fragment>;
    }
  });
}

/** A paragraph, list item, heading or note: its text, then (compact mode, once complete) its source chip. */
function Unit({ text, inline, complete }) {
  const unit = citationUnit(text, inline.mode);
  return (
    <>
      <Inline text={unit.text} {...inline} />
      {inline.mode === 'compact' && complete && unit.ids.length > 0 && <SourceChip ids={unit.ids} {...inline} />}
    </>
  );
}

function List({ list, inline, caret, open }) {
  const Tag = list.ordered ? 'ol' : 'ul';
  const lastIndex = list.items.length - 1;
  return (
    <Tag start={list.ordered && list.start !== 1 ? list.start : undefined}>
      {list.items.map((item, j) => {
        const itemOpen = open && j === lastIndex; // the item still being written
        return (
          <li key={j}>
            <Unit text={item.text} inline={inline} complete={!itemOpen || Boolean(item.children)} />
            {item.children && <List list={item.children} inline={inline} open={itemOpen} />}
            {j === lastIndex && caret}
          </li>
        );
      })}
    </Tag>
  );
}

function TableRow({ row, columns, align, inline, header }) {
  const Cell = header ? 'th' : 'td';
  const units = columns.map((_, c) => citationUnit(row[c] ?? '', inline.mode));
  const ids = [...new Set(units.flatMap((u) => u.ids))];
  return (
    <tr>
      {units.map((u, c) => (
        <Cell key={c} scope={header ? 'col' : undefined} style={align[c] ? { textAlign: align[c] } : undefined}>
          <Inline text={u.text} {...inline} />
          {inline.mode === 'compact' && c === units.length - 1 && ids.length > 0 && <SourceChip ids={ids} {...inline} />}
        </Cell>
      ))}
    </tr>
  );
}

/** One rendered block. Memoised: a completed block is not re-rendered while later text streams in (Phase I). */
const Block = memo(
  function Block({ block, inline, caret, open }) {
    switch (block.type) {
      case 'code':
        return (
          <Fragment>
            <CodeBlock code={block.code || ' '} lang={block.lang} label={block.lang} numbered={false} />
            {caret}
          </Fragment>
        );
      case 'gap':
        return (
          <p className="answer-gap" role="note">
            <span className="answer-gap-label">{GAP_MARKER}</span> <Unit text={block.text} inline={inline} complete={!open} />
            {caret}
          </p>
        );
      case 'heading': {
        const H = block.level === 4 ? 'h4' : 'h3';
        return (
          <H className={`answer-h answer-h${block.level}`}>
            <Unit text={block.text} inline={inline} complete={!open} />
            {caret}
          </H>
        );
      }
      case 'list':
        return <List list={block} inline={inline} caret={caret} open={open} />;
      case 'table':
        return (
          <div className="answer-table-wrap">
            <table className="answer-table">
              <thead>
                <TableRow row={block.header} columns={block.header} align={block.align} inline={inline} header />
              </thead>
              <tbody>
                {block.rows.map((row, r) => (
                  <TableRow key={r} row={row} columns={block.header} align={block.align} inline={inline} />
                ))}
              </tbody>
            </table>
            {caret}
          </div>
        );
      default:
        return (
          <p>
            <Unit text={block.text} inline={inline} complete={!open} />
            {caret}
          </p>
        );
    }
  },
  (a, b) =>
    a.sig === b.sig &&
    a.caret === b.caret &&
    a.open === b.open &&
    a.inline.mode === b.inline.mode &&
    a.inline.citations === b.inline.citations &&
    a.inline.activeId === b.inline.activeId &&
    a.inline.onCite === b.inline.onCite,
);

/**
 * The answer. While `streaming`, incomplete Markdown is hidden (lib/answerMarkdown streamingView): no raw "###",
 * "**", backticks, table pipes or an open "[1"; a table appears once its separator row is complete ("Building
 * table…" until then). `citationMode` ('compact' | 'inline') overrides the Settings preference.
 */
export function AnswerText({ text, citations, activeId, onCite, streaming, citationMode }) {
  const prefs = usePreferences()?.prefs;
  const mode = citationMode ?? (prefs?.citationNumbers ? 'inline' : 'compact');
  const view = useMemo(() => (streaming ? streamingView(text) : { text: text ?? '', pendingTable: false }), [text, streaming]);
  const blocks = useMemo(() => parseBlocks(view.text), [view.text]);
  const last = blocks.length - 1;
  const inline = useMemo(() => ({ citations, activeId, onCite, mode }), [citations, activeId, onCite, mode]);
  const caretEl = <span className="caret" aria-hidden="true" />;

  return (
    <div className="prose">
      {blocks.map((block, i) => (
        <Block
          key={i}
          block={block}
          sig={JSON.stringify(block)}
          inline={inline}
          open={Boolean(streaming) && !view.pendingTable && i === last}
          caret={streaming && !view.pendingTable && i === last ? caretEl : null}
        />
      ))}
      {streaming && view.pendingTable && (
        <p className="answer-table-pending" role="status">
          Building table…
          {caretEl}
        </p>
      )}
      {streaming && !blocks.length && !view.pendingTable && caretEl}
    </div>
  );
}
