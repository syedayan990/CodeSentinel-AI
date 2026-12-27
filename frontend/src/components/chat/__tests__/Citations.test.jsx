import { describe, expect, it, vi } from 'vitest';
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { AnswerText } from '../AnswerText';
import { PreferencesProvider } from '../../../context/PreferencesContext';
import { citationUnit, sourceLabels } from '../../../lib/answerMarkdown';

const cite = (id, filePath, startLine, endLine) => ({ id, filePath, startLine, endLine, symbol: null, url: `https://x/${id}` });
const CITATIONS = [
  cite(1, 'src/gw/GatewayController.java', 12, 40),
  cite(2, 'src/gw/GatewayController.java', 50, 70),
  cite(4, 'deploy/compose.yaml', 1, 30),
  cite(5, 'src/an/AnalyticsConsumer.java', 8, 22),
  { id: 8, filePath: 'repository-map', startLine: 0, endLine: 0, symbol: null, url: null },
];

function renderAnswer(text, props = {}) {
  return render(
    <PreferencesProvider>
      <AnswerText text={text} citations={CITATIONS} {...props} />
    </PreferencesProvider>,
  );
}

/** Prose text without the chips (their counts and hover lists). */
function proseText(el) {
  const clone = el.cloneNode(true);
  clone.querySelectorAll('.source-chip-wrap, .cite-run').forEach((n) => n.remove());
  return clone.textContent;
}

describe('compact citations (Phase I default)', () => {
  it('shows no numbers in the text and one chip after the paragraph, after its final punctuation', () => {
    const { container } = renderAnswer('Requests flow from the gateway to analytics [1][4]. Usage is stored [5].');
    const p = container.querySelector('p');
    expect(proseText(p)).toBe('Requests flow from the gateway to analytics. Usage is stored.');
    const chips = within(p).getAllByRole('button');
    expect(chips).toHaveLength(1);
    expect(chips[0]).toHaveAccessibleName('Sources: GatewayController.java, compose.yaml, AnalyticsConsumer.java');
    expect(chips[0]).toHaveTextContent('3');
    // the chip comes after the sentence's final "." (never a lone "." after it)
    expect(p.lastElementChild).toHaveClass('source-chip-wrap');
  });

  it('counts distinct sources and lists every cited range on hover / focus', () => {
    const { container } = renderAnswer('Both handlers live in the gateway [1][2] and the map [8].');
    const chip = within(container).getByRole('button', { name: 'Sources: GatewayController.java, Repository map' });
    expect(chip).toHaveTextContent('2');                                    // two files: gateway + map
    const pop = within(container).getByRole('tooltip');
    expect(pop).toHaveTextContent('src/gw/GatewayController.java:12–40');
    expect(pop).toHaveTextContent('src/gw/GatewayController.java:50–70');
    expect(pop).toHaveTextContent('Repository map');
  });

  it('gives each list item and each table row its own chip', () => {
    const { container } = renderAnswer(
      [
        '- Gateway routes requests [1].',
        '- Compose starts the services [4].',
        '- Nothing cited here.',
        '',
        '| Service | Role |',
        '|---|---|',
        '| gateway | routing [1] |',
        '| analytics | usage [5][4] |',
      ].join('\n'),
    );
    const items = container.querySelectorAll('li');
    expect(within(items[0]).getAllByRole('button')).toHaveLength(1);
    expect(within(items[1]).getByRole('button')).toHaveAccessibleName('Sources: compose.yaml');
    expect(within(items[2]).queryByRole('button')).toBeNull();
    const rows = container.querySelectorAll('tbody tr');
    expect(within(rows[0]).getByRole('button')).toHaveAccessibleName('Sources: GatewayController.java');
    expect(within(rows[1]).getByRole('button')).toHaveTextContent('2');
    expect(proseText(container.querySelector('table'))).not.toMatch(/\[|\]/);
  });

  it('a click selects the first of those sources and the chip is keyboard reachable', async () => {
    const user = userEvent.setup();
    const onCite = vi.fn();
    renderAnswer('Requests flow from the gateway to analytics [4][1].', { onCite, activeId: 1 });
    const chip = screen.getByRole('button', { name: /^Sources:/ });
    await user.tab();
    expect(chip).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(onCite).toHaveBeenCalledWith(4);
    expect(chip).toHaveClass('is-active');                                  // one of its sources is selected
  });

  it('leaves code spans and subscripts alone', () => {
    expect(citationUnit('Use `arr[1]` and items[0] here [1].').text).toBe('Use `arr[1]` and items[0] here.');
    expect(citationUnit('Use `arr[1]` and items[0] here [1].').ids).toEqual([1]);
  });
});

