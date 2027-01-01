import { memo, useCallback, useEffect, useRef, useState } from 'react';
import { Check, CircleAlert, Clock, Coins, Copy, Cpu, FileCode2, Map as MapIcon, MessageCircleQuestion, PanelRightOpen, Square } from 'lucide-react';
import { Avatar } from '../ui/Avatar';
import { Badge } from '../ui/Indicators';
import { Button } from '../ui/Button';
import { formatNumber } from '../../lib/format';
import { AnswerText } from './AnswerText';
import { StepList } from './StepList';
import { useTypewriter } from './useTypewriter';
import { useReducedMotion } from '../../context/PreferencesContext';
import { citedSources, plainAnswer, sourceLabels } from '../../lib/answerMarkdown';

const ROUTE_LABEL = {
  llm: 'Model answer',
  cache: 'Exact cache hit',
  semantic_cache: 'Semantic cache hit',
  symbol_index: 'Symbol index',
  technology_check: 'Technology check',
  not_found_gate: 'Not found',
};

function Meta({ turn }) {
  const r = turn.result;
  // While it works, StepList shows the live steps instead
  if (turn.status === 'retrieving' || turn.status === 'streaming') return null;
  if (turn.status === 'error') {
    const e = turn.error ?? {};
    return (
      <div className="turn-meta" role="alert">
        <Badge tone="danger">
          <CircleAlert size={12} aria-hidden="true" /> Not answered
        </Badge>
        <span className="text-ink-2">
          {e.message}
          {e.retryAfterSeconds != null ? ` Try again in ${e.retryAfterSeconds} s.` : ''}
        </span>
        {e.code && <span className="mono text-ink-3">{e.code}</span>}
      </div>
    );
  }
  if (turn.status === 'stopped') {
    return (
      <div className="turn-meta">
        <Badge>Stopped</Badge>
        <span>The rest of this answer was not generated.</span>
      </div>
    );
  }
  return (
    <div className="turn-meta">
      {r.answeredBy && (
        <Badge tone={r.answeredBy === 'llm' && r.found ? 'info' : r.answeredBy === 'llm' || r.answeredBy === 'not_found_gate' ? 'warn' : 'teal'}>
          {/* the model was called and replied "not in this repository": not a "Model answer" */}
          {r.answeredBy === 'llm' && !r.found ? 'Model: not found in code' : (ROUTE_LABEL[r.answeredBy] ?? r.answeredBy)}
        </Badge>
      )}
      {r.truncated && (
        <Badge tone="warn" title="The answer reached the output limit and was cut off. Ask about a smaller part of the code for the rest.">
          Answer was cut short
        </Badge>
      )}
      {r.model && (
        <span className="inline-flex items-center gap-1">
          <Cpu size={12} aria-hidden="true" />
          <span className="mono">{r.model}</span>
        </span>
      )}
      {r.latencyMs != null && (
        <span className="inline-flex items-center gap-1">
          <Clock size={12} aria-hidden="true" />
          <span className="mono">{r.latencyMs < 1000 ? `${r.latencyMs} ms` : `${(r.latencyMs / 1000).toFixed(1)} s`}</span>
        </span>
      )}
      {r.usage?.totalTokens != null && (
        <span className="inline-flex items-center gap-1" title={`${formatNumber(r.usage.promptTokens)} in, ${formatNumber(r.usage.completionTokens)} out`}>
          <Coins size={12} aria-hidden="true" />
          <span className="mono">{formatNumber(r.usage.totalTokens)} tokens</span>
        </span>
      )}
      {/* The stream's done event has no llmCalled flag; answeredBy says which route answered. */}
      {(r.llmCalled === false || (r.llmCalled === undefined && r.answeredBy && r.answeredBy !== 'llm')) && <span>No model call</span>}
    </div>
  );
}

function fileName(path) {
  const i = path.lastIndexOf('/');
  return i < 0 ? path : path.slice(i + 1);
}

/** Copies the answer without citation markers; says "Copied" for a moment. */
function CopyAnswer({ text }) {
  const [state, setState] = useState('idle'); // idle | copied | failed
  const timer = useRef(null);
  useEffect(() => () => clearTimeout(timer.current), []);
  const copy = async () => {
    clearTimeout(timer.current);
    try {
      await navigator.clipboard.writeText(plainAnswer(text));
      setState('copied');
    } catch {
      setState('failed');
    }
    timer.current = setTimeout(() => setState('idle'), 2000);
  };
  return (
    <Button variant="ghost" size="sm" onClick={copy} aria-live="polite">
      {state === 'copied' ? <Check size={13} aria-hidden="true" /> : <Copy size={13} aria-hidden="true" />}
      {state === 'copied' ? 'Copied' : state === 'failed' ? 'Copy failed' : 'Copy answer'}
    </Button>
  );
}

