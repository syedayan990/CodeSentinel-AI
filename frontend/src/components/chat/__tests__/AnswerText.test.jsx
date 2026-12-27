import { describe, expect, it, vi } from 'vitest';
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { AnswerText } from '../AnswerText';
import { PreferencesProvider } from '../../../context/PreferencesContext';
import { citedSources, parseBlocks, parseInline, plainAnswer, splitCells } from '../../../lib/answerMarkdown';

const cite = (id, filePath, startLine = 10, endLine = 20) => ({
  id,
  filePath,
  startLine,
  endLine,
  symbol: null,
  url: `https://github.com/o/r/blob/sha/${filePath}#L${startLine}-L${endLine}`,
});
const CITATIONS = [
  cite(1, 'src/gw/GatewayController.java', 12, 40),
  cite(4, 'deploy/compose.yaml', 1, 30),
  cite(5, 'src/an/AnalyticsConsumer.java', 8, 22),
  { id: 8, filePath: 'repository-map', startLine: 0, endLine: 0, symbol: null, url: null },
  cite(11, 'grafana/dashboards/api.json', 1, 50),
  cite(15, 'prometheus/prometheus.yml', 1, 12),
];

function renderAnswer(text, props = {}) {
  return render(
    <PreferencesProvider>
      <AnswerText text={text} citations={CITATIONS} {...props} />
    </PreferencesProvider>,
  );
}

/** Numbered pills (the Settings option); the default is the compact source chip (Phase I). */
function renderInline(text, props = {}) {
  return renderAnswer(text, { citationMode: 'inline', ...props });
}