describe('inline citation numbers (Settings option)', () => {
  it('moves the pills after the sentence\'s final punctuation', () => {
    const { container } = renderAnswer('Requests flow to analytics [1][4]. Then stored [5].', { citationMode: 'inline' });
    const p = container.querySelector('p');
    const runs = p.querySelectorAll('.cite-run');
    expect(runs).toHaveLength(2);
    expect(runs[0].previousSibling.textContent.endsWith('analytics.')).toBe(true);
    expect(within(runs[0]).getAllByRole('button').map((b) => b.textContent)).toEqual(['1', '4']);
    expect(container.querySelector('.source-chip-wrap')).toBeNull();
  });

  it('follows the preference when no mode is given', () => {
    localStorage.setItem('codesentinel.preferences', JSON.stringify({ motion: 'reduced', citationNumbers: true }));
    const { container } = renderAnswer('Requests flow to analytics [1].');
    expect(container.querySelector('.cite-run')).not.toBeNull();
    expect(container.querySelector('.source-chip-wrap')).toBeNull();
  });
});

describe('citations while streaming (Phase I)', () => {
  const ANSWER = 'Intro sentence for the answer [1].\n\n- First item [4].\n- Second item [5].\n\nClosing words [1][2].';

  it('a paragraph or item gets its chip only once it is complete', () => {
    // the last item is still being written: no chip yet, earlier blocks have theirs
    const open = renderAnswer('Intro sentence for the answer [1].\n\n- First item [4].\n- Second item [5]', { streaming: true });
    const items = open.container.querySelectorAll('li');
    expect(within(items[0]).getByRole('button')).toHaveAccessibleName('Sources: compose.yaml');
    expect(within(items[1]).queryByRole('button')).toBeNull();
    expect(within(open.container.querySelector('p')).getByRole('button')).toBeInTheDocument();
    open.unmount();

    // a paragraph still being written has no chip; once the next block starts it gets one
    const writing = renderAnswer('Closing words [1][2].', { streaming: true });
    expect(writing.container.querySelector('.source-chip-wrap')).toBeNull();
    writing.rerender(
      <PreferencesProvider>
        <AnswerText text={'Closing words [1][2].\n\nNext'} citations={CITATIONS} streaming />
      </PreferencesProvider>,
    );
    expect(writing.container.querySelector('p .source-chip-wrap')).not.toBeNull();
  });

  it('never shows a partial marker in either mode, at any prefix', () => {
    for (const mode of ['compact', 'inline']) {
      for (let n = 1; n <= ANSWER.length; n++) {
        const { container, unmount } = renderAnswer(ANSWER.slice(0, n), { streaming: true, citationMode: mode });
        const text = proseText(container.querySelector('.prose'));
        expect(text, `${mode} prefix ${n}`).not.toMatch(/\[\d*$|\[\d+(,\s*\d*)*$/);
        if (mode === 'compact') expect(text, `compact prefix ${n}`).not.toMatch(/[[\]]/);
        unmount();
      }
    }
  });
});

describe('Sources row labels (Phase I)', () => {
  it('adds the folder when two cited files share a name', () => {
    const labels = sourceLabels(['Analytics-Service/pom.xml', 'API-Management-Service/pom.xml', 'gateway/src/App.java']);
    expect(labels.get('Analytics-Service/pom.xml')).toBe('Analytics-Service/pom.xml');
    expect(labels.get('API-Management-Service/pom.xml')).toBe('API-Management-Service/pom.xml');
    expect(labels.get('gateway/src/App.java')).toBe('App.java');
    const deep = sourceLabels(['a/x/conf/app.yml', 'b/x/conf/app.yml']);
    expect(deep.get('a/x/conf/app.yml')).toBe('a/x/conf/app.yml');
    expect(deep.get('b/x/conf/app.yml')).toBe('b/x/conf/app.yml');
  });
});
