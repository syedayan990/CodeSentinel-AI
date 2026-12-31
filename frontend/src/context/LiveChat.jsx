import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { streamChat } from '../services/chatStream';
import { ChatContext } from './chatStore';
import { buildHistory } from './chatHistory';
import { mergeStatus } from '../lib/chatSteps';
import { cancelFrame, nextFrame } from '../lib/frame';
import { loadChatTranscripts, saveChatTranscripts } from '../lib/chatTranscripts';
import { useAuth } from './AuthContext';

/*
 * Authenticated Code Chat over POST /api/chat/stream.
 *
 *  - meta  -> the turn switches from "retrieving" to "streaming" and keeps the retrieval numbers
 *  - token -> text is appended as it arrives
 *  - done  -> `answer` replaces the streamed text (the backend marks it authoritative; answers served
 *             without a model call, such as cache hits or "not found", arrive only here)
 *  - error -> the turn shows the backend's code and message
 * Stop aborts the request, which closes the stream; the backend then cancels the model call.
 *
 * Transcripts are kept in this tab: in memory, and the last 20 finished turns per repository in this
 * tab's sessionStorage for the signed-in user (lib/chatTranscripts.js), so they survive a reload but not a sign-out
 * or another user. Restored turns are shown, never sent again as follow-up history. The backend stores no chat history.
 *
 * Follow-ups: each question after the first sends the last 3 completed turns of the current thread
 * (context/chatHistory.js). "New conversation" and switching to another repository start a new context:
 * turns before that point are never sent again, although the transcript stays visible.
 */

let turnSeq = 0;

function toResult(done) {
  return {
    found: Boolean(done?.found),
    grounded: Boolean(done?.grounded),
    citations: Array.isArray(done?.citations) ? done.citations : [],
    usage: done?.usage ?? null,
    model: done?.model ?? null,
    latencyMs: typeof done?.latencyMs === 'number' ? done.latencyMs : null,
    answeredBy: done?.answeredBy ?? null,
    truncated: done?.truncated === true,
    // Up to 3 follow-up questions the backend built from the cited code (strings only)
    suggestions: Array.isArray(done?.suggestions) ? done.suggestions.filter((q) => typeof q === 'string').slice(0, 3) : [],
  };
}

