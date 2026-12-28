import {describe, expect, it} from 'vitest';
import {screen, waitFor, within} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {fetchCalls} from '../test/setup';
import {gitHubRepo, indexJob, problem, repo} from '../test/fixtures';
import {signIn} from '../test/renderApp';

function approvalsEmpty() {
    server.use(http.get('/api/approvals', () => HttpResponse.json([])));
}

describe('Repositories (authenticated)', () => {
    it('lists repositories from GET /api/repos and shows no sample data or invented fields', async () => {
        approvalsEmpty();
        server.use(http.get('/api/repos', () => HttpResponse.json([repo(), repo({
            id: 12,
            fullName: 'octo-org/web-app',
            status: 'CONNECTED',
            isPrivate: false
        })])));
        await signIn({route: '/repositories'});
        const list = await screen.findByRole('region', {name: /connected repositories/i});
        expect(await within(list).findByText('ledger-api')).toBeInTheDocument();
        expect(within(list).getByText('web-app')).toBeInTheDocument();
        // RepoResponse has no language, commit or latest job: say so instead of inventing them
        expect(within(list).getByText(/^indexed \(no commit info\)$/i)).toBeInTheDocument(); // Phase M wording
        expect(within(list).getByText(/not indexed yet/i)).toBeInTheDocument();
        expect(within(list).queryByText('Java')).not.toBeInTheDocument();
        expect(screen.queryByText(/payments-gateway/)).not.toBeInTheDocument(); // demo repository
        expect(document.querySelector('.demo-flag')).toBeNull();
    });

    it('shows an empty state when the account has no repositories', async () => {
        approvalsEmpty();
        server.use(http.get('/api/repos', () => HttpResponse.json([])));
        await signIn({route: '/repositories'});
        expect(await screen.findByText(/no repositories yet/i)).toBeInTheDocument();
    });

    it('shows the API error with a retry, and never falls back to demo data', async () => {
        approvalsEmpty();
        let calls = 0;
        server.use(
            http.get('/api/repos', () => {
                calls += 1;
                return calls === 1 ? HttpResponse.json(problem(503, 'SERVICE_UNAVAILABLE', 'Database is down.'), {status: 503}) : HttpResponse.json([repo()]);
            }),
        );
        const {user} = await signIn({route: '/repositories'});
        expect(await screen.findByText(/database is down/i)).toBeInTheDocument();
        expect(screen.queryByText(/payments-gateway/)).not.toBeInTheDocument();
        await user.click(screen.getByRole('button', {name: /try again/i}));
        expect(await screen.findByText('ledger-api')).toBeInTheDocument();
    });

    it('shows a network failure as such', async () => {
        approvalsEmpty();
        server.use(http.get('/api/repos', () => HttpResponse.error()));
        await signIn({route: '/repositories'});
        expect(await screen.findByText(/codesentinel is not reachable/i)).toBeInTheDocument();
    });

    it('connects a repository picked from GET /api/github/repos with POST /api/repos', async () => {
        approvalsEmpty();
        let posted = null;
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo()])),
            http.get('/api/github/repos', ({request}) => {
                const page = new URL(request.url).searchParams.get('page');
                return HttpResponse.json(page === '1' ? [gitHubRepo(), gitHubRepo({
                    id: 5002,
                    fullName: 'octo-org/ledger-api'
                })] : []);
            }),
            http.post('/api/repos', async ({request}) => {
                posted = await request.json();
                return HttpResponse.json(repo({
                    id: 13,
                    fullName: posted.fullName,
                    status: 'CONNECTED',
                    isPrivate: false
                }), {status: 201});
            }),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /connect repository/i}));
        const dialog = await screen.findByRole('dialog');
        const option = await within(dialog).findByRole('option', {name: /billing-worker/i});
        expect(within(dialog).getByRole('option', {name: /ledger-api/i})).toBeDisabled(); // already connected
        await user.click(option);
        await user.click(within(dialog).getByRole('button', {name: /connect billing-worker/i}));
        await waitFor(() => expect(posted).toEqual({fullName: 'octo-org/billing-worker'}));
        expect(await screen.findByText('billing-worker')).toBeInTheDocument();
    });

    it('reads the snake_case GET /api/github/repos response and filters it without crashing', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            // exact keys the live backend returns (checked against the running manual session)
            http.get('/api/github/repos', () =>
                HttpResponse.json([
                    {
                        id: 1,
                        full_name: 'e2e-org/ledger-api',
                        default_branch: 'main',
                        private: true,
                        description: null,
                        html_url: 'https://github.com/e2e-org/ledger-api'
                    },
                    {
                        id: 2,
                        full_name: 'e2e-org/billing-worker',
                        default_branch: 'main',
                        private: false,
                        description: 'Jobs',
                        html_url: 'https://github.com/e2e-org/billing-worker'
                    },
                ]),
            ),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click((await screen.findAllByRole('button', {name: /connect/i}))[0]);
        const dialog = await screen.findByRole('dialog');
        const ledger = await within(dialog).findByRole('option', {name: /e2e-org\/ledger-api/i});
        await user.type(within(dialog).getByLabelText(/filter repositories/i), 'LEDGER');
        expect(within(dialog).queryByRole('option', {name: /billing-worker/i})).not.toBeInTheDocument();
        await user.click(ledger);
        expect(ledger).toHaveAttribute('aria-selected', 'true');
        expect(within(dialog).getByRole('button', {name: /connect ledger-api/i})).toBeEnabled();
    });

    it('skips entries with no full name and tolerates missing optional fields', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/github/repos', () =>
                HttpResponse.json([{id: 7}, {id: 8, full_name: null}, {id: 9, full_name: 'octo-org/bare'}, null]),
            ),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click((await screen.findAllByRole('button', {name: /connect/i}))[0]);
        const dialog = await screen.findByRole('dialog');
        expect(await within(dialog).findByRole('option', {name: /octo-org\/bare/i})).toBeInTheDocument();
        expect(within(dialog).getAllByRole('option')).toHaveLength(1);
        await user.type(within(dialog).getByLabelText(/filter repositories/i), 'zzz');
        expect(within(dialog).getByText(/no repositories match/i)).toBeInTheDocument();
    });

    it('says when only public repositories are listed and offers the explicit private-access opt-in', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/github/repos', () => HttpResponse.json([gitHubRepo()])),
            http.get('/api/github/access', () => HttpResponse.json({privateRepositories: false})),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click((await screen.findAllByRole('button', {name: /connect/i}))[0]);
        const dialog = await screen.findByRole('dialog');
        expect(await within(dialog).findByText(/showing public repositories only/i)).toBeInTheDocument();
        const link = within(dialog).getByRole('link', {name: /include private repositories/i});
        expect(link.getAttribute('href')).toMatch(/\/oauth2\/authorization\/github\?scope_upgrade=repo$/);
        expect(within(dialog).getByText(/no read-only option/i)).toBeInTheDocument();
    });

    it('says private repositories are included once the repo scope was granted', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/github/repos', () => HttpResponse.json([gitHubRepo({
                isPrivate: true,
                fullName: 'octo-org/secret'
            })])),
            http.get('/api/github/access', () => HttpResponse.json({privateRepositories: true})),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click((await screen.findAllByRole('button', {name: /connect/i}))[0]);
        const dialog = await screen.findByRole('dialog');
        expect(await within(dialog).findByText(/includes the private repositories/i)).toBeInTheDocument();
        expect(within(dialog).queryByRole('link', {name: /include private repositories/i})).not.toBeInTheDocument();
        expect(await within(dialog).findByRole('option', {name: /octo-org\/secret/i})).toBeInTheDocument();
    });

    it('shows the backend validation message when connecting fails', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/github/repos', () => HttpResponse.json([])),
            http.post('/api/repos', () => HttpResponse.json(problem(404, 'GITHUB_REPO_NOT_FOUND', 'GitHub repository not found or not accessible.'), {status: 404})),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click((await screen.findAllByRole('button', {name: /connect/i}))[0]);
        const dialog = await screen.findByRole('dialog');
        await user.type(within(dialog).getByLabelText(/or enter it directly/i), 'someone/private-thing');
        await user.click(within(dialog).getByRole('button', {name: /connect private-thing/i}));
        expect(await within(dialog).findByText(/not found or not accessible/i)).toBeInTheDocument();
    });

    it('starts indexing and polls GET /api/index-jobs/{id} until the job is done', async () => {
        approvalsEmpty();
        let repoStatus = 'CONNECTED';
        let polls = 0;
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo({status: repoStatus})])),
            http.post('/api/repos/11/index', () => {
                repoStatus = 'INDEXING';
                return HttpResponse.json(indexJob({
                    status: 'QUEUED',
                    phase: null,
                    processedFiles: 0,
                    totalFiles: 0,
                    progressPercent: 0
                }), {status: 202});
            }),
            http.get('/api/index-jobs/301', () => {
                polls += 1;
                if (polls === 1) return HttpResponse.json(indexJob({
                    status: 'RUNNING',
                    processedFiles: 40,
                    totalFiles: 100,
                    progressPercent: 40
                }));
                repoStatus = 'READY';
                return HttpResponse.json(indexJob({
                    status: 'DONE',
                    phase: 'SAVING',
                    processedFiles: 100,
                    totalFiles: 100,
                    progressPercent: 100,
                    finishedAt: new Date().toISOString(),
                    chunksCreated: 812
                }));
            }),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /^index$/i}));
        expect(await screen.findByText('Queued')).toBeInTheDocument();
        expect(await screen.findByText('40 of 100 files', {}, {timeout: 4000})).toBeInTheDocument();       // Phase M wording
        expect(await screen.findByText(/812 code sections/, {}, {timeout: 4000})).toBeInTheDocument();
        expect(screen.getByText('abcdef1')).toBeInTheDocument(); // commit from the real job
        expect(fetchCalls.filter((c) => c.url === '/api/repos/11/index' && c.method === 'POST')).toHaveLength(1);
        await waitFor(() => expect(screen.getByRole('button', {name: /re-index/i})).toBeEnabled());
        // limitReached false: no file-limit note
        expect(screen.queryByText(/skipped \(file limit\)/i)).not.toBeInTheDocument();
        expect(screen.queryByText(/Show skipped files/i)).not.toBeInTheDocument();
    });

    it('says how many files were left out when the index job reached the file limit', async () => {
        approvalsEmpty();
        let repoStatus = 'CONNECTED';
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo({status: repoStatus})])),
            http.post('/api/repos/11/index', () => {
                repoStatus = 'INDEXING';
                return HttpResponse.json(indexJob({status: 'QUEUED', phase: null, processedFiles: 0, totalFiles: 0,
                    progressPercent: 0}), {status: 202});
            }),
            http.get('/api/index-jobs/301', () => {
                repoStatus = 'READY';
                return HttpResponse.json(indexJob({
                    status: 'DONE', phase: 'SAVING', processedFiles: 500, totalFiles: 500, progressPercent: 100,
                    finishedAt: new Date().toISOString(), chunksCreated: 4100, skippedFiles: 37, limitReached: true,
                }));
            }),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /^index$/i}));
        // Phase J wording (was "37 files were not indexed because the file limit was reached")
        expect(await screen.findByText('Indexed 500 of 537 files. 37 files were skipped (file limit).', {},
            {timeout: 4000})).toBeInTheDocument();
        expect(screen.getByText(/4,100 code sections|4100 code sections/)).toBeInTheDocument();
    });

    // ---- Phase J ----

    function finishesWith(finalJob, finalRepoStatus = 'READY', startStatus = 'READY') {
        let repoStatus = startStatus;
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo({status: repoStatus})])),
            http.post('/api/repos/11/index', () => {
                repoStatus = 'INDEXING';
                return HttpResponse.json(indexJob({status: 'QUEUED', phase: null, processedFiles: 0, totalFiles: 0,
                    progressPercent: 0}), {status: 202});
            }),
            http.get('/api/index-jobs/301', () => {
                repoStatus = finalRepoStatus;
                return HttpResponse.json(indexJob({finishedAt: new Date().toISOString(), ...finalJob}));
            }),
        );
    }

    it('lists the skipped paths in an expandable list, with the binary count and how many more were skipped', async () => {
        approvalsEmpty();
        finishesWith({
            status: 'DONE', phase: 'SAVING', processedFiles: 500, totalFiles: 500, progressPercent: 100,
            chunksCreated: 4100, skippedFiles: 312, limitReached: true, skippedBinary: 2,
            skippedSample: ['users/src/main/java/u/A.java', 'README.md'],
        });
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /re-index/i}));
        expect(await screen.findByText('Indexed 498 of 812 files. 312 files were skipped (file limit).', {},
            {timeout: 4000})).toBeInTheDocument();
        expect(screen.getByText('2 binary files were skipped.')).toBeInTheDocument();
        const summary = screen.getByText('Show skipped files');
        expect(screen.getByText('README.md')).not.toBeVisible();
        await user.click(summary);
        expect(screen.getByText('users/src/main/java/u/A.java')).toBeVisible();
        expect(screen.getByText('…and 310 more')).toBeInTheDocument();
    });

    it('shows reused and newly embedded chunks of a finished job', async () => {
        approvalsEmpty();
        finishesWith({
            status: 'DONE', phase: 'SAVING', processedFiles: 10, totalFiles: 10, progressPercent: 100,
            chunksCreated: 120, chunksReused: 118, chunksEmbedded: 2, embeddingTokens: 300,
        });
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /re-index/i}));
        expect(await screen.findByText('2 new, 118 reused', {}, {timeout: 4000})).toBeInTheDocument();     // Phase M wording
    });

    it('keeps a repository usable after a failed re-index and says why it failed', async () => {
        approvalsEmpty();
        finishesWith({
            status: 'FAILED', phase: 'EMBEDDING', processedFiles: 10, totalFiles: 10, progressPercent: 100,
            errorMessage: 'INDEX_BUDGET_EXCEEDED: Your daily indexing budget is used up. It resets at 00:00 UTC.',
        });
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /re-index/i}));
        expect(await screen.findByText(/^Last re-index failed: INDEX_BUDGET_EXCEEDED/, {}, {timeout: 4000}))
            .toBeInTheDocument();
        expect(screen.getByText('The previous index is still used for answers.')).toBeInTheDocument();
        await waitFor(() => expect(screen.getByRole('button', {name: /re-index/i})).toBeEnabled());
        expect(screen.getByRole('button', {name: /ask/i})).toBeInTheDocument();
    });

    it('reports a refused index request (job already active)', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo()])),
            http.post('/api/repos/11/index', () => HttpResponse.json(problem(409, 'INDEX_JOB_ALREADY_ACTIVE', 'An index job is already running for this repository.'), {status: 409})),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /re-index/i}));
        expect(await screen.findByText(/already running for this repository/i)).toBeInTheDocument();
    });

    it('says when re-indexing can be tried again after the hourly limit (429 + Retry-After)', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo()])),
            http.post('/api/repos/11/index', () => HttpResponse.json(
                problem(429, 'RATE_LIMITED', 'Too many requests. Please wait before trying again.'),
                {status: 429, headers: {'Retry-After': '2700'}})),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /re-index/i}));
        expect(await screen.findByText('Too many requests. Please wait before trying again. Try again in 45 min.'))
            .toBeInTheDocument();
    });

    it('shows the daily indexing budget message without a "0 s" when Retry-After is missing', async () => {
        approvalsEmpty();
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo()])),
            http.post('/api/repos/11/index', () => HttpResponse.json(
                problem(429, 'INDEX_BUDGET_EXCEEDED', 'Your daily indexing budget is used up. It resets at 00:00 UTC.'),
                {status: 429})),
        );
        const {user} = await signIn({route: '/repositories'});
        await user.click(await screen.findByRole('button', {name: /re-index/i}));
        expect(await screen.findByText('Your daily indexing budget is used up. It resets at 00:00 UTC.'))
            .toBeInTheDocument();
        expect(screen.queryByText(/Try again in 0/)).not.toBeInTheDocument();
    });
});
