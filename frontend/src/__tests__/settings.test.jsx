import {describe, expect, it} from 'vitest';
import {screen} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {signIn} from '../test/renderApp';

describe('Settings (authenticated)', () => {
    it('shows the GitHub identity from GET /api/me and keeps preferences in this browser only', async () => {
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/approvals', () => HttpResponse.json([])),
        );
        const {user} = await signIn({route: '/settings'});
        expect((await screen.findAllByText('Octo Developer')).length).toBeGreaterThan(0);
        expect(screen.getAllByText(/octo-dev/).length).toBeGreaterThan(0);
        expect(screen.queryByText(/postgres/i)).not.toBeInTheDocument();
        await user.click(screen.getByRole('tab', {name: /^preferences$/i}));
        expect(await screen.findByText(/saved in this browser only/i)).toBeInTheDocument();
    });
});
