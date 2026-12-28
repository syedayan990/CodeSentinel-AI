import { describe, expect, it } from 'vitest';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '../test/server';
import { indexJob, repo } from '../test/fixtures';
import { signIn } from '../test/renderApp';
import { CommitSha } from '../components/ui/CommitSha';
import { Composer } from '../components/chat/Composer';
import { HoverCard } from '../components/ui/Tooltip';

/** Phase M: keyboard shortcuts, the row menu, copyable SHAs and hover cards. */

const SHA = 'abcdef1234567890abcdef1234567890abcdef12';

function workspace(repos = [repo()]) {
  server.use(
    http.get('/api/repos', () => HttpResponse.json(repos)),
    http.get('/api/approvals', () => HttpResponse.json([])),
  );
}

describe('keyboard shortcuts', () => {
  it('"/" focuses the repository search, but types normally inside a field', async () => {
    workspace();
    const { user } = await signIn({ route: '/repositories' });
    const search = await screen.findByRole('textbox', { name: 'Search repositories' });
    expect(search).toHaveAttribute('aria-keyshortcuts', '/');
    await user.keyboard('/');
    expect(search).toHaveFocus();
    expect(search).toHaveValue('');                // the slash itself is not typed
    await user.keyboard('a/b');
    expect(search).toHaveValue('a/b');             // inside the field "/" is a character
  });

  it('Ctrl+K and Cmd+K focus the chat question box', async () => {
    workspace();
    const { user } = await signIn({ route: '/chat' });
    const box = await screen.findByRole('textbox', { name: /ask about this repository/i });
    await user.click(document.body);
    await user.keyboard('{Control>}k{/Control}');
    expect(box).toHaveFocus();
    box.blur();
    await user.keyboard('{Meta>}k{/Meta}');
    expect(box).toHaveFocus();
  });
});

describe('repository row menu', () => {
  it('is a keyboard-reachable menu; Escape closes it and returns focus to its button', async () => {
    workspace([repo({ latestJob: indexJob({ status: 'DONE', commitSha: SHA, finishedAt: new Date().toISOString(), chunksCreated: 10 }) })]);
    const { user } = await signIn({ route: '/repositories' });
    const more = await screen.findByRole('button', { name: 'More actions for octo-org/ledger-api' });
    expect(more).toHaveAttribute('aria-haspopup', 'menu');
    more.focus();
    await user.keyboard('{Enter}');
    const menu = screen.getByRole('menu', { name: 'Actions for octo-org/ledger-api' });
    expect(within(menu).getByRole('menuitem', { name: /copy commit sha/i })).toBeInTheDocument();
    expect(within(menu).getByRole('menuitem', { name: /open on github/i })).toHaveAttribute('href', 'https://github.com/octo-org/ledger-api');
    expect(within(menu).getByRole('menuitem', { name: 'Disconnect octo-org/ledger-api' })).toBeInTheDocument();
    await user.tab();                                                    // into the menu
    await user.keyboard('{ArrowDown}');
    expect(within(menu).getAllByRole('menuitem')).toContain(document.activeElement);
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('menu')).not.toBeInTheDocument();
    expect(more).toHaveFocus();
  });

  it('"Copy commit SHA" copies the full SHA and says so', async () => {
    workspace([repo({ latestJob: indexJob({ status: 'DONE', commitSha: SHA, finishedAt: new Date().toISOString(), chunksCreated: 10 }) })]);
    const { user } = await signIn({ route: '/repositories' });
    await user.click(await screen.findByRole('button', { name: 'More actions for octo-org/ledger-api' }));
    await user.click(screen.getByRole('menuitem', { name: /copy commit sha/i }));
    expect(await navigator.clipboard.readText()).toBe(SHA);
    expect(await screen.findByText('Commit SHA copied')).toBeInTheDocument();
  });
});

