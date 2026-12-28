import {describe, expect, it} from 'vitest';
import {screen, waitFor, within} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {ACTION_RUN_ID, REPORT, RUN_ID, agentRun, approval, problem, repo} from '../test/fixtures';
import {signIn} from '../test/renderApp';

function workspace() {
    server.use(
        http.get('/api/repos', () => HttpResponse.json([repo()])),
        http.get('/api/approvals', ({request}) => {
            const runId = new URL(request.url).searchParams.get('runId');
            return HttpResponse.json(runId === ACTION_RUN_ID ? [approval()] : []);
        }),
    );
}

async function startReview(user, pr = '57') {
    const input = await screen.findByLabelText(/pull request/i);
    await user.clear(input);
    await user.type(input, pr);
    await user.click(screen.getByRole('button', {name: /start review/i}));
}

describe('PR Review (authenticated, /api/agent/runs)', () => {
    it('creates a run, polls it while active and renders real steps, findings and taint labels', async () => {
        workspace();
        let created = null;
        let polls = 0;
        server.use(
            http.post('/api/agent/runs', async ({request}) => {
                created = await request.json();
                return HttpResponse.json(agentRun(), {status: 202});
            }),
            http.get(`/api/agent/runs/${RUN_ID}`, () => {
                polls += 1;
                if (polls === 1) {
                    return HttpResponse.json(agentRun({
                        status: 'RUNNING',
                        stepsUsed: 1,
                        steps: [{
                            stepNo: 1,
                            tool: 'getPrDiff',
                            status: 'STARTED',
                            outputChars: null,
                            errorCode: null,
                            startedAt: 'x',
                            durationMs: null
                        }]
                    }));
                }
                return HttpResponse.json(
                    agentRun({
                        status: 'COMPLETED',
                        stepsUsed: 3,
                        model: 'gpt-review',
                        totalTokens: 15500,
                        taintLabels: ['UNTRUSTED_REPO_CONTENT'],
                        result: REPORT,
                        steps: [
                            {
                                stepNo: 1,
                                tool: 'getPrDiff',
                                status: 'OK',
                                outputChars: 900,
                                errorCode: null,
                                startedAt: 'x',
                                durationMs: 40
                            },
                            {
                                stepNo: 2,
                                tool: 'readFile',
                                status: 'REJECTED',
                                outputChars: null,
                                errorCode: 'PATH_NOT_ALLOWED',
                                startedAt: 'x',
                                durationMs: 2
                            },
                            {
                                stepNo: 3,
                                tool: 'searchCode',
                                status: 'OK',
                                outputChars: 300,
                                errorCode: null,
                                startedAt: 'x',
                                durationMs: 20
                            },
                        ],
                    }),
                );
            }),
        );
        const {user} = await signIn({route: '/review'});
        expect(screen.queryByText(/simulated/i)).not.toBeInTheDocument();
        await startReview(user);
        await waitFor(() => expect(created).toEqual({
            repoId: 11,
            goal: 'Review for security, correctness and missing tests.',
            prNumber: 57,
            maxSteps: 8,
            maxTokens: 80000
        }));

        const runPanel = await screen.findByRole('region', {name: /review run/i});
        expect(within(runPanel).getByText(/queued|reviewing/i)).toBeInTheDocument();
        // Phase K: a running review can be cancelled (was: no Cancel button, "can't be cancelled")
        expect(within(runPanel).getByRole('button', {name: /^cancel$/i})).toBeInTheDocument();
        expect(within(runPanel).getByText(/nothing it already posted to GitHub is undone/i)).toBeInTheDocument();

        expect(await screen.findByText('Completed', {}, {timeout: 6000})).toBeInTheDocument();
        const steps = within(runPanel).getByRole('list', {name: /review steps/i});
        expect(within(steps).getByText('Read the pull request diff')).toBeInTheDocument();
        expect(within(steps).getByText(/refused by a guardrail \(PATH_NOT_ALLOWED\)/i)).toBeInTheDocument();
        expect(within(runPanel).getByText(/gpt-review · 15,500 tokens/)).toBeInTheDocument();

        expect(screen.getByText(REPORT.summary)).toBeInTheDocument();
        expect(screen.getByText('Missing ownership check')).toBeInTheDocument();
        expect(screen.getByText('No negative test')).toBeInTheDocument();
        expect(screen.getByText('Untrusted input handled')).toBeInTheDocument();
        // no demo report or demo PR title
        expect(screen.queryByText(/refund endpoint does not check payment ownership/i)).not.toBeInTheDocument();
        expect(screen.queryByText(/add partial refunds/i)).not.toBeInTheDocument();
    });

    it('drafts GitHub actions only on request and reports the proposals waiting for approval', async () => {
        workspace();
        let drafted = null;
        let actionPolls = 0;
        server.use(
            http.post('/api/agent/runs', () => HttpResponse.json(agentRun({
                status: 'COMPLETED',
                result: REPORT
            }), {status: 202})),
            http.post(`/api/agent/runs/${RUN_ID}/actions`, async ({request}) => {
                drafted = await request.json();
                return HttpResponse.json(agentRun({id: ACTION_RUN_ID, status: 'QUEUED'}), {status: 202});
            }),
            http.get(`/api/agent/runs/${ACTION_RUN_ID}`, () => {
                actionPolls += 1;
                return HttpResponse.json(agentRun({
                    id: ACTION_RUN_ID,
                    status: actionPolls > 1 ? 'WAITING_APPROVAL' : 'RUNNING'
                }));
            }),
        );
        const {user} = await signIn({route: '/review'});
        await startReview(user);
        const draft = await screen.findByRole('region', {name: /draft github actions/i});
        expect(drafted).toBeNull();
        await user.click(within(draft).getByRole('button', {name: /draft proposals/i}));
        await waitFor(() => expect(drafted).toEqual({goal: 'Post the critical and high findings as a pull request comment.'}));
        expect(await within(draft).findByText(/1 proposal drafted\. nothing is posted until you approve/i, {}, {timeout: 8000})).toBeInTheDocument();
    });

    it('shows why a run could not start', async () => {
        workspace();
        server.use(http.post('/api/agent/runs', () => HttpResponse.json(problem(503, 'DAILY_TOKEN_BUDGET_EXCEEDED', 'Your daily token budget is used up.'), {status: 503})));
        const {user} = await signIn({route: '/review'});
        await startReview(user);
        expect(await screen.findByText(/daily token budget is used up/i)).toBeInTheDocument();
        expect(screen.getByText(/no review running/i)).toBeInTheDocument();
    });

    it('explains a run that stopped at its step limit', async () => {
        workspace();
        server.use(http.post('/api/agent/runs', () => HttpResponse.json(agentRun({
            status: 'STEP_LIMIT_REACHED',
            errorCode: 'STEP_LIMIT',
            stepsUsed: 8
        }), {status: 202})));
        const {user} = await signIn({route: '/review'});
        await startReview(user);
        expect(await screen.findByText(/step limit was reached/i)).toBeInTheDocument();
        expect(screen.getByText('Step limit reached')).toBeInTheDocument();
    });
});