describe('AnswerText: Markdown structure (Phase H)', () => {
  it('drops a trailing period from a heading, but not an ellipsis', () => {
    renderAnswer('### Purpose.\nIt routes traffic [1].\n\n#### Main components.\nMore [4].\n\n### Next steps...\nEnd [1].');
    expect(screen.getByRole('heading', { level: 3, name: 'Purpose' })).toBeInTheDocument();
    expect(screen.getByRole('heading', { level: 4, name: 'Main components' })).toBeInTheDocument();
    expect(screen.getByRole('heading', { level: 3, name: 'Next steps...' })).toBeInTheDocument();
  });

  it('renders ### and #### headings, keeping inline formatting inside them', () => {
    const { container } = renderAnswer('Summary first [1].\n\n### Purpose\nIt routes traffic [1].\n\n#### The `Gateway` part\nMore [4].');
    expect(screen.getByRole('heading', { level: 3, name: 'Purpose' })).toHaveClass('answer-h3');
    const h4 = screen.getByRole('heading', { level: 4 });
    expect(h4).toHaveTextContent('The Gateway part');
    expect(within(h4).getByText('Gateway').tagName).toBe('CODE');
    expect(container.querySelectorAll('h3, h4')).toHaveLength(2);
  });

  it('renders numbered lists in order and "-" lists nested one level', () => {
    const { container } = renderAnswer(
      [
        '1. The gateway receives the request [1].',
        '2. It publishes an event to Kafka [4].',
        '   - The topic is configured in compose [4].',
        '   - The consumer reads it [5].',
        '3. Analytics stores the result [5].',
      ].join('\n'),
    );
    const ol = container.querySelector('.prose > ol');
    expect(ol).not.toBeNull();
    const items = ol.querySelectorAll(':scope > li');
    expect(items).toHaveLength(3);
    expect(items[0]).toHaveTextContent('The gateway receives the request');
    const nested = items[1].querySelector(':scope > ul');
    expect(nested).not.toBeNull();
    expect(nested.querySelectorAll('li')).toHaveLength(2);
    expect(items[2]).toHaveTextContent('Analytics stores the result');
  });

  it('keeps the start number of an ordered list that does not begin at 1', () => {
    const { container } = renderAnswer('3. third [1]\n4. fourth [1]');
    expect(container.querySelector('ol')).toHaveAttribute('start', '3');
  });

  it('renders a GitHub table with a header row, alignment and inline content in cells', () => {
    renderInline(
      [
        'The services are listed below [4].',
        '',
        '| Service | Port | Source |',
        '|:---|---:|---|',
        '| `gateway` | 8080 | [4] |',
        '| `analytics` | 8081 | [4][5] |',
      ].join('\n'),
    );
    const table = screen.getByRole('table');
    const headers = within(table).getAllByRole('columnheader');
    expect(headers.map((h) => h.textContent)).toEqual(['Service', 'Port', 'Source']);
    const rows = within(table).getAllByRole('row');
    expect(rows).toHaveLength(3);
    const cells = within(rows[2]).getAllByRole('cell');
    expect(cells[0].querySelector('code')).toHaveTextContent('analytics');
    expect(cells[1]).toHaveStyle({ textAlign: 'right' });
    expect(within(cells[2]).getAllByRole('button')).toHaveLength(2);
  });

  it('shows a "Building table…" placeholder, never raw pipes, until the separator row arrives', () => {
    // Phase I: before, the half-streamed header showed as raw text "| Service | Port |"
    const { container } = renderAnswer('Services [1]:\n\n| Service | Port |', { streaming: true });
    expect(screen.queryByRole('table')).not.toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('Building table…');
    expect(container).not.toHaveTextContent('|');
  });

  it('renders bold, italic and inline code, and leaves snake_case and a * b alone', () => {
    const { container } = renderAnswer('**Gateway** is *fast* and uses `RateLimiter`; the key is max_burst_size and 2 * 3 * 4 [1].');
    expect(container.querySelector('strong')).toHaveTextContent('Gateway');
    expect(container.querySelector('em')).toHaveTextContent('fast');
    expect(container.querySelector('code.inline')).toHaveTextContent('RateLimiter');
    expect(container.querySelector('p')).toHaveTextContent('max_burst_size and 2 * 3 * 4');
    expect(container.querySelectorAll('em')).toHaveLength(1);
  });

  it('keeps the gap line as a muted note at the end of a structured answer', () => {
    renderAnswer('### Purpose\nIt routes traffic [1].\n\nNot shown in the indexed code: the alert rules.');
    const note = screen.getByRole('note');
    expect(note).toHaveClass('answer-gap');
    expect(note).toHaveTextContent('Not shown in the indexed code: the alert rules.');
  });

  it('renders fenced code with the existing code block', () => {
    const { container } = renderAnswer('One step [1]:\n```java\nreturn gateway.forward(request);\n```');
    expect(container.querySelector('pre')).not.toBeNull();
    expect(container).toHaveTextContent('return gateway.forward(request);');   // split into highlight spans
  });
});

