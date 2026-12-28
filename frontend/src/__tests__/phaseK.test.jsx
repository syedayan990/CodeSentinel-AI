import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '../test/server';
import { fetchCalls } from '../test/setup';
import { RUN_ID, agentRun, indexJob, problem, repo } from '../test/fixtures';
import { navigate, signIn } from '../test/renderApp';

/** Phase K2 in the UI: disconnect, latest job after a reload, cancel a review, usage on Settings. */

function approvalsEmpty() {
  server.use(http.get('/api/approvals', () => HttpResponse.json([])));
}

describe('repositories (Phase K)', () => {
  it('shows the Phase J job details from latestJob after a reload, without any job in this tab', async () => {
    approvalsEmpty();
    server.use(
      http.get('/api/repos', () =>
        HttpResponse.json([
          repo({
            latestJob: indexJob({
              status: 'DONE', phase: 'SAVING', processedFiles: 500, totalFiles: 500, progressPercent: 100,
              finishedAt: new Date().toISOString(), chunksCreated: 4100, chunksReused: 4000, chunksEmbedded: 100,
              skippedFiles: 12, limitReached: true, skippedSample: ['a/B.java'],
            }),
          }),
        ]),
      ),
    );
    await signIn({ route: '/repositories' });
    expect(await screen.findByText('100 new, 4,000 reused')).toBeInTheDocument();          // Phase M wording
    expect(screen.getByText('Indexed 500 of 512 files. 12 files were skipped (file limit).')).toBeInTheDocument();
    expect(fetchCalls.some((c) => c.url.startsWith('/api/index-jobs/'))).toBe(false);
  });

  it('disconnects a repository after a confirmation that names it', async () => {
    approvalsEmpty();
    let deleted = 0;
    server.use(
      http.get('/api/repos', () => HttpResponse.json([repo()])),
      http.delete('/api/repos/11', () => {
        deleted += 1;
        return new HttpResponse(null, { status: 204 });
      }),
    );
    const { user } = await signIn({ route: '/repositories' });
    await user.click(await screen.findByRole('button', { name: 'More actions for octo-org/ledger-api' }));   // Phase M: in the row menu
    await user.click(screen.getByRole('menuitem', { name: 'Disconnect octo-org/ledger-api' }));
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByText('Disconnect octo-org/ledger-api?')).toBeInTheDocument();
    expect(deleted).toBe(0);                                         // nothing before the confirmation

    await user.click(within(dialog).getByRole('button', { name: /^disconnect ledger-api$/i }));
    await waitFor(() => expect(deleted).toBe(1));
    await waitFor(() => expect(screen.queryByText('ledger-api')).not.toBeInTheDocument());
  });

  it('keeps the repository and explains when it is busy (409 REPO_BUSY)', async () => {
    approvalsEmpty();
    server.use(
      http.get('/api/repos', () => HttpResponse.json([repo()])),
      http.delete('/api/repos/11', () =>
        HttpResponse.json(problem(409, 'REPO_BUSY', 'This repository is being indexed or reviewed. Wait until that finishes, then disconnect it.'), { status: 409 }),
      ),
    );
    const { user } = await signIn({ route: '/repositories' });
    await user.click(await screen.findByRole('button', { name: 'More actions for octo-org/ledger-api' }));   // Phase M: in the row menu
    await user.click(screen.getByRole('menuitem', { name: 'Disconnect octo-org/ledger-api' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: /^disconnect ledger-api$/i }));
    expect(await within(dialog).findByText(/being indexed or reviewed/i)).toBeInTheDocument();
    expect(screen.getAllByText('ledger-api').length).toBeGreaterThan(0);
  });
});

describe('review cancel (Phase K)', () => {
  it('cancels a running review and shows it as Cancelled', async () => {
    approvalsEmpty();
    let cancelled = false;
    server.use(
      http.get('/api/repos', () => HttpResponse.json([repo()])),
      http.post('/api/agent/runs', () => HttpResponse.json(agentRun({ status: 'RUNNING' }), { status: 202 })),
      http.get(`/api/agent/runs/${RUN_ID}`, () =>
        HttpResponse.json(agentRun(cancelled ? { status: 'CANCELLED', errorCode: 'CANCELLED_BY_USER' } : { status: 'RUNNING', stepsUsed: 1 })),
      ),
      http.post(`/api/agent-runs/${RUN_ID}/cancel`, () => {
        cancelled = true;
        return HttpResponse.json({ id: RUN_ID, status: 'CANCELLED' });
      }),
    );
    const { user } = await signIn({ route: '/review' });
    const input = await screen.findByLabelText(/pull request/i);
    await user.clear(input);
    await user.type(input, '57');
    await user.click(screen.getByRole('button', { name: /start review/i }));

    await user.click(await screen.findByRole('button', { name: /^cancel$/i }));
    await waitFor(() => expect(cancelled).toBe(true));
    expect((await screen.findAllByText(/cancelled/i)).length).toBeGreaterThan(0);
    await waitFor(() => expect(screen.queryByRole('button', { name: /^cancel$/i })).not.toBeInTheDocument());
  });
});

describe('usage on Settings (Phase K)', () => {
  it('shows today\'s chat and indexing usage and the request quotas', async () => {
    approvalsEmpty();
    server.use(
      http.get('/api/repos', () => HttpResponse.json([])),
      http.get('/api/me/usage', () =>
        HttpResponse.json({
          chat: { used: 123456, limit: 600000, resetsAt: '2026-12-29T00:00:00Z' },
          indexing: { used: null, limit: 2000000, resetsAt: '2026-12-29T00:00:00Z' },
          chatRequests: { limit: 20, remaining: 17, resetsInSeconds: 40 },
          indexRequests: { limit: 5, remaining: 3, resetsInSeconds: 2700 },
        }),
      ),
    );
    const { user } = await signIn({ route: '/settings' });
    await user.click(await screen.findByRole('tab', { name: /^usage$/i }));
    expect(await screen.findByText('123,456 of 600,000 tokens')).toBeInTheDocument();
    expect(screen.getByText('unavailable')).toBeInTheDocument();
    expect(screen.getByText(/17 of 20 left/)).toBeInTheDocument();
    expect(screen.getByText(/3 of 5 left/)).toBeInTheDocument();
  });
});

describe('navigation sanity', () => {
  it('the new tab does not break the other settings tabs', async () => {
    approvalsEmpty();
    server.use(http.get('/api/repos', () => HttpResponse.json([])));
    const { user } = await signIn({ route: '/' });
    await navigate(user, '/settings');
    await user.click(await screen.findByRole('tab', { name: /session and security/i }));
    expect(await screen.findByText(/HttpOnly cookie/i)).toBeInTheDocument();
  });
});
