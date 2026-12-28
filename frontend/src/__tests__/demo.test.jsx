import {describe, expect, it, vi} from 'vitest';
import {screen, waitFor, within} from '@testing-library/react';
import {fetchCalls} from '../test/setup';
import {enterDemo, navigate} from '../test/renderApp';

describe('demo mode', () => {
    it('works without a backend: every page and simulated action makes zero network requests', async () => {
        const fetchSpy = vi.spyOn(globalThis, 'fetch');
        const {user} = await enterDemo();
        // Phase K: the only request before demo mode is the sign-in page's one session-restore refresh (answered 401);
        // from here on, demo mode itself must make none
        expect(fetchCalls.map((c) => c.url)).toEqual(['/api/auth/refresh']);
        fetchCalls.length = 0;
        fetchSpy.mockClear();
        expect(screen.getByText('Demo mode')).toBeInTheDocument();
        expect(document.querySelector('.demo-flag')).not.toBeNull();

        // Repositories: simulated indexing and connecting
        await navigate(user, '/repositories');
        expect(await screen.findByText(/payments-gateway/)).toBeInTheDocument();
        // index the last repository, so the selected one stays ready for chat and review
        const indexButtons = screen.getAllByRole('button', {name: /^(index|re-index|retry)$/i}).filter((b) => !b.disabled);
        await user.click(indexButtons[indexButtons.length - 1]);
        expect(await screen.findByText(/simulated in this browser/i)).toBeInTheDocument();
        await user.click(screen.getByRole('button', {name: /connect repository/i}));
        const dialog = await screen.findByRole('dialog');
        expect(within(dialog).getByText(/connecting adds it to this demo only/i)).toBeInTheDocument();
        await user.click(within(dialog).getByRole('button', {name: /cancel/i}));

        // Chat: scripted answers, clearly labelled
        await navigate(user, '/chat');
        expect(await screen.findByText(/simulated answers/i)).toBeInTheDocument();
        await user.click(screen.getAllByRole('button', {name: /where is refundservice defined/i})[0]);
        await waitFor(() => expect(document.querySelector('.turn')).not.toBeNull());

        // Review: simulated, with the demo-only Cancel
        await navigate(user, '/review');
        expect(await screen.findByText('Simulated')).toBeInTheDocument();
        await user.click(screen.getByRole('button', {name: /start review/i}));
        expect(await screen.findByRole('button', {name: /cancel/i})).toBeInTheDocument();
        await user.click(screen.getByRole('button', {name: /cancel/i}));

        // Approvals: a demo decision is never presented as a GitHub action
        await navigate(user, '/approvals');
        const approve = (await screen.findAllByRole('button', {name: /^approve$/i}))[0];
        if (approve.disabled) await user.click(screen.getByLabelText(/accept these risks/i));
        await user.click(screen.getByRole('button', {name: /^approve$/i}));
        const confirm = await screen.findByRole('dialog');
        expect(within(confirm).getByText(/this is a demo/i)).toBeInTheDocument();
        expect(within(confirm).queryByText(/real action on github/i)).not.toBeInTheDocument();
        await user.click(within(confirm).getByRole('button', {name: /^approve$/i}));
        expect(await screen.findByText(/approved in this demo/i)).toBeInTheDocument();

        await navigate(user, '/observability');
        expect(await screen.findByText(/observability/i, {selector: 'h1'})).toBeInTheDocument();
        await navigate(user, '/settings');

        expect(fetchCalls).toEqual([]);
        expect(fetchSpy).not.toHaveBeenCalled();
    });
});
