import { describe, expect, it } from 'vitest';
import { MAX_CHARS, MAX_TURNS, clearChatTranscripts, loadChatTranscripts, saveChatTranscripts } from '../chatTranscripts';

const turn = (i, extra = {}) => ({
  id: `t${i}`,
  question: `Question ${i}?`,
  status: 'done',
  text: `Answer ${i} [1].`,
  meta: { excerpts: 2 },
  result: { found: true, citations: [{ id: 1, filePath: 'a/B.java' }] },
  error: null,
  steps: [{ stage: 'searching' }],
  startedAt: 1,
  ...extra,
});

describe('chat transcripts in sessionStorage (Phase K, decision 5)', () => {
  it('keeps the last 20 finished turns per repository for the user, with fresh ids', () => {
    const turns = Array.from({ length: 25 }, (_, i) => turn(i));
    saveChatTranscripts(7, { 11: [...turns, turn(99, { status: 'streaming' })] });

    const saved = loadChatTranscripts(7);
    expect(saved['11']).toHaveLength(MAX_TURNS);
    expect(saved['11'][0].question).toBe('Question 5?');
    expect(saved['11'].at(-1).question).toBe('Question 24?');        // the streaming turn is not saved
    expect(saved['11'].map((t) => t.id)).toEqual(Array.from({ length: 20 }, (_, i) => `saved-11-${i}`));
  });

  it('never stores tokens or anything outside the shown turn', () => {
    saveChatTranscripts(7, { 11: [turn(1, { accessToken: 'eyJhbGciOi.secret.sig', headers: { Authorization: 'Bearer x' } })] });
    const raw = sessionStorage.getItem('codesentinel.chat.v1.7');
    expect(raw).not.toMatch(/eyJhbGciOi|Bearer|accessToken|Authorization/);
    expect(Object.keys(localStorage).some((k) => k.startsWith('codesentinel.chat'))).toBe(false);
  });

  it('another user signing in in this tab drops the previous user\'s transcripts', () => {
    saveChatTranscripts(7, { 11: [turn(1)] });
    expect(loadChatTranscripts(8)).toEqual({});
    expect(sessionStorage.getItem('codesentinel.chat.v1.7')).toBeNull();
  });

  it('ignores corrupted, foreign-shaped or oversized data safely', () => {
    sessionStorage.setItem('codesentinel.chat.v1.7', '{not json');
    expect(loadChatTranscripts(7)).toEqual({});
    expect(sessionStorage.getItem('codesentinel.chat.v1.7')).toBeNull();

    sessionStorage.setItem('codesentinel.chat.v1.7', JSON.stringify({ v: 1, threads: { 11: [{ question: 5 }, turn(2)], x: [turn(3)] } }));
    expect(loadChatTranscripts(7)).toEqual({ 11: [expect.objectContaining({ question: 'Question 2?' })] });

    sessionStorage.setItem('codesentinel.chat.v1.7', 'x'.repeat(MAX_CHARS + 1));
    expect(loadChatTranscripts(7)).toEqual({});
  });

  it('drops the oldest turns when the data would be too large', () => {
    const big = 'y'.repeat(200_000);
    saveChatTranscripts(7, { 11: Array.from({ length: 12 }, (_, i) => turn(i, { text: big })) });
    const raw = sessionStorage.getItem('codesentinel.chat.v1.7');
    expect(raw.length).toBeLessThanOrEqual(MAX_CHARS);
    expect(loadChatTranscripts(7)['11'].at(-1).question).toBe('Question 11?');
  });

  it('sign-out clears every saved transcript', () => {
    saveChatTranscripts(7, { 11: [turn(1)] });
    sessionStorage.setItem('unrelated', 'kept');
    clearChatTranscripts();
    expect(sessionStorage.getItem('codesentinel.chat.v1.7')).toBeNull();
    expect(sessionStorage.getItem('unrelated')).toBe('kept');
  });
});
