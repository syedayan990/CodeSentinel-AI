import {describe, expect, it} from 'vitest';
import {buildHistory, cut, MAX_ANSWER_CHARS, MAX_HISTORY_TURNS, MAX_QUESTION_CHARS} from '../chatHistory';

const done = (q, a) => ({status: 'done', question: q, text: a});

describe('follow-up history (ChatRequest.history)', () => {
    it('is empty for the first question', () => {
        expect(buildHistory([])).toEqual([]);
        expect(buildHistory(undefined)).toEqual([]);
    });

    it('keeps only the last 3 done turns, oldest first, skipping error, stopped and running turns', () => {
        const turns = [
            done('q1', 'a1'),
            done('q2', 'a2'),
            {status: 'error', question: 'q3', text: '', error: {code: 'LLM_UNAVAILABLE'}},
            done('q4', 'a4'),
            {status: 'stopped', question: 'q5', text: 'half'},
            done('q6', 'a6'),
            {status: 'streaming', question: 'q7', text: 'still writing'},
        ];
        expect(MAX_HISTORY_TURNS).toBe(3);
        expect(buildHistory(turns)).toEqual([
            {question: 'q2', answer: 'a2'},
            {question: 'q4', answer: 'a4'},
            {question: 'q6', answer: 'a6'},
        ]);
    });

    it('trims each question to 2,000 and each answer to 4,000 characters so the request is never rejected', () => {
        const longQ = 'q'.repeat(2500);
        const longA = 'a'.repeat(9000);
        const [turn] = buildHistory([done(longQ, longA)]);
        expect(turn.question).toHaveLength(MAX_QUESTION_CHARS);
        expect(turn.answer).toHaveLength(MAX_ANSWER_CHARS);
        expect(MAX_QUESTION_CHARS).toBe(2000);
        expect(MAX_ANSWER_CHARS).toBe(4000);
    });

    it('never splits a surrogate pair when trimming', () => {
        const emoji = '\u{1F600}'; // two UTF-16 units
        const text = 'x'.repeat(3) + emoji;
        expect(cut(text, 4)).toBe('xxx');
        expect(cut(text, 5)).toBe(text);
        expect(cut(null, 5)).toBe('');
    });

    it('only uses turns from the current context (after New conversation or a repository switch)', () => {
        const turns = [done('old1', 'a'), done('old2', 'b'), done('new1', 'c')];
        expect(buildHistory(turns, 2)).toEqual([{question: 'new1', answer: 'c'}]);
        expect(buildHistory(turns, 3)).toEqual([]);
    });

    it('drops a done turn without a question and keeps an empty answer as empty', () => {
        expect(buildHistory([{status: 'done', question: '  ', text: 'x'}, {status: 'done', question: 'q'}]))
            .toEqual([{question: 'q', answer: ''}]);
    });
});
