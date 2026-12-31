import {describe, expect, it} from 'vitest';
import {screen, within} from '@testing-library/react';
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

    it('saves the voice input language in this browser', async () => {
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/approvals', () => HttpResponse.json([])),
        );
        const {user} = await signIn({route: '/settings'});
        await user.click(await screen.findByRole('tab', {name: /^preferences$/i}));
        const language = screen.getByRole('group', {name: 'Voice input language'});
        expect(within(language).getByRole('button', {name: 'English (India)'})).toHaveAttribute('aria-pressed', 'true');
        await user.click(within(language).getByRole('button', {name: 'Hindi'}));
        expect(JSON.parse(localStorage.getItem('codesentinel.preferences')).voiceLang).toBe('hi-IN');
    });
});
