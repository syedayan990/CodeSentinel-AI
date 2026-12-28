import {describe, expect, it} from 'vitest';
import {screen, within} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {fetchCalls} from '../test/setup';
import {approval, repo} from '../test/fixtures';
import {signIn} from '../test/renderApp';

describe('Overview (authenticated)', () => {
    it('shows real repository and pending-approval counts and marks panels that have no API', async () => {
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo(), repo({
                id: 12,
                fullName: 'o/b',
                status: 'CONNECTED',
                isPrivate: false
            }), repo({id: 13, fullName: 'o/c'})])),
            http.get('/api/approvals', ({request}) =>
                HttpResponse.json(new URL(request.url).searchParams.get('status') === 'PENDING' ? [approval(), approval({id: 'x2'})] : []),
            ),
        );
        await signIn();
        // Phase M: the KPI strip is gone; the same real counts are in the Repositories summary and the decision card
        const repos = await screen.findByRole('region', {name: /^repositories$/i});
        expect(await within(repos).findByText(/^3 connected, 2 ready to ask$/)).toBeInTheDocument();
        const decision = await screen.findByRole('region', {name: /needs your decision/i});
        expect(within(decision).getByText('2')).toBeInTheDocument();
        expect(within(decision).getByRole('link', {name: 'Review proposals'})).toHaveAttribute('href', '#/approvals');
        expect(fetchCalls.some((c) => c.url === '/api/approvals?status=PENDING')).toBe(true);

        expect(screen.getByText(/no activity feed yet/i)).toBeInTheDocument();
        expect(screen.getByText(/run history isn't available/i)).toBeInTheDocument();
        expect(screen.getByText(/usage isn't available here/i)).toBeInTheDocument();
        // none of the demo values
        expect(screen.queryByText(/add partial refunds/i)).not.toBeInTheDocument();
        expect(screen.queryByText(/est\. cost/i)).not.toBeInTheDocument();
        expect(document.querySelector('.demo-flag')).toBeNull();
    });
});
