/*
 * The earlier turns a follow-up question sends (POST /api/chat/stream, ChatRequest.history).
 *
 * Rules (they match the backend's validation, so a long answer never causes a 400):
 *  - only turns whose status is 'done' (never 'error', 'stopped' or one still running);
 *  - the last MAX_HISTORY_TURNS of them, oldest first;
 *  - each question cut to MAX_QUESTION_CHARS and each answer to MAX_ANSWER_CHARS (UTF-16 units, as Java counts
 *    String length), never splitting a surrogate pair;
 *  - nothing at all for the first question of a conversation (the caller then omits the field).
 * Nothing is stored server-side; the transcript lives in this tab only.
 */

export const MAX_HISTORY_TURNS = 3;
export const MAX_QUESTION_CHARS = 2000;
export const MAX_ANSWER_CHARS = 4000;

export function cut(text, max) {
  if (typeof text !== 'string') return '';
  if (text.length <= max) return text;
  let end = max;
  const code = text.charCodeAt(end - 1);
  if (code >= 0xd800 && code <= 0xdbff) end -= 1; // do not split a surrogate pair
  return text.slice(0, end);
}

/**
 * @param {Array<{status: string, question: string, text: string}>} turns the thread, oldest first
 * @param {number} fromIndex turns before this index belong to an earlier context (see resetHistory)
 * @returns {Array<{question: string, answer: string}>}
 */
export function buildHistory(turns, fromIndex = 0) {
  if (!Array.isArray(turns)) return [];
  return turns
    .slice(Math.max(0, fromIndex))
    .filter((t) => t?.status === 'done' && typeof t.question === 'string' && t.question.trim())
    .slice(-MAX_HISTORY_TURNS)
    .map((t) => ({ question: cut(t.question, MAX_QUESTION_CHARS), answer: cut(t.text ?? '', MAX_ANSWER_CHARS) }));
}
