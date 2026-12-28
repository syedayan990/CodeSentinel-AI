import { FileSearch, X } from 'lucide-react';
import { Badge } from '../ui/Indicators';
import { Button } from '../ui/Button';
import { CitationCard } from './CitationCard';

function GroundingBadge({ result }) {
  if (!result) return null;
  if (!result.found) return <Badge tone="warn" dot>Not in indexed code</Badge>;
  if (result.grounded) return <Badge tone="ok" dot>Backed by {result.citations.length} {result.citations.length === 1 ? 'source' : 'sources'}</Badge>;
  return <Badge tone="warn" dot>Not fully backed by sources</Badge>;
}

/**
 * Why an answer has no sources. "No model was called" is said only when the not-found gate answered; when the model
 * read the excerpts and replied "not in this repository", it says so.
 */
function emptyEvidenceText(result) {
  if (result.found) return 'This answer has no citations.';
  if (result.answeredBy === 'not_found_gate') {
    return 'Nothing in the indexed code matched closely enough, so no model was called and nothing is cited.';
  }
  if (result.answeredBy === 'llm') return 'The model read the matching code and found nothing that answers this question.';
  return 'Nothing in the indexed code answers this question, so nothing is cited.';
}

/** Right-hand panel: the sources behind the selected answer and how they were retrieved. */
export function EvidencePanel({ turn, activeId, onSelect, open, onClose }) {
  const result = turn?.result;
  const retrieval = turn?.meta;

  return (
    <aside className={`evidence${open ? ' is-open' : ''}`} aria-label="Evidence">
      <div className="evidence-head">
        <div className="flex items-center justify-between gap-2">
          <h2 className="text-[13.5px] font-semibold">Evidence</h2>
          <div className="flex items-center gap-2">
            <GroundingBadge result={result} />
            <Button variant="ghost" size="sm" icon onClick={onClose} aria-label="Close evidence" className="evidence-narrow-only">
              <X size={15} />
            </Button>
          </div>
        </div>
        {retrieval && (
          <dl className="grounding" aria-label="Retrieval">
            <div>
              <dt>Meaning matches</dt>
              <dd>{retrieval.vectorHits}</dd>
            </div>
            <div>
              <dt>Keyword matches</dt>
              <dd>{retrieval.keywordHits}</dd>
            </div>
            <div>
              <dt>Sent to model</dt>
              <dd>{retrieval.excerptsSent}</dd>
            </div>
          </dl>
        )}
      </div>

      <div className="evidence-scroll">
        {!turn && (
          <div className="evidence-empty">
            <FileSearch size={20} className="mx-auto mb-2 opacity-70" />
            Sources appear here once an answer arrives. Every claim links back to file and line.
          </div>
        )}
        {turn && !result && (turn.status === 'error' || turn.status === 'stopped') && (
          <div className="evidence-empty">This answer did not complete, so it has no sources.</div>
        )}
        {turn && !result && turn.status !== 'error' && turn.status !== 'stopped' && <div className="evidence-empty">Collecting sources…</div>}
        {result && !result.citations.length && <div className="evidence-empty">{emptyEvidenceText(result)}</div>}
        {result?.citations.map((c) => (
          <CitationCard key={`${turn.id}-${c.id}`} citation={c} active={activeId === c.id} onSelect={onSelect} />
        ))}
      </div>
    </aside>
  );
}
