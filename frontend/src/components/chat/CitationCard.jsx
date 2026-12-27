import { useEffect, useRef, useState } from 'react';
import { ChevronRight, ExternalLink, Hash, Map as MapIcon } from 'lucide-react';
import { isRepositoryMap } from '../../lib/citations';
import { scrollIntoContainer } from '../../lib/scrollWithin';
import { lineRange, splitPath } from '../../lib/format';
import { safeExternalUrl } from '../../lib/links';
import { usePreferences } from '../../context/PreferencesContext';
import { CodeBlock } from '../code/CodeBlock';
import { Reveal } from '../ui/Indicators';

/**
 * One source behind an answer: file path, line range, symbol, a link to the exact lines on GitHub
 * at the indexed commit, and (demo only) an expandable excerpt.
 */
/** The backend's generated repository map (url null, filePath "repository-map"): not a file, no link, no lines. */
function RepositoryMapCard({ citation, active, onSelect }) {
  const ref = useRef(null);
  useEffect(() => {
    if (active) scrollIntoContainer(ref.current); // Phase I: inside the panel only, never the page
  }, [active]);
  return (
    <article ref={ref} className={`citation citation--map${active ? ' is-active' : ''}`} data-testid="repository-map-citation">
      <button type="button" className="citation-toggle" onClick={() => onSelect?.(citation.id)}>
        <span className="citation-num">{citation.id}</span>
        <span className="min-w-0">
          <span className="citation-path">
            <MapIcon size={13} aria-hidden="true" className="inline mr-1" />
            <b>Repository map</b>
          </span>
          <span className="citation-lines">Generated from the index: packages, types and indexed files</span>
        </span>
      </button>
    </article>
  );
}

export function CitationCard({ citation, active, onSelect }) {
  if (isRepositoryMap(citation)) {
    return <RepositoryMapCard citation={citation} active={active} onSelect={onSelect} />;
  }
  return <FileCitationCard citation={citation} active={active} onSelect={onSelect} />;
}

function FileCitationCard({ citation, active, onSelect }) {
  const { prefs } = usePreferences();
  const [open, setOpen] = useState(active && prefs.citationExcerpts);
  const [lastActive, setLastActive] = useState(active);
  const ref = useRef(null);
  const { dir, file } = splitPath(citation.filePath);
  const bodyId = `citation-${citation.id}-body`;
  const href = safeExternalUrl(citation.url);

  // Selecting a citation from the answer text opens it.
  if (active !== lastActive) {
    setLastActive(active);
    if (active && prefs.citationExcerpts) setOpen(true);
  }

  useEffect(() => {
    if (active) scrollIntoContainer(ref.current); // Phase I: inside the panel only, never the page
  }, [active]);

  return (
    <article ref={ref} className={`citation${active ? ' is-active' : ''}`} data-open={open}>
      <button
        type="button"
        className="citation-toggle"
        aria-expanded={open}
        aria-controls={bodyId}
        onClick={() => {
          setOpen((v) => !v);
          onSelect?.(citation.id);
        }}
      >
        <span className="citation-num">{citation.id}</span>
        <span className="min-w-0">
          <span className="citation-path">
            {dir}
            <b>{file}</b>
          </span>
          <span className="citation-lines">
            <span className="mono">{lineRange(citation.startLine, citation.endLine)}</span>
            {citation.symbol && (
              <span className="inline-flex items-center gap-1 min-w-0 truncate">
                <Hash size={11} aria-hidden="true" />
                <span className="mono truncate">{citation.symbol}</span>
              </span>
            )}
          </span>
        </span>
        <ChevronRight size={15} className="citation-chevron" aria-hidden="true" />
      </button>

      <Reveal open={open} id={bodyId}>
        <div className="citation-body">
          {citation.excerpt ? (
            <CodeBlock lines={citation.excerpt} path={citation.filePath} compact />
          ) : (
            <p className="text-xs text-ink-3">The API returns the location only. Open it on GitHub to read the code.</p>
          )}
          <div className="citation-foot">
            <span className="text-ink-3">{citation.excerpt ? 'Sample excerpt' : ''}</span>
            {href ? (
              <a href={href} target="_blank" rel="noreferrer noopener" className="inline-flex items-center gap-1">
                Open on GitHub <ExternalLink size={12} />
              </a>
            ) : (
              <span className="text-ink-3">No link available</span>
            )}
          </div>
        </div>
      </Reveal>
    </article>
  );
}
