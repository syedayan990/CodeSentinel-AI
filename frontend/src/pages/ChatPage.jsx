import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { ArrowDown, FolderGit2, GitCommitHorizontal, RotateCcw } from 'lucide-react';
import { useChat } from '../context/ChatContext';
import { useWorkspace } from '../context/WorkspaceContext';
import { useAuth } from '../context/AuthContext';
import { RepoSelect } from '../components/common/RepoSelect';
import { Turn } from '../components/chat/Turn';
import { EvidencePanel } from '../components/chat/EvidencePanel';
import { Composer } from '../components/chat/Composer';
import { Button } from '../components/ui/Button';
import { Badge, DemoFlag, EmptyState } from '../components/ui/Indicators';
import { LoadState } from '../components/ui/LoadState';
import { SUGGESTED_QUESTIONS } from '../data/chatScripts';
import { shortSha, timeAgo } from '../lib/format';
import { chatWelcomeHeading } from '../lib/chatGreeting';
import { cancelFrame, nextFrame } from '../lib/frame';
import { loadImageInputInfo } from '../lib/imageInputInfo';
import { readImage } from '../services/codesentinelApi';

/** Live mode start screen: generic questions that work for any repository (demo mode keeps its scripted ones). */
const LIVE_STARTERS = ['What does this project do?', 'How is the code organised?', 'Where is the configuration?', 'What are the main entry points?'];

/**
 * Empty conversation: a centred start screen. A repository that is not indexed yet gets no greeting, only the
 * existing guidance (the same sentence the disabled composer shows).
 */