/** Under a found answer: the distinct cited files, Copy answer, and the backend's follow-up suggestions. */
function AnswerFooter({ turn, onCite, onAsk, canAsk }) {
  const r = turn.result;
  const sources = citedSources(r.citations);
  // Two cited files with the same name get their folder ("Analytics-Service/pom.xml")
  const labels = sourceLabels(sources.filter((s) => s.key !== 'repository-map').map((s) => s.citation.filePath));
  const suggestions = Array.isArray(r.suggestions) ? r.suggestions.filter((q) => typeof q === 'string' && q.trim()) : [];
  return (
    <div className="answer-footer">
      {sources.length > 0 && (
        <div className="answer-sources" role="group" aria-label="Sources">
          <span className="answer-footer-label">Sources</span>
          {sources.map((src) => {
            const map = src.key === 'repository-map';
            return (
              <button
                key={src.key}
                type="button"
                className="source-chip"
                onClick={() => onCite?.(src.firstId)}
                title={map ? 'Repository map' : src.citation.filePath}
              >
                {map ? <MapIcon size={12} aria-hidden="true" /> : <FileCode2 size={12} aria-hidden="true" />}
                {map ? 'Repository map' : labels.get(src.citation.filePath) ?? fileName(src.citation.filePath)}
              </button>
            );
          })}
        </div>
      )}
      <div className="answer-actions">
        <CopyAnswer text={turn.text} />
      </div>
      {suggestions.length > 0 && (
        <div className="answer-suggestions" role="group" aria-label="Suggested follow-up questions">
          {suggestions.map((q) => (
            <button key={q} type="button" className="suggestion-chip" disabled={!canAsk} onClick={() => onAsk?.(q)}>
              <MessageCircleQuestion size={12} aria-hidden="true" />
              {q}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

/**
 * One question and its answer. Memoised: while an answer streams, the other turns of the conversation do not
 * re-render. Handlers take the turn id, so the page can pass the same functions to every turn.
 */
export const Turn = memo(function Turn({
  turn,
  identity,
  isDemo,
  activeCitationId,
  onCite,
  onStop,
  onShowEvidence,
  onAsk,
  canAsk = true,
}) {
  const r = turn.result;
  const live = turn.status === 'retrieving' || turn.status === 'streaming';
  const groundClass = r ? (r.grounded ? ' is-grounded' : ' is-ungrounded') : '';
  const reduced = useReducedMotion();
  // Received text is revealed smoothly while streaming; all at once otherwise (and when replaced)
  const revealed = useTypewriter(turn.text, turn.status === 'streaming', reduced);
  const revealing = turn.status === 'streaming' || revealed.length < (turn.text ?? '').length;
  const cite = useCallback((citationId) => onCite?.(turn.id, citationId), [onCite, turn.id]);

  return (
    <article className="turn" aria-busy={live}>
      <div className="turn-question">
        <Avatar src={identity?.avatarUrl} name={identity?.name} login={identity?.login} demo={isDemo} size={30} />
        <div className="turn-question-body">
          {turn.image?.preview ? (
            <img className="turn-image" src={turn.image.preview} alt={`Attached image: ${turn.image.name}`} />
          ) : (
            // after a reload only the name is known
            turn.image?.name && <span className="turn-image-name">Image: {turn.image.name}</span>
          )}
          <p className="turn-question-text">{turn.question}</p>
        </div>
      </div>

      <div className={`turn-answer${groundClass}`}>
        <StepList turn={turn} hasText={revealed.length > 0} />
        <Meta turn={turn} />
        {turn.status !== 'retrieving' && (turn.status !== 'error' || turn.text) && (
          <AnswerText text={revealed} citations={r?.citations} activeId={activeCitationId} onCite={cite} streaming={revealing} />
        )}
        {turn.status === 'done' && r?.found && <AnswerFooter turn={turn} onCite={cite} onAsk={onAsk} canAsk={canAsk} />}
        <div className="flex items-center gap-2 mt-3">
          {live && (
            <Button size="sm" onClick={() => onStop?.(turn.id)}>
              <Square size={11} fill="currentColor" /> Stop
            </Button>
          )}
          {r?.citations.length > 0 && (
            <Button variant="ghost" size="sm" onClick={() => onShowEvidence?.(turn.id)} className="evidence-narrow-only">
              <PanelRightOpen size={14} /> {r.citations.length} sources
            </Button>
          )}
        </div>
      </div>
    </article>
  );
});