export function LiveChatProvider({ children }) {
  const [threads, setThreads] = useState({}); // repoId -> turns[]
  const [activeCitation, setActiveCitation] = useState(null); // { turnId, citationId }
  const controllers = useRef(new Map()); // turnId -> AbortController
  const alive = useRef(true);
  // The committed threads, for building a follow-up's history outside a state updater.
  const threadsRef = useRef(threads);
  // repoId -> index of the first turn of the current history context.
  const historyFrom = useRef({});

  useEffect(() => {
    threadsRef.current = threads;
  }, [threads]);

  // Restore this user's saved transcripts once the profile is known, then keep saving the finished turns.
  const { profile } = useAuth() ?? {};
  const userId = profile?.id ?? null;
  const restoredFor = useRef(null);
  useEffect(() => {
    if (userId == null || restoredFor.current === userId) return;
    restoredFor.current = userId;
    const saved = loadChatTranscripts(userId);
    if (!Object.keys(saved).length) return;
    setThreads((all) => {
      const next = { ...all };
      for (const [repoId, turns] of Object.entries(saved)) {
        if (next[repoId]?.length) continue;          // something was already asked here: keep it
        next[repoId] = turns;
        historyFrom.current[repoId] = turns.length;  // restored turns are not sent again as history
      }
      return next;
    });
  }, [userId]);
  useEffect(() => {
    if (userId == null || restoredFor.current !== userId) return;
    const busy = Object.values(threads).some((turns) => turns.some((t) => t.status === 'retrieving' || t.status === 'streaming'));
    if (!busy) saveChatTranscripts(userId, threads);
  }, [userId, threads]);

  // Tokens are collected and applied once per animation frame, not one state update per token.
  const pendingText = useRef(new Map()); // "repoId|turnId" -> {repoId, turnId, text}
  const frame = useRef(null);

  const flushTokens = useCallback(() => {
    cancelFrame(frame.current);
    frame.current = null;
    const pending = pendingText.current;
    if (!pending.size || !alive.current) {
      pending.clear();
      return;
    }
    const batch = [...pending.values()];
    pending.clear();
    setThreads((all) => {
      const next = { ...all };
      for (const { repoId, turnId, text } of batch) {
        next[repoId] = (next[repoId] ?? []).map((t) => {
          if (t.id !== turnId || (t.status !== 'retrieving' && t.status !== 'streaming')) return t;
          // an older backend sends no writing step: mark it when the first text arrives
          const steps = (t.steps ?? []).some((st) => st.stage === 'writing')
            ? t.steps
            : mergeStatus(t.steps, { stage: 'writing', detail: null, elapsedMs: Date.now() - (t.startedAt ?? Date.now()) });
          return { ...t, status: 'streaming', text: t.text + text, steps };
        });
      }
      return next;
    });
  }, []);

  const queueToken = useCallback(
    (repoId, turnId, piece) => {
      const key = `${repoId}|${turnId}`;
      const entry = pendingText.current.get(key);
      if (entry) entry.text += piece;
      else pendingText.current.set(key, { repoId, turnId, text: piece });
      if (!frame.current) frame.current = nextFrame(flushTokens);
    },
    [flushTokens],
  );

  const updateTurn = useCallback((repoId, turnId, patch) => {
    if (!alive.current) return;
    setThreads((all) => ({
      ...all,
      [repoId]: (all[repoId] ?? []).map((t) => (t.id === turnId ? { ...t, ...(typeof patch === 'function' ? patch(t) : patch) } : t)),
    }));
  }, []);

  const send = useCallback(
    (repoId, question, attachment) => {
      const id = `t${++turnSeq}`;
      // The preview is shown in this turn only; chatTranscripts keeps the file name, never the image
      const image = attachment?.image ? { name: attachment.image.name, preview: attachment.image.preview ?? null } : null;
      const controller = new AbortController();
      controllers.current.set(id, controller);
      const history = buildHistory(threadsRef.current[repoId] ?? [], historyFrom.current[repoId] ?? 0);
      setActiveCitation(null); // the evidence panel moves to the new turn, never stays on an earlier answer
      setThreads((all) => ({
        ...all,
        [repoId]: [
          ...(all[repoId] ?? []),
          { id, question, image, status: 'retrieving', text: '', meta: null, result: null, error: null, steps: [], startedAt: Date.now() },
        ],
      }));

      const fail = (error) => {
        flushTokens();
        updateTurn(repoId, id, { status: 'error', error });
      };

      streamChat({
        repoId,
        question,
        history,
        imageText: attachment?.imageText,
        signal: controller.signal,
        onStatus: (status) => updateTurn(repoId, id, (t) => ({ steps: mergeStatus(t.steps, status) })),
        onMeta: (meta) => updateTurn(repoId, id, { status: 'streaming', meta }),
        onToken: (piece) => queueToken(repoId, id, piece),
        onDone: (done) => {
          flushTokens();
          const result = toResult(done);
          updateTurn(repoId, id, (t) => ({ status: 'done', text: typeof done?.answer === 'string' ? done.answer : t.text, result }));
          if (alive.current && result.citations.length) setActiveCitation({ turnId: id, citationId: result.citations[0].id });
        },
        onError: (event) =>
          fail({ code: event?.code ?? 'STREAM_ERROR', message: event?.message ?? 'The answer could not be completed.', retryAfterSeconds: null }),
      })
        .then(({ terminal }) => {
          if (!terminal) fail({ code: 'STREAM_INTERRUPTED', message: 'The connection closed before the answer was complete.', retryAfterSeconds: null });
        })
        .catch((error) => {
          if (error?.name === 'AbortError') return; // stop() already marked the turn
          fail({ code: error?.code ?? 'UNKNOWN_ERROR', message: error?.message ?? 'The answer could not be started.', retryAfterSeconds: error?.retryAfterSeconds ?? null });
        })
        .finally(() => controllers.current.delete(id));
      return id;
    },
    [updateTurn, queueToken, flushTokens],
  );

  const stop = useCallback(
    (repoId, turnId) => {
      controllers.current.get(turnId)?.abort();
      controllers.current.delete(turnId);
      flushTokens(); // text that already arrived stays visible
      updateTurn(repoId, turnId, (t) => (t.status === 'retrieving' || t.status === 'streaming' ? { status: 'stopped' } : {}));
    },
    [updateTurn, flushTokens],
  );

  const clear = useCallback((repoId) => {
    setThreads((all) => {
      (all[repoId] ?? []).forEach((t) => {
        controllers.current.get(t.id)?.abort();
        controllers.current.delete(t.id);
      });
      return { ...all, [repoId]: [] };
    });
    historyFrom.current[repoId] = 0;
    setActiveCitation(null);
  }, []);

  /** A new history context for this repository (after switching to it): earlier turns are not sent again. */
  const resetHistory = useCallback((repoId) => {
    historyFrom.current[repoId] = (threadsRef.current[repoId] ?? []).length;
  }, []);

  useEffect(() => {
    alive.current = true;
    const map = controllers.current;
    return () => {
      alive.current = false;
      map.forEach((c) => c.abort());
      map.clear();
    };
  }, []);

  const value = useMemo(
    () => ({ isLive: true, threads, send, stop, clear, resetHistory, activeCitation, setActiveCitation }),
    [threads, send, stop, clear, resetHistory, activeCitation],
  );
  return <ChatContext.Provider value={value}>{children}</ChatContext.Provider>;
}
