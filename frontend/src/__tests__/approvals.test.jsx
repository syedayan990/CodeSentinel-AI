import {describe, expect, it} from 'vitest';
import {screen, waitFor, within} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {fetchCalls} from '../test/setup';
import {APPROVAL_ID, approval, problem, repo} from '../test/fixtures';
import {signIn} from '../test/renderApp';

/*
 * An APPROVE can make the real backend post to GitHub. Here every request is answered by MSW: no
 * backend, outbox or GitHub is involved. The tests check that nothing is sent without an explicit
 * confirmation, and that the request carries exactly what the person confirmed.
 */

function decisions() {
    return fetchCalls.filter((c) => c.method === 'POST' && c.url.startsWith('/api/approvals/'));
}

function serveList(byStatus) {
    server.use(
        http.get('/api/repos', () => HttpResponse.json([repo()])),
        http.get('/api/approvals', ({request}) => {
            const status = new URL(request.url).searchParams.get('status') ?? 'ALL';
            return HttpResponse.json(byStatus[status] ?? []);
        }),
    );
}

describe('Approvals (authenticated)', () => {
    it('lists pending proposals from the API and shows status filters including Expired', async () => {
        serveList({PENDING: [approval()], EXPIRED: [approval({id: 'e1', status: 'EXPIRED', title: 'Old proposal'})]});
        const {user} = await signIn({route: '/approvals'});
        const detail = await screen.findByRole('region', {name: /proposal/i});
        expect(within(detail).getAllByText('octo-org/ledger-api').length).toBeGreaterThan(0);
        expect(within(detail).getByText(/the refund endpoint does not verify ownership/i)).toBeInTheDocument();
        expect(document.querySelector('.demo-flag')).toBeNull();
        await user.click(screen.getByRole('tab', {name: /expired/i}));
        expect(await screen.findByText(/expired before anyone decided/i)).toBeInTheDocument();
        expect(fetchCalls.some((c) => c.url === '/api/approvals?status=EXPIRED')).toBe(true);
    });

    it('sends nothing until the approve-and-post confirmation names the repository and action', async () => {
        serveList({PENDING: [approval()]});
        let sent = null;
        server.use(
            http.post(`/api/approvals/${APPROVAL_ID}`, async ({request}) => {
                sent = await request.json();
                return HttpResponse.json({
                    approval: approval({
                        status: 'APPROVED',
                        decidedAt: new Date().toISOString(),
                        execution: {
                            status: 'PENDING',
                            attempts: 0,
                            externalUrl: null,
                            lastErrorCode: null,
                            completedAt: null
                        }
                    }), alreadyDecided: false
                });
            }),
            http.get(`/api/approvals/${APPROVAL_ID}`, () =>
                HttpResponse.json(approval({
                    status: 'APPROVED',
                    decidedAt: new Date().toISOString(),
                    execution: {
                        status: 'DONE',
                        attempts: 1,
                        externalUrl: 'https://github.com/octo-org/ledger-api/pull/57#issuecomment-1',
                        lastErrorCode: null,
                        completedAt: new Date().toISOString()
                    }
                })),
            ),
        );
        const {user} = await signIn({route: '/approvals'});
        await user.click(await screen.findByRole('button', {name: /^approve$/i}));
        const dialog = await screen.findByRole('dialog');
        expect(within(dialog).getByText(/approve and post this comment to github\?/i)).toBeInTheDocument();
        expect(within(dialog).getAllByText('octo-org/ledger-api').length).toBeGreaterThan(0);
        expect(within(dialog).getByText('Comment on pull request')).toBeInTheDocument();
        expect(within(dialog).getByText(/this is a real action on github/i)).toBeInTheDocument();
        expect(within(dialog).queryByText(/this is a demo/i)).not.toBeInTheDocument();
        expect(decisions()).toHaveLength(0);

        await user.click(within(dialog).getByRole('button', {name: /cancel/i}));
        expect(decisions()).toHaveLength(0);

        await user.click(screen.getByRole('button', {name: /^approve$/i}));
        await user.click(within(await screen.findByRole('dialog')).getByRole('button', {name: /approve and post/i}));
        await waitFor(() => expect(sent).toEqual({decision: 'APPROVE'}));
        expect(decisions()).toHaveLength(1);

        // the proposal moved to Approved; its execution is followed from GET /api/approvals/{id}
        await user.click(screen.getByRole('tab', {name: /approved/i}));
    });

    it('shows execution status and a GitHub link once the outbox has posted', async () => {
        serveList({
            APPROVED: [
                approval({
                    status: 'APPROVED',
                    decidedAt: '2026-12-26T09:20:00Z',
                    execution: {
                        status: 'DONE',
                        attempts: 1,
                        externalUrl: 'https://github.com/octo-org/ledger-api/pull/57#issuecomment-1',
                        lastErrorCode: null,
                        completedAt: '2026-12-26T09:21:00Z'
                    }
                }),
                approval({
                    id: 'f2',
                    title: 'Failed one',
                    status: 'APPROVED',
                    decidedAt: '2026-12-26T09:20:00Z',
                    execution: {
                        status: 'FAILED',
                        attempts: 5,
                        externalUrl: null,
                        lastErrorCode: 'GITHUB_FORBIDDEN',
                        completedAt: null
                    }
                }),
            ],
        });
        const {user} = await signIn({route: '/approvals'});
        await user.click(await screen.findByRole('tab', {name: /approved/i}));
        expect(await screen.findByText(/posted to github/i)).toBeInTheDocument();
        expect(screen.getByRole('link', {name: /view on github/i})).toHaveAttribute('href', 'https://github.com/octo-org/ledger-api/pull/57#issuecomment-1');
        await user.click(screen.getByRole('option', {name: /failed one/i}));
        expect(await screen.findByText(/posting failed \(attempt 5\)/i)).toBeInTheDocument();
        expect(screen.getByText(/GITHUB_FORBIDDEN/)).toBeInTheDocument();
    });

    it('requires the risk acknowledgement before approving a flagged proposal and sends acknowledgeRisks', async () => {
        serveList({
            PENDING: [approval({
                requiresRiskAcknowledgement: true,
                taintLabels: ['INJECTION_SUSPECTED'],
                riskFlags: ['EXTERNAL_LINK']
            })]
        });
        let sent = null;
        server.use(
            http.post(`/api/approvals/${APPROVAL_ID}`, async ({request}) => {
                sent = await request.json();
                return HttpResponse.json({
                    approval: approval({status: 'APPROVED', decidedAt: new Date().toISOString()}),
                    alreadyDecided: false
                });
            }),
            http.get(`/api/approvals/${APPROVAL_ID}`, () => HttpResponse.json(approval({status: 'APPROVED'}))),
        );
        const {user} = await signIn({route: '/approvals'});
        expect(await screen.findByText('Contains a link to an external site')).toBeInTheDocument();
        expect(screen.getByText('Repository content contained instruction-like text')).toBeInTheDocument();
        const approve = screen.getByRole('button', {name: /^approve$/i});
        expect(approve).toBeDisabled();
        await user.click(screen.getByLabelText(/i have read the draft and accept these risks/i));
        expect(approve).toBeEnabled();
        await user.click(approve);
        const dialog = await screen.findByRole('dialog');
        expect(within(dialog).getByText(/you acknowledged these risks/i)).toBeInTheDocument();
        await user.click(within(dialog).getByRole('button', {name: /approve and post/i}));
        await waitFor(() => expect(sent).toEqual({decision: 'APPROVE', acknowledgeRisks: true}));
    });

    it('handles RISK_ACKNOWLEDGEMENT_REQUIRED from the server: shows the flags and asks again', async () => {
        serveList({PENDING: [approval()]});
        const bodies = [];
        server.use(
            http.post(`/api/approvals/${APPROVAL_ID}`, async ({request}) => {
                const body = await request.json();
                bodies.push(body);
                if (!body.acknowledgeRisks) {
                    return HttpResponse.json(problem(409, 'RISK_ACKNOWLEDGEMENT_REQUIRED', 'Approving this proposal requires acknowledging its risks.', {
                        taintLabels: ['INJECTION_SUSPECTED'],
                        riskFlags: ['MENTION']
                    }), {status: 409});
                }
                return HttpResponse.json({approval: approval({status: 'APPROVED'}), alreadyDecided: false});
            }),
            http.get(`/api/approvals/${APPROVAL_ID}`, () => HttpResponse.json(approval({status: 'APPROVED'}))),
        );
        const {user} = await signIn({route: '/approvals'});
        await user.click(await screen.findByRole('button', {name: /^approve$/i}));
        await user.click(within(await screen.findByRole('dialog')).getByRole('button', {name: /approve and post/i}));
        expect(await screen.findByText(/refused to approve without an explicit acknowledgement/i)).toBeInTheDocument();
        expect(screen.getAllByText('Mentions a GitHub user or team').length).toBeGreaterThan(0);
        expect(bodies).toEqual([{decision: 'APPROVE'}]);
        expect(screen.getByRole('button', {name: /^approve$/i})).toBeDisabled();
        await user.click(screen.getByLabelText(/i have read the draft and accept these risks/i));
        await user.click(screen.getByRole('button', {name: /^approve$/i}));
        await user.click(within(await screen.findByRole('dialog')).getByRole('button', {name: /approve and post/i}));
        await waitFor(() => expect(bodies[1]).toEqual({decision: 'APPROVE', acknowledgeRisks: true}));
    });

    it('handles SCOPE_UPGRADE_REQUIRED with the required scope and a safe upgrade link', async () => {
        serveList({PENDING: [approval()]});
        server.use(
            http.post(`/api/approvals/${APPROVAL_ID}`, () =>
                HttpResponse.json(
                    problem(409, 'SCOPE_UPGRADE_REQUIRED', 'Additional GitHub permission is required.', {
                        requiredScope: 'public_repo',
                        upgradeUrl: 'http://localhost:8080/oauth2/authorization/github?scope_upgrade=public_repo',
                    }),
                    {status: 409},
                ),
            ),
        );
        const {user} = await signIn({route: '/approvals'});
        await user.click(await screen.findByRole('button', {name: /^approve$/i}));
        await user.click(within(await screen.findByRole('dialog')).getByRole('button', {name: /approve and post/i}));
        expect(await screen.findByText(/additional github permission is required/i)).toBeInTheDocument();
        const link = screen.getByRole('link', {name: /grant public_repo on github/i});
        expect(link).toHaveAttribute('href', 'http://localhost:8080/oauth2/authorization/github?scope_upgrade=public_repo');
        expect(link).not.toHaveAttribute('target'); // same tab: GitHub sign-in comes back to the app's #/auth/callback
        expect(within(screen.getByRole('region', {name: /proposal/i})).getByText('Pending')).toBeInTheDocument(); // nothing was approved
    });

    it('rejects after confirmation, sending only REJECT', async () => {
        const pending = [approval()];
        serveList({PENDING: pending});
        let sent = null;
        server.use(
            http.post(`/api/approvals/${APPROVAL_ID}`, async ({request}) => {
                sent = await request.json();
                pending.length = 0; // the server no longer lists it as pending
                return HttpResponse.json({
                    approval: approval({status: 'REJECTED', decidedAt: new Date().toISOString()}),
                    alreadyDecided: false
                });
            }),
        );
        const {user} = await signIn({route: '/approvals'});
        await user.click(await screen.findByRole('button', {name: /^reject$/i}));
        await user.click(within(await screen.findByRole('dialog')).getByRole('button', {name: /^reject$/i}));
        await waitFor(() => expect(sent).toEqual({decision: 'REJECT'}));
        expect(await screen.findByText(/nothing waiting for you/i)).toBeInTheDocument();
    });

    it('shows an expired-proposal refusal and reloads its state', async () => {
        serveList({PENDING: [approval()]});
        server.use(
            http.post(`/api/approvals/${APPROVAL_ID}`, () => HttpResponse.json(problem(409, 'APPROVAL_EXPIRED', 'This approval has expired.'), {status: 409})),
            http.get(`/api/approvals/${APPROVAL_ID}`, () => HttpResponse.json(approval({status: 'EXPIRED'}))),
        );
        const {user} = await signIn({route: '/approvals'});
        await user.click(await screen.findByRole('button', {name: /^approve$/i}));
        await user.click(within(await screen.findByRole('dialog')).getByRole('button', {name: /approve and post/i}));
        expect(await screen.findByText(/this approval has expired/i)).toBeInTheDocument();
        await waitFor(() => expect(fetchCalls.some((c) => c.method === 'GET' && c.url === `/api/approvals/${APPROVAL_ID}`)).toBe(true));
    });

    it('shows a load error with retry instead of sample proposals', async () => {
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/approvals', () => HttpResponse.json(problem(500, 'INTERNAL_SERVER_ERROR', 'Unexpected error.'), {status: 500})),
        );
        await signIn({route: '/approvals'});
        expect(await screen.findByText(/couldn't load proposals/i)).toBeInTheDocument();
        expect(screen.queryByText(/demo/i)).not.toBeInTheDocument();
    });
});
