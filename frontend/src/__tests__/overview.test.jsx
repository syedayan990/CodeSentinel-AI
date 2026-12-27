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
        const summary = await screen.findByRole('region', {name: /workspace summary/i});
        const stat = (label) => within(summary).getByText(label).closest('button');
        expect(await within(stat('Connected repositories')).findByText('3')).toBeInTheDocument();
        expect(await within(stat('Waiting for approval')).findByText('2')).toBeInTheDocument();
        expect(within(stat('PR reviews')).getByText('—')).toBeInTheDocument();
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