function Welcome({ heading, ready, notReadyText, onAsk, suggestions }) {
  if (!ready) {
    return (
      <div className="chat-welcome">
        <p className="chat-welcome-sub">
          {notReadyText} <Link to="/repositories">Go to Repositories</Link>
        </p>
      </div>
    );
  }
  return (
    <div className="chat-welcome">
      <h1 className="chat-welcome-title">{heading}</h1>
      <p className="chat-welcome-sub">Answers come straight from the code, with the exact files and lines.</p>
      {suggestions.length > 0 && (
        <div className="suggestions suggestions--chips" aria-label="Suggested questions">
          {suggestions.map((q) => (
            <button key={q} type="button" className="suggestion" onClick={() => onAsk(q)}>
              {q}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

export default function ChatPage() {
  const { selectedRepo, reposStatus, reposError, reloadRepos } = useWorkspace();
  if (!selectedRepo) {
    return (
      <div className="page">
        <div className="page-head">
          <div>
            <h1 className="page-title">Code Chat</h1>
          </div>
        </div>
        <section className="panel panel--plain">
          {reposStatus === 'ready' ? (
            <EmptyState icon={FolderGit2} title="No repository to ask about" action={<Link to="/repositories" className="btn btn--primary">Go to Repositories</Link>}>
              Connect a repository and index it, then ask about it here.
            </EmptyState>
          ) : (
            <LoadState status={reposStatus} error={reposError} onRetry={reloadRepos} what="your repositories" />
          )}
        </section>
      </div>
    );
  }
  return <Conversation selectedRepo={selectedRepo} />;
}

function Conversation({ selectedRepo }) {
  const { isLive, threads, send, stop, clear, resetHistory, activeCitation, setActiveCitation } = useChat();
  const { identity, mode } = useAuth();
  const [evidenceOpen, setEvidenceOpen] = useState(false);
  const [imageInput, setImageInput] = useState(false);
  const scroller = useRef(null);
  const pinned = useRef(true);
  const shownRepo = useRef(null);

  const repoId = selectedRepo.id;

  // Switching to another repository starts a new follow-up context there: its earlier turns stay visible but are
  // not sent as history again (the first render of this page keeps the context it had).
  useEffect(() => {
    if (shownRepo.current !== null && shownRepo.current !== repoId) resetHistory?.(repoId);
    shownRepo.current = repoId;
  }, [repoId, resetHistory]);
  // Demo mode has no server to read images
  useEffect(() => {
    if (!isLive) return undefined;
    let live = true;
    loadImageInputInfo().then((info) => live && setImageInput(Boolean(info?.enabled)));
    return () => {
      live = false;
    };
  }, [isLive]);

  const turns = useMemo(() => threads[repoId] ?? [], [threads, repoId]);
  const busy = turns.some((t) => t.status === 'retrieving' || t.status === 'streaming');
  const ready = selectedRepo.status === 'READY';
  const notReadyText = `${selectedRepo.fullName} is not indexed yet. Index it from Repositories first.`;

  // The evidence panel follows a citation the reader picked, otherwise the latest turn, even when that
  // turn has no sources (a not-found answer must not show an earlier answer's citations or badge).
  const evidenceTurn = turns.find((t) => t.id === activeCitation?.turnId) ?? turns[turns.length - 1];

  // Follow new text at most once per frame, and only while the reader is at the bottom. Scrolling up stops
  // following and shows "Jump to latest".
  const [following, setFollowing] = useState(true);
  const followFrame = useRef(null);
  const follow = useCallback(() => {
    if (followFrame.current) return;
    followFrame.current = nextFrame(() => {
      followFrame.current = null;
      const el = scroller.current;
      if (el && pinned.current) el.scrollTo({ top: el.scrollHeight });
    });
  }, []);
  useEffect(() => follow(), [turns, follow]);
  useEffect(() => () => cancelFrame(followFrame.current), []);
  // the typewriter grows an answer without changing the turns: follow its size too
  const hasTurns = turns.length > 0;
  useEffect(() => {
    const content = scroller.current?.firstElementChild;
    if (!content || typeof ResizeObserver === 'undefined') return undefined;
    const observer = new ResizeObserver(() => follow());
    observer.observe(content);
    return () => observer.disconnect();
  }, [follow, hasTurns]);

  const onScroll = () => {
    const el = scroller.current;
    pinned.current = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
    setFollowing((was) => (was === pinned.current ? was : pinned.current));
  };

  const jumpToLatest = () => {
    pinned.current = true;
    setFollowing(true);
    scroller.current?.scrollTo({ top: scroller.current.scrollHeight, behavior: 'smooth' });
  };

  const ask = useCallback(
    (question, attachment) => {
      pinned.current = true;
      setFollowing(true);
      send(repoId, question, attachment);
    },
    [send, repoId],
  );

  // Stable handlers (they take the turn id), so a streaming answer does not re-render every other turn.
  const turnsRef = useRef(turns);
  useEffect(() => {
    turnsRef.current = turns;
  }, [turns]);
  const cite = useCallback(
    (turnId, citationId) => {
      setActiveCitation({ turnId, citationId });
      setEvidenceOpen(true);
    },
    [setActiveCitation],
  );
  const stopTurn = useCallback((turnId) => stop(repoId, turnId), [stop, repoId]);
  const showEvidence = useCallback(
    (turnId) => {
      const turn = turnsRef.current.find((t) => t.id === turnId);
      if (!turn?.result?.citations?.length) return;
      setActiveCitation({ turnId, citationId: turn.result.citations[0].id });
      setEvidenceOpen(true);
    },
    [setActiveCitation],
  );

  return (
    <div className="page page--flush">
      <div className="chat">
        <section className="chat-main" aria-label="Conversation">
          <div className="chat-bar">
            <RepoSelect hideLabel className="w-[min(290px,100%)]" />
            {selectedRepo.lastJob?.commitSha && (
              <span className="inline-flex items-center gap-1.5 text-xs text-ink-3" title="Answers come from this indexed commit">
                <GitCommitHorizontal size={14} />
                <span className="mono">{shortSha(selectedRepo.lastJob.commitSha)}</span>
                <span className="max-[640px]:hidden">indexed {timeAgo(selectedRepo.lastJob.finishedAt)}</span>
              </span>
            )}
            <span className="ml-auto" />
            {isLive ? (
              <Badge outline title="The backend does not store chat history. This conversation lives in this tab's memory and is lost on reload or sign-out.">
                Unsaved conversation
              </Badge>
            ) : (
              <DemoFlag title="Answers are scripted in the browser. No question is sent to CodeSentinel or to a model.">Simulated answers</DemoFlag>
            )}
            <Button variant="ghost" size="sm" onClick={() => clear(repoId)} disabled={!turns.length}>
              <RotateCcw size={14} /> New conversation
            </Button>
          </div>

          <div ref={scroller} className="chat-scroll" onScroll={onScroll}>
            {turns.length === 0 ? (
              <Welcome
                heading={chatWelcomeHeading({ mode, identity, repoName: selectedRepo.fullName.split('/')[1] })}
                ready={ready}
                notReadyText={notReadyText}
                onAsk={ask}
                suggestions={isLive ? LIVE_STARTERS : SUGGESTED_QUESTIONS}
              />
            ) : (
              <div className="transcript" aria-live="polite">
                {turns.map((turn) => (
                  <Turn
                    key={turn.id}
                    turn={turn}
                    identity={identity}
                    isDemo={mode === 'demo'}
                    activeCitationId={activeCitation?.turnId === turn.id ? activeCitation.citationId : null}
                    onCite={cite}
                    onStop={stopTurn}
                    onAsk={ask}
                    canAsk={ready && !busy}
                    onShowEvidence={showEvidence}
                  />
                ))}
              </div>
            )}
          </div>

          {hasTurns && !following && (
            <div className="jump-latest-wrap">
              <Button size="sm" className="jump-latest" onClick={jumpToLatest}>
                <ArrowDown size={14} aria-hidden="true" /> Jump to latest
              </Button>
            </div>
          )}

          <Composer
            onSend={ask}
            busy={busy}
            disabled={!ready}
            disabledReason={notReadyText}
            onReadImage={imageInput ? readImage : undefined}
          />
        </section>

        <EvidencePanel
          turn={evidenceTurn}
          activeId={evidenceTurn && activeCitation?.turnId === evidenceTurn.id ? activeCitation.citationId : null}
          onSelect={(citationId) => setActiveCitation({ turnId: evidenceTurn.id, citationId })}
          open={evidenceOpen}
          onClose={() => setEvidenceOpen(false)}
        />
      </div>
    </div>
  );
}
