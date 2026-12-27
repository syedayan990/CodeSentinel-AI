import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { pickScriptedAnswer } from '../data/chatScripts';
import { ChatContext } from './chatStore';
import { mergeStatus } from '../lib/chatSteps';

/*
 * DEMO Code Chat (simulated, no network). It mimics the event order of POST /api/chat/stream (meta, then tokens, then
 * done) using scripted answers, so the UI can later be pointed at services/chatStream.js unchanged.
 *
 * State lives here rather than in the page so an answer keeps streaming while you navigate away,
 * and each repository keeps its own transcript.
 */

let turnSeq = 0;

function tokenize(text) {
  // Word-sized pieces with their trailing whitespace, like a model's token stream
  return text.match(/\S+\s*|\s+/g) ?? [];
}

export function DemoChatProvider({ children }) {
  const [threads, setThreads] = useState({}); // repoId -> turns[]
  const [activeCitation, setActiveCitation] = useState(null); // { turnId, citationId }
  const timers = useRef(new Map()); // turnId -> timeout id

  const updateTurn = useCallback((repoId, turnId, patch) => {
    setThreads((all) => ({
      ...all,
      [repoId]: (all[repoId] ?? []).map((t) => (t.id === turnId ? { ...t, ...(typeof patch === 'function' ? patch(t) : patch) } : t)),
    }));
  }, []);

  const schedule = useCallback((turnId, fn, ms) => {
    const id = setTimeout(() => {
      timers.current.delete(turnId);
      fn();
    }, ms);
    timers.current.set(turnId, id);
  }, []);

  const send = useCallback(
    (repoId, question) => {
      const id = `t${++turnSeq}`;
      const script = pickScriptedAnswer(question);
      const pieces = tokenize(script.answer);
      const started = performance.now();

      setActiveCitation(null); // the evidence panel moves to the new turn, never stays on an earlier answer
      setThreads((all) => ({
        ...all,
        [repoId]: [...(all[repoId] ?? []), { id, question, status: 'retrieving', text: '', meta: null, result: null, steps: [], startedAt: Date.now() }],
      }));

      // Phase I: the same live steps as the backend's status events, with scripted timings
      const step = (stage, detail = null) =>
        updateTurn(repoId, id, (t) => ({ steps: mergeStatus(t.steps, { stage, detail, elapsedMs: Math.round(performance.now() - started) }) }));
      const files = new Set((script.citations ?? []).map((c) => c.filePath)).size;
      step('understanding');

      // 1. "meta" event: retrieval finished
      const startMeta = () => {
        schedule(
          id,
          () => {
          updateTurn(repoId, id, { status: 'streaming', meta: script.retrieval });

          // 2. "token" events
          let i = 0;
          const pump = () => {
            const burst = 1 + Math.floor(Math.random() * 3);
            const chunk = pieces.slice(i, i + burst).join('');
            i += burst;
            updateTurn(repoId, id, (t) => ({
              text: t.text + chunk,
              steps: t.steps?.some((st) => st.stage === 'writing')
                ? t.steps
                : mergeStatus(t.steps, { stage: 'writing', detail: null, elapsedMs: Math.round(performance.now() - started) }),
            }));
            if (i < pieces.length) {
              schedule(id, pump, script.llmCalled ? 22 + Math.random() * 38 : 8);
            } else {
              // 3. "done" event
              schedule(
                id,
                () => {
                  const { keywords: _k, ...result } = script;
                  updateTurn(repoId, id, {
                    status: 'done',
                    result: { ...result, latencyMs: Math.max(script.latencyMs, Math.round(performance.now() - started)) },
                  });
                  if (result.citations.length) setActiveCitation({ turnId: id, citationId: result.citations[0].id });
                },
                120,
              );
            }
          };
          pump();
          },
          script.llmCalled ? 450 : 50,
        );
      };
      schedule(
        id,
        () => {
          step('searching');
          schedule(
            id,
            () => {
              step('reading', { excerpts: script.retrieval?.excerptsSent ?? 0, files });
              schedule(
                id,
                () => {
                  if (script.llmCalled) step('thinking');
                  startMeta();
                },
                200,
              );
            },
            250,
          );
        },
        150,
      );
      return id;
    },
    [schedule, updateTurn],
  );

  const stop = useCallback(
    (repoId, turnId) => {
      clearTimeout(timers.current.get(turnId));
      timers.current.delete(turnId);
      updateTurn(repoId, turnId, { status: 'stopped' });
    },
    [updateTurn],
  );

  const clear = useCallback((repoId) => {
    setThreads((all) => {
      (all[repoId] ?? []).forEach((t) => {
        clearTimeout(timers.current.get(t.id));
        timers.current.delete(t.id);
      });
      return { ...all, [repoId]: [] };
    });
    setActiveCitation(null);
  }, []);

  useEffect(() => {
    const map = timers.current;
    return () => map.forEach(clearTimeout);
  }, []);

  const value = useMemo(
    () => ({ isLive: false, threads, send, stop, clear, activeCitation, setActiveCitation }),
    [threads, send, stop, clear, activeCitation],
  );
  return <ChatContext.Provider value={value}>{children}</ChatContext.Provider>;
}
