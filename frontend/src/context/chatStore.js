import { createContext, useContext } from 'react';

/*
 * Shared shape of DemoChat.jsx (scripted) and LiveChat.jsx (POST /api/chat/stream):
 *   isLive, threads {repoId: turns[]}, send(repoId, question, attachment?), stop(repoId, turnId), clear(repoId),
 *   activeCitation {turnId, citationId}, setActiveCitation
 * A turn: {id, question, image?, status: 'retrieving'|'streaming'|'done'|'stopped'|'error', text, meta, result, error}
 * image is {name, preview} for display only (live mode); the preview is never sent or saved.
 * Transcripts live in memory only in both modes: they are not saved anywhere.
 */
export const ChatContext = createContext(null);

export function useChat() {
  return useContext(ChatContext);
}