describe('CommitSha', () => {
  it('shows the short SHA, copies the full one on click and says "Copied"', async () => {
    const { userEvent } = await import('@testing-library/user-event');
    const user = userEvent.setup();
    render(<CommitSha sha={SHA} at="2026-12-28T10:00:00Z" />);
    const chip = screen.getByRole('button', { name: 'Commit abcdef1, copy full SHA' });
    expect(chip).toHaveTextContent('abcdef1');
    await user.click(chip);
    expect(await navigator.clipboard.readText()).toBe(SHA);
    expect(chip).toHaveTextContent('Copied');
  });

  it('keyboard focus shows the full SHA in a hover card; Escape closes it', async () => {
    render(<CommitSha sha={SHA} at="2026-12-28T10:00:00Z" />);
    const chip = screen.getByRole('button', { name: /copy full sha/i });
    act(() => chip.focus());
    const card = screen.getByRole('tooltip');
    expect(card).toHaveTextContent(SHA);
    expect(chip).toHaveAttribute('aria-describedby', card.id);
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(screen.queryByRole('tooltip')).not.toBeInTheDocument();
  });

  it('without a SHA says the commit is unknown instead of inventing one', () => {
    render(<CommitSha sha={null} />);
    expect(screen.getByText('commit unknown')).toBeInTheDocument();
    expect(screen.queryByRole('button')).not.toBeInTheDocument();
  });
});

describe('Composer without instruction clutter', () => {
  it('shows no keyboard-hint line; Enter still sends and the send button says "Send (Enter)" in a tooltip', async () => {
    const { userEvent } = await import('@testing-library/user-event');
    const user = userEvent.setup();
    const sent = [];
    const { container } = render(<Composer onSend={(q) => sent.push(q)} />);
    const box = screen.getByRole('textbox', { name: /ask about this repository/i });
    expect(box).toHaveAttribute('aria-keyshortcuts', 'Control+K Meta+K');
    expect(container.querySelector('kbd')).toBeNull();
    expect(container).not.toHaveTextContent(/to send|new line|come back here|ctrl/i);
    await user.click(box);
    await user.type(box, 'Where is X?');
    const send = screen.getByRole('button', { name: 'Send question' });   // enabled once the question is long enough
    act(() => send.focus());
    expect(screen.getByRole('tooltip')).toHaveTextContent('Send (Enter)');
    await user.click(box);
    await user.keyboard('{Enter}');
    expect(sent).toEqual(['Where is X?']);
  });

  it('shows the "too short" message only when it applies, and the counter only above 1,800 characters', async () => {
    const { container } = render(<Composer onSend={() => {}} />);
    const box = screen.getByRole('textbox', { name: /ask about this repository/i });
    const count = () => container.querySelector('.composer-count').textContent;
    expect(screen.queryByText(/at least 3 characters/)).not.toBeInTheDocument();
    fireEvent.change(box, { target: { value: 'ab' } });
    expect(screen.getByText('Questions need at least 3 characters.')).toBeInTheDocument();
    fireEvent.change(box, { target: { value: 'x'.repeat(1800) } });
    expect(screen.queryByText(/at least 3 characters/)).not.toBeInTheDocument();
    expect(count()).toBe('');
    fireEvent.change(box, { target: { value: 'x'.repeat(1801) } });
    expect(count()).toBe('1,801 of 2,000');
  });
});

describe('repository search without a visible shortcut badge', () => {
  it('has no "/" badge, but "/" still focuses the search', async () => {
    workspace();
    const { user } = await signIn({ route: '/repositories' });
    const search = await screen.findByRole('textbox', { name: 'Search repositories' });
    expect(search.closest('.input-group').querySelector('kbd')).toBeNull();
    await user.keyboard('/');
    expect(search).toHaveFocus();
  });
});

describe('HoverCard', () => {
  it('opens after a short pause on mouse hover, not at once', async () => {
    render(
      <HoverCard content="Exact: 1,234,567">
        <span tabIndex={0}>1.2M</span>
      </HoverCard>,
    );
    fireEvent.pointerEnter(screen.getByText('1.2M'), { pointerType: 'mouse' });
    expect(screen.queryByRole('tooltip')).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole('tooltip')).toHaveTextContent('Exact: 1,234,567'));
    fireEvent.pointerLeave(screen.getByText('1.2M'), { pointerType: 'mouse' });
    expect(screen.queryByRole('tooltip')).not.toBeInTheDocument();
  });
});