describe('AnswerText: citation chips (Phase H)', () => {
  it('renders [1][4][5] as three separate chips, never as "145"', () => {
    const { container } = renderInline('Requests flow from the gateway to analytics [1][4][5].');
    const chips = screen.getAllByRole('button', { name: /^Source \d+:/ });
    expect(chips.map((c) => c.textContent)).toEqual(['1', '4', '5']);
    chips.forEach((c) => expect(c.closest('sup')).not.toBeNull());
    // one run of three separate pill elements; the visual gap is the run's CSS gap (DOM text alone cannot show it)
    const run = container.querySelector('.cite-run');
    expect(run.querySelectorAll(':scope > sup > button.cite')).toHaveLength(3);
  });

  it('renders [8][11][15] and the grouped [1, 4] form as separate chips', () => {
    renderInline('Dashboards read Prometheus [8][11][15]. Both are configured [1, 4].');
    expect(screen.getAllByRole('button', { name: /^Source \d+:/ }).map((c) => c.textContent)).toEqual(['8', '11', '15', '1', '4']);
  });

  it('shows file:start-end on hover, "Repository map" for the map, and keeps the aria-label', () => {
    renderInline('See [4] and the map [8].');
    const file = screen.getByRole('button', { name: 'Source 4: deploy/compose.yaml, lines 1 to 30' });
    expect(file).toHaveAttribute('title', 'deploy/compose.yaml:1-30');
    const map = screen.getByRole('button', { name: 'Source 8: Repository map' });
    expect(map).toHaveAttribute('title', 'Repository map');
  });

  it('calls onCite with the chip id and is keyboard reachable', async () => {
    const user = userEvent.setup();
    const onCite = vi.fn();
    renderInline('A [1][4].', { onCite, activeId: 4 });
    await user.tab();
    expect(screen.getByRole('button', { name: /^Source 1:/ })).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(onCite).toHaveBeenCalledWith(1);
    expect(screen.getByRole('button', { name: /^Source 4:/ })).toHaveClass('is-active');
  });

  it('leaves an unknown citation number and a subscript such as arr[0] as text', () => {
    const { container } = renderInline('Unknown [9] and items[0] here.');
    expect(screen.queryByRole('button')).not.toBeInTheDocument();
    expect(container.querySelector('p')).toHaveTextContent('Unknown [9] and items[0] here.');
  });
});

describe('AnswerText: no HTML injection', () => {
  it('renders markup in an answer as text, never as elements', () => {
    const evil = '<img src=x onerror="alert(1)"> **<script>alert(2)</script>** | <b>x</b> | y |\n|---|---|\n| <iframe> | `<svg onload=1>` |';
    const { container } = renderAnswer(evil);
    expect(container.querySelector('img, script, iframe, svg, b')).toBeNull();
    expect(container).toHaveTextContent('<img src=x onerror="alert(1)">');
    expect(container).toHaveTextContent('<script>alert(2)</script>');
    expect(container).toHaveTextContent('<svg onload=1>');
  });
});

describe('answerMarkdown helpers', () => {
  it('plainAnswer drops citation markers outside code and keeps everything else', () => {
    const text = 'Gateway forwards [1][4]. Arrays use items[0] [5].\n```java\nint a = b[1];\n```\n- uses `x[2]` [1, 4]';
    expect(plainAnswer(text)).toBe('Gateway forwards. Arrays use items[0].\n```java\nint a = b[1];\n```\n- uses `x[2]`');
  });

  it('plainAnswer keeps table cells apart when a cell held only a citation', () => {
    expect(plainAnswer('| a | b |\n|---|---|\n| x [1] | [2][3] |')).toBe('| a | b |\n|---|---|\n| x | |');
  });

  it('splitCells keeps a pipe inside inline code and an escaped pipe', () => {
    expect(splitCells('| `a|b` | c \\| d | e |')).toEqual(['`a|b`', 'c | d', 'e']);
  });

  it('parseInline groups a citation run into one token with every number', () => {
    expect(parseInline('x [1][4][5] y')).toEqual([
      { type: 'text', text: 'x ' },
      { type: 'cites', ids: [1, 4, 5] },
      { type: 'text', text: ' y' },
    ]);
  });

  it('parseBlocks recognises every block type', () => {
    const types = parseBlocks('### H\npara\n\n- a\n1. b\n\n| a | b |\n|---|---|\n| 1 | 2 |\n```\ncode\n```\nNot shown in the indexed code: x').map((b) => b.type);
    expect(types).toEqual(['heading', 'p', 'list', 'list', 'table', 'code', 'gap']);
  });

  it('citedSources lists distinct files in order with their first citation', () => {
    const s = citedSources([cite(1, 'a/A.java'), cite(2, 'b/B.java'), cite(3, 'a/A.java', 50, 60), CITATIONS[3]]);
    expect(s.map((x) => [x.key, x.firstId])).toEqual([
      ['a/A.java', 1],
      ['b/B.java', 2],
      ['repository-map', 8],
    ]);
  });
});
