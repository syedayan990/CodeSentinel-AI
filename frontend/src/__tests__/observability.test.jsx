import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '../test/server';
import { fetchCalls } from '../test/setup';
import { problem } from '../test/fixtures';
import { enterDemo, signIn } from '../test/renderApp';

/** Phase L1: the Observability page shows the user's real numbers in live mode and the generated dashboard in demo. */

const days = (n, f) => Array.from({ length: n }, (_, i) => ({ day: `2026-12-${String(22 + i).padStart(2, '0')}`, ...f(i) }));

function observability(overrides = {}) {
  return {
    days: 7,
    dayZone: 'UTC',
    from: '2026-12-22',
    to: '2026-12-28',
    repos: { READY: 2 },
    indexing: {
      jobs: 5, done: 4, failed: 1, active: 0, chunksReused: 9800, chunksEmbedded: 200, embeddingTokens: 41000,
      skippedFiles: 12, skippedBinary: 1,
      perDay: days(7, (i) => ({ jobs: i === 6 ? 2 : 0, chunksReused: i === 6 ? 4900 : 0, chunksEmbedded: i === 6 ? 100 : 0, embeddingTokens: 0 })),
    },
    agentRuns: { total: 4, byStatus: { COMPLETED: 3, CANCELLED: 1 }, byKind: { REVIEW: 4 }, tokens: 52000, perDay: days(7, () => ({ runs: 0, tokens: 0 })) },
    approvals: { byStatus: { APPROVED: 2, PENDING: 1 }, executions: { DONE: 2 } },
    today: {
      chat: { used: 123456, limit: 600000, resetsAt: '2026-12-29T00:00:00Z' },
      indexing: { used: 0, limit: 2000000, resetsAt: '2026-12-29T00:00:00Z' },
      chatRequests: { limit: 20, remaining: 18, resetsInSeconds: 30 },
      indexRequests: { limit: 5, remaining: 5, resetsInSeconds: 600 },
    },
    ...overrides,
  };
}

function shell() {
  server.use(
    http.get('/api/repos', () => HttpResponse.json([])),
    http.get('/api/approvals', () => HttpResponse.json([])),
  );
}

const observabilityCalls = () => fetchCalls.filter((c) => c.url.startsWith('/api/me/observability'));

describe('Observability (live mode)', () => {
  it('shows the signed-in user\'s real numbers, UTC day labels, the not-tracked list, and no demo badge', async () => {
    shell();
    server.use(http.get('/api/me/observability', () => HttpResponse.json(observability())));
    await signIn({ route: '/observability' });

    expect(await screen.findByText('Index jobs, 7 days')).toBeInTheDocument();                // Phase M wording
    expect(screen.getByText('9.8K of 10K code sections')).toBeInTheDocument();               // was "9.8K reused · 200 embedded"
    expect(screen.getByText('Embedding work per day')).toBeInTheDocument();
    expect(screen.getAllByText(/UTC days/).length).toBeGreaterThan(0);
    expect(screen.getByText('Completed')).toBeInTheDocument();
    expect(screen.getByText(/Posted to GitHub: 2/)).toBeInTheDocument();
    const notTracked = screen.getByText('Not tracked per user').closest('section');
    expect(within(notTracked).getByText('Estimated cost')).toBeInTheDocument();
    // the heading says it; the lines give only the reason (was: a repeated "Not tracked yet:" prefix)
    expect(within(notTracked).queryByText(/Not tracked yet/)).not.toBeInTheDocument();
    expect(within(notTracked).getByText(/Cost is estimated in memory per server/)).toBeInTheDocument();
    expect(within(notTracked).getAllByRole('listitem').length).toBeGreaterThanOrEqual(5);
    // nothing generated: no demo badge, none of the demo dashboard's cards
    expect(document.querySelector('.demo-flag')).toBeNull();
    expect(screen.queryByText('Requests, 24h')).not.toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: 'MCP tool activity' })).not.toBeInTheDocument();   // only listed as not tracked
    expect(observabilityCalls().map((c) => c.url)).toEqual(['/api/me/observability?days=7']);
  });

  it('draws a visible, correctly scaled, coloured bar for every non-zero approval status', async () => {
    shell();
    server.use(http.get('/api/me/observability', () => HttpResponse.json(observability({
      approvals: { byStatus: { APPROVED: 2, REJECTED: 1 }, executions: {} },
    }))));
    await signIn({ route: '/observability' });
    const card = (await screen.findByText('Approvals', { selector: 'h2' })).closest('section');
    const bar = (label) => within(card).getByText(label).closest('.bar-row-head').nextElementSibling.querySelector('.bar-fill');
    expect(within(card).getByText('2')).toBeInTheDocument();
    expect(bar('Approved').style.width).toBe('100%');
    expect(bar('Rejected').style.width).toBe('50%');
    for (const label of ['Approved', 'Rejected']) {
      expect(bar(label).style.background, label).not.toBe('');                       // the bug: no colour = invisible
    }
    expect(bar('Approved').style.background).not.toBe(bar('Rejected').style.background);   // its own colour
  });

  it('shows a loading state, then an error with a working retry', async () => {
    shell();
    let n = 0;
    server.use(
      http.get('/api/me/observability', () => {
        n += 1;
        return n === 1
          ? HttpResponse.json(problem(503, 'TOKEN_BUDGET_UNAVAILABLE', 'Usage accounting is temporarily unavailable.'), { status: 503 })
          : HttpResponse.json(observability());
      }),
    );
    const { user } = await signIn({ route: '/observability' });
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/temporarily unavailable/);
    await user.click(within(alert).getByRole('button'));
    expect(await screen.findByText('Index jobs, 7 days')).toBeInTheDocument();
    expect(n).toBe(2);
  });

  it('says so when there is nothing in the range, and switches the range', async () => {
    shell();
    const empty = observability({
      repos: {},
      indexing: { jobs: 0, done: 0, failed: 0, active: 0, chunksReused: 0, chunksEmbedded: 0, embeddingTokens: 0, skippedFiles: 0, skippedBinary: 0, perDay: days(7, () => ({ jobs: 0, chunksReused: 0, chunksEmbedded: 0, embeddingTokens: 0 })) },
      agentRuns: { total: 0, byStatus: {}, byKind: {}, tokens: 0, perDay: days(7, () => ({ runs: 0, tokens: 0 })) },
      approvals: { byStatus: {}, executions: {} },
    });
    server.use(http.get('/api/me/observability', () => HttpResponse.json(empty)));
    const { user } = await signIn({ route: '/observability' });
    // Phase M wording; still the range and the missing repository, now with the next step as a link
    const empty7 = await screen.findByText(/^Nothing in the last 7 days\./);
    expect(empty7).toHaveTextContent('Nothing in the last 7 days. Connect a repository to get started.');
    expect(within(empty7).getByRole('link', { name: 'Connect a repository' })).toHaveAttribute('href', '#/repositories');
    expect(screen.getByText('No agent runs in this range.')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '30 days' }));
    await waitFor(() => expect(observabilityCalls().map((c) => c.url)).toContain('/api/me/observability?days=30'));
  });
});

describe('Observability (demo mode)', () => {
  it('keeps the generated dashboard with its demo badge and calls nothing', async () => {
    const { user } = await enterDemo('/');
    await user.click(document.querySelector('.sidebar a[href="#/observability"]'));
    expect(await screen.findByText('Requests, 24h')).toBeInTheDocument();
    expect(document.querySelector('.demo-flag')).not.toBeNull();
    expect(observabilityCalls()).toHaveLength(0);
  });
});
