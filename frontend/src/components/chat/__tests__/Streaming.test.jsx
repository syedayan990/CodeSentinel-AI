import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, render, renderHook } from '@testing-library/react';
import { AnswerText } from '../AnswerText';
import { useTypewriter, MAX_LAG_S } from '../useTypewriter';
import { PreferencesProvider } from '../../../context/PreferencesContext';
import { streamingView } from '../../../lib/answerMarkdown';
import { mergeStatus, stepLabel, workedSummary } from '../../../lib/chatSteps';

const CITATIONS = [
  { id: 1, filePath: 'src/gw/GatewayController.java', startLine: 1, endLine: 40, symbol: null, url: 'https://x/1' },
  { id: 2, filePath: 'src/an/AnalyticsConsumer.java', startLine: 1, endLine: 40, symbol: null, url: 'https://x/2' },
];

const ANSWER = `This repository is an API gateway with an analytics pipeline [1][2].

### Purpose
It routes client requests with **low latency** and *careful* \`RateLimiter\` checks [1].

### Main components
- **Gateway**: \`GatewayController\` forwards each request [1].
- **Analytics**: \`AnalyticsConsumer\` reads usage events [2].

| Service | Role |
|---|---|
| gateway | routing [1] |
| analytics | usage events [2] |

Not shown in the indexed code: the alert rules.`;

function renderStreaming(text, streaming = true) {
  return render(
    <PreferencesProvider>
      <AnswerText text={text} citations={CITATIONS} streaming={streaming} />
    </PreferencesProvider>,
  );
}

/** The text a reader sees: no code-highlight markup, no hidden labels. */
function visible(container) {
  return container.querySelector('.prose')?.textContent ?? '';
}

