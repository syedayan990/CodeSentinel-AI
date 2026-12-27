import { createContext, useContext } from 'react';

/*
 * Shared shape of DemoChat.jsx (scripted) and LiveChat.jsx (POST /api/chat/stream):
 *   isLive, threads {repoId: turns[]}, send(repoId, question), stop(repoId, turnId), clear(repoId),
 *   activeCitation {turnId, citationId}, setActiveCitation
 * A turn: {id, question, status: 'retrieving'|'streaming'|'done'|'stopped'|'error', text, meta, result, error}
 * Transcripts live in memory only in both modes: they are not saved anywhere.
 */
export const ChatContext = createContext(null);

export function useChat() {
  return useContext(ChatContext);
}