describe('streaming display: incomplete Markdown is never shown raw (Phase I)', () => {
  it('no raw ###, **, |, backtick or open [n at any prefix of a structured answer', () => {
    for (let n = 1; n <= ANSWER.length; n++) {
      const { container, unmount } = renderStreaming(ANSWER.slice(0, n));
      const text = visible(container);
      expect(text, `prefix ${n}`).not.toMatch(/#{2,}/);
      expect(text, `prefix ${n}`).not.toContain('**');
      expect(text, `prefix ${n}`).not.toContain('|');
      expect(text, `prefix ${n}`).not.toContain('`');
      expect(text, `prefix ${n}`).not.toMatch(/\[\d*$/);
      expect(container.querySelectorAll('.prose > .caret, .prose .caret').length, `one cursor at prefix ${n}`).toBeLessThanOrEqual(1);
      unmount();
    }
  });

  it('a heading shows as a heading as soon as its text begins', () => {
    const { container } = renderStreaming('Intro [1].\n\n### Pur');
    expect(container.querySelector('h3')).toHaveTextContent('Pur');
  });

  it('an unclosed **bold** or `code` shows its text without the markers', () => {
    expect(streamingView('The **Gateway hand').text).toBe('The Gateway hand');
    expect(streamingView('Uses `RateLim').text).toBe('Uses RateLim');
    expect(streamingView('A *care').text).toBe('A care');
    expect(streamingView('- item one').text).toBe('- item one'); // a list marker is not an emphasis marker
  });

  it('a table appears once its separator row is complete, then only complete rows', () => {
    expect(streamingView('| a | b |\n|--').pendingTable).toBe(true);
    const ready = streamingView('| a | b |\n|---|---|\n| 1 | 2 |\n| 3 |');
    expect(ready.pendingTable).toBe(true);
    expect(ready.text).toBe('| a | b |\n|---|---|\n| 1 | 2 |');
    expect(streamingView('| a | b |\n|---|---|\n| 1 | 2 |').pendingTable).toBe(false);
  });

  it('the gap note appears only once its marker is complete', () => {
    expect(streamingView('Done [1].\nNot shown in the ind').text).toBe('Done [1].\n');
    expect(streamingView('Done [1].\nNot shown in the indexed code: x').text).toContain('Not shown in the indexed code: x');
  });

  it('done with the same text does not re-mount the blocks already shown', () => {
    const view = renderStreaming(ANSWER, true);
    const heading = view.container.querySelector('h3');
    const table = view.container.querySelector('table');
    view.rerender(
      <PreferencesProvider>
        <AnswerText text={ANSWER} citations={CITATIONS} streaming={false} />
      </PreferencesProvider>,
    );
    expect(view.container.querySelector('h3')).toBe(heading);
    expect(view.container.querySelector('table')).toBe(table);
    expect(view.container.querySelector('.caret')).toBeNull();
  });
});

describe('typewriter (Phase I)', () => {
  afterEach(() => vi.useRealTimers());

  function fake() {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'requestAnimationFrame', 'cancelAnimationFrame', 'performance', 'Date'] });
  }

  it('reveals gradually, then catches up within ~300 ms however large the buffer', () => {
    fake();
    const big = 'word '.repeat(400); // 2,000 characters arrive at once
    const { result } = renderHook(({ t }) => useTypewriter(t, true, false), { initialProps: { t: big } });
    expect(result.current.length).toBe(0);
    act(() => vi.advanceTimersByTime(50));
    expect(result.current.length).toBeGreaterThan(0);
    expect(result.current.length).toBeLessThan(big.length);
    act(() => vi.advanceTimersByTime(MAX_LAG_S * 1000 + 120));
    expect(result.current).toBe(big);
  });

  it('reveals whole words where possible', () => {
    fake();
    const text = 'alpha beta gamma delta epsilon zeta eta theta iota kappa';
    const { result } = renderHook(() => useTypewriter(text, true, false));
    for (let i = 0; i < 20 && result.current.length < text.length; i++) {
      act(() => vi.advanceTimersByTime(17));
      const shown = result.current;
      expect(shown.length === text.length || /\s/.test(text[shown.length]), JSON.stringify(shown)).toBe(true);
    }
  });

  it('shows everything at once with reduced motion, when not streaming, and when the text is replaced', () => {
    const a = renderHook(() => useTypewriter('All of it at once.', true, true));
    expect(a.result.current).toBe('All of it at once.');
    const b = renderHook(() => useTypewriter('Done text.', false, false));
    expect(b.result.current).toBe('Done text.');
    fake();
    const c = renderHook(({ t, on }) => useTypewriter(t, on, false), { initialProps: { t: 'Sorry, this is', on: true } });
    act(() => vi.advanceTimersByTime(400));
    expect(c.result.current).toBe('Sorry, this is');
    // the done event replaced the streamed text (a not-found answer): swapped in place, at once
    c.rerender({ t: 'This question is not about this repository.', on: false });
    expect(c.result.current).toBe('This question is not about this repository.');
  });
});

describe('step helpers (Phase I)', () => {
  it('a repeated thinking status only moves its clock', () => {
    let steps = mergeStatus([], { stage: 'understanding', elapsedMs: 3 });
    steps = mergeStatus(steps, { stage: 'reading', detail: { excerpts: 12, files: 7 }, elapsedMs: 900 });
    steps = mergeStatus(steps, { stage: 'thinking', elapsedMs: 950 });
    steps = mergeStatus(steps, { stage: 'thinking', elapsedMs: 2950 });
    expect(steps.map((s) => s.stage)).toEqual(['understanding', 'reading', 'thinking']);
    expect(steps[2]).toMatchObject({ elapsedMs: 2950, startedMs: 950 });
    expect(mergeStatus(steps, { stage: 'bogus' })).toBe(steps);
  });

  it('labels and the "Worked for" summary', () => {
    expect(stepLabel({ stage: 'reading', detail: { excerpts: 12, files: 7 } }, false)).toBe('Read 12 excerpts from 7 files');
    expect(stepLabel({ stage: 'reading', detail: { excerpts: 1, files: 1 } }, true)).toBe('Reading 1 excerpt from 1 file');
    expect(stepLabel({ stage: 'thinking' }, true)).toBe('Thinking…');
    const steps = [
      { stage: 'reading', detail: { excerpts: 12, files: 7 }, startedMs: 900 },
      { stage: 'writing', detail: null, startedMs: 6200 },
    ];
    expect(workedSummary(steps)).toBe('Worked for 6.2 s, read 7 files');          // Phase M wording
  });
});
