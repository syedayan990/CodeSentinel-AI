import {beforeEach, describe, expect, it, vi} from 'vitest';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {act, screen, waitFor, within} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {problem, repo} from '../test/fixtures';
import {navigate, signIn} from '../test/renderApp';
import {COLLAPSE_KEY} from '../layouts/AppLayout';
import {DRAWER_QUERY, RAIL_QUERY} from '../layouts/breakpoints';

const ROUTES = [
    ['/', 'Overview'],
    ['/repositories', 'Repositories'],
    ['/chat', 'Code Chat'],
    ['/review', 'PR Review'],
    ['/approvals', 'Approvals'],
    ['/observability', 'Observability'],
    ['/settings', 'Settings'],
];

function workspace() {
    server.use(
        http.get('/api/repos', () => HttpResponse.json([repo()])),
        http.get('/api/approvals', () => HttpResponse.json([])),
        // anything else a page reads answers with an error state; the shell must not depend on it
        http.all('/api/*', () => HttpResponse.json(problem(503, 'UNAVAILABLE', 'Not available in this test.'), {status: 503})),
    );
}

function sidebar() {
    return screen.getByRole('complementary', {name: /main navigation/i});
}

/** Pretends the viewport matches `query` (jsdom has no layout, so media queries are stubbed). */
function viewport(query) {
    vi.spyOn(window, 'matchMedia').mockImplementation((q) => ({
        matches: q === query || q.includes('prefers-reduced-motion'),
        media: q,
        onchange: null,
        addEventListener() {
        },
        removeEventListener() {
        },
        addListener() {
        },
        removeListener() {
        },
        dispatchEvent: () => false,
    }));
}

/** A viewport that can change while the app is mounted (fires matchMedia change listeners). */
function resizableViewport(initial) {
    let current = initial;
    const listeners = new Set();
    vi.spyOn(window, 'matchMedia').mockImplementation((q) => ({
        get matches() {
            return q === current || q.includes('prefers-reduced-motion');
        },
        media: q,
        onchange: null,
        addEventListener: (_, fn) => listeners.add(fn),
        removeEventListener: (_, fn) => listeners.delete(fn),
        addListener() {
        },
        removeListener() {
        },
        dispatchEvent: () => false,
    }));
    return (next) =>
        act(() => {
            current = next;
            listeners.forEach((fn) => fn());
        });
}

beforeEach(() => localStorage.clear());

describe('App shell: sidebar on every authenticated route', () => {
    it('keeps the sidebar mounted and highlights exactly the current page while navigating', async () => {
        workspace();
        const {user} = await signIn({route: '/'});
        const first = await screen.findByRole('complementary', {name: /main navigation/i});

        // forward through every page, then back to the start, all through the sidebar (no reload)
        for (const [route, label] of [...ROUTES.slice(1), ROUTES[0]]) {
            if (route === '/') {
                // navigate() skips '/', so go back to Overview by its sidebar link
                await user.click(within(sidebar()).getByRole('link', {name: /^Overview$/}));
                await waitFor(() => expect(window.location.hash).toBe('#/'));
                await waitFor(() => expect(document.querySelector('.route-view.is-leaving')).toBeNull());
            } else {
                await navigate(user, route);
            }
            const nav = sidebar();
            expect(nav).toBe(first); // same element: never unmounted by a route change
            const current = within(nav).getAllByRole('link').filter((a) => a.getAttribute('aria-current') === 'page');
            expect(current).toHaveLength(1);
            expect(current[0]).toHaveTextContent(label);
            expect(current[0]).toHaveClass('is-active');
            for (const [, other] of ROUTES) {
                expect(within(nav).getByRole('link', {name: new RegExp(`^${other}$`)})).toBeInTheDocument();
            }
        }
    });
});

describe('App shell: desktop collapse / expand', () => {
    it('starts expanded on a first visit, and the toggle stays reachable and labelled in both states', async () => {
        workspace();
        const {user} = await signIn({route: '/repositories'});
        const nav = await screen.findByRole('complementary', {name: /main navigation/i});
        expect(nav).not.toHaveClass('is-icon-only');

        const collapse = within(nav).getByRole('button', {name: /collapse sidebar/i});
        expect(collapse).toHaveAttribute('aria-expanded', 'true');
        expect(collapse).toHaveAttribute('aria-controls', nav.id);

        await user.click(collapse);
        expect(nav).toHaveClass('is-icon-only');
        const expand = within(nav).getByRole('button', {name: /expand sidebar/i});
        expect(expand).toHaveAttribute('aria-expanded', 'false');
        expect(localStorage.getItem(COLLAPSE_KEY)).toBe('1');
        // the selected page is unchanged
        expect(within(nav).getByRole('link', {name: /^Repositories$/})).toHaveAttribute('aria-current', 'page');
        // nothing in the footer can push the toggle out of the rail any more
        expect(nav.querySelector('.sidebar-foot-text')).toBeInTheDocument();

        await user.click(expand);
        expect(nav).not.toHaveClass('is-icon-only');
        expect(localStorage.getItem(COLLAPSE_KEY)).toBe('0');
    });

    it('remembers a collapsed sidebar across visits', async () => {
        localStorage.setItem(COLLAPSE_KEY, '1');
        workspace();
        await signIn({route: '/'});
        const nav = await screen.findByRole('complementary', {name: /main navigation/i});
        expect(nav).toHaveClass('is-icon-only');
        expect(within(nav).getByRole('button', {name: /expand sidebar/i})).toHaveAttribute('aria-expanded', 'false');
    });

    it('collapsed icons show their names as tooltips on keyboard focus (and Escape hides them)', async () => {
        localStorage.setItem(COLLAPSE_KEY, '1');
        workspace();
        await signIn({route: '/'});
        const link = within(await screen.findByRole('complementary', {name: /main navigation/i})).getByRole('link', {name: /^Code Chat$/});

        act(() => link.focus());
        const tip = await screen.findByRole('tooltip');
        expect(tip).toHaveTextContent('Code Chat');
        expect(link).toHaveAttribute('aria-describedby', tip.id);

        act(() => document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape'})));
        await waitFor(() => expect(screen.queryByRole('tooltip')).not.toBeInTheDocument());
    });

    it('shows no tooltips while expanded (the labels are visible)', async () => {
        workspace();
        await signIn({route: '/'});
        const link = within(await screen.findByRole('complementary', {name: /main navigation/i})).getByRole('link', {name: /^Code Chat$/});
        act(() => link.focus());
        await new Promise((r) => setTimeout(r, 200));
        expect(screen.queryByRole('tooltip')).not.toBeInTheDocument();
    });
});

describe('App shell: tablet rail', () => {
    it('is always icon-only with tooltips and no collapse toggle, whatever was saved', async () => {
        viewport(RAIL_QUERY);
        workspace();
        await signIn({route: '/'});
        const nav = await screen.findByRole('complementary', {name: /main navigation/i});
        expect(nav).toHaveClass('is-icon-only');
        expect(within(nav).queryByRole('button', {name: /collapse sidebar|expand sidebar/i})).not.toBeInTheDocument();
        act(() => within(nav).getByRole('link', {name: /^Settings$/}).focus());
        expect(await screen.findByRole('tooltip')).toHaveTextContent('Settings');
    });
});

describe('App shell: phone drawer', () => {
    it('opens from an accessible menu button, closes on Escape and returns focus', async () => {
        viewport(DRAWER_QUERY);
        workspace();
        const {user} = await signIn({route: '/'});
        const nav = await screen.findByRole('complementary', {name: /main navigation/i});
        const menu = screen.getByRole('button', {name: /open navigation/i});

        expect(menu).toHaveAttribute('aria-expanded', 'false');
        expect(menu).toHaveAttribute('aria-controls', nav.id);
        expect(nav).toHaveAttribute('inert'); // closed: its links are not tab stops
        expect(nav).not.toHaveClass('is-icon-only'); // the drawer always shows labels

        await user.click(menu);
        expect(menu).toHaveAttribute('aria-expanded', 'true');
        expect(nav).not.toHaveAttribute('inert');
        const close = within(nav).getByRole('button', {name: /close navigation/i});
        await waitFor(() => expect(close).toHaveFocus());

        await user.keyboard('{Escape}');
        expect(menu).toHaveAttribute('aria-expanded', 'false');
        expect(nav).toHaveAttribute('inert');
        await waitFor(() => expect(menu).toHaveFocus());
    });

    it('closes on backdrop click, on its close button, and after navigating', async () => {
        viewport(DRAWER_QUERY);
        workspace();
        const {user} = await signIn({route: '/'});
        const nav = await screen.findByRole('complementary', {name: /main navigation/i});
        const menu = screen.getByRole('button', {name: /open navigation/i});

        await user.click(menu);
        await user.click(document.querySelector('.mobile-backdrop'));
        expect(menu).toHaveAttribute('aria-expanded', 'false');

        await user.click(menu);
        await user.click(within(nav).getByRole('button', {name: /close navigation/i}));
        expect(menu).toHaveAttribute('aria-expanded', 'false');

        await user.click(menu);
        await user.click(within(nav).getByRole('link', {name: /^Approvals$/}));
        await waitFor(() => expect(window.location.hash).toBe('#/approvals'));
        expect(menu).toHaveAttribute('aria-expanded', 'false');
        expect(within(nav).getByRole('link', {name: /^Approvals$/})).toHaveAttribute('aria-current', 'page');
    });
});

describe('App shell: drawer focus trap', () => {
    async function openDrawer() {
        viewport(DRAWER_QUERY);
        workspace();
        const app = await signIn({route: '/'});
        const nav = await screen.findByRole('complementary', {name: /main navigation/i});
        const menu = screen.getByRole('button', {name: /open navigation/i});
        await app.user.click(menu);
        const close = within(nav).getByRole('button', {name: /close navigation/i});
        await waitFor(() => expect(close).toHaveFocus());
        const links = within(nav).getAllByRole('link');
        return {...app, nav, menu, close, first: links[0], last: links[links.length - 1]};
    }

    it('Tab from the last control wraps to the first, Shift+Tab from the first wraps to the last', async () => {
        const {user, nav, first, last} = await openDrawer();
        // the first focusable element in the drawer is the brand link, then the close button, then the nav
        expect(first).toHaveAccessibleName(/codesentinel ai/i);

        act(() => last.focus());
        await user.tab();
        expect(first).toHaveFocus();

        await user.tab({shift: true});
        expect(last).toHaveFocus();

        // ordinary Tab inside the drawer moves normally
        await user.tab({shift: true});
        expect(nav.contains(document.activeElement)).toBe(true);
        expect(last).not.toHaveFocus();
    });

    it('makes the rest of the app inert and pulls stray focus back into the drawer', async () => {
        const {nav, first} = await openDrawer();
        const main = document.querySelector('.shell-main');
        expect(main).toHaveAttribute('inert');
        act(() => screen.getByRole('button', {name: /open navigation/i}).focus()); // something outside
        expect(first).toHaveFocus();
        expect(nav.contains(document.activeElement)).toBe(true);
    });

    it('Escape closes it, restores focus to the menu button and removes the trap', async () => {
        const {user, menu, nav} = await openDrawer();
        await user.keyboard('{Escape}');
        expect(menu).toHaveAttribute('aria-expanded', 'false');
        await waitFor(() => expect(menu).toHaveFocus());
        expect(document.querySelector('.shell-main')).not.toHaveAttribute('inert');
        expect(nav).toHaveAttribute('inert');

        // no trap left behind: Tab now leaves the menu button for the rest of the page
        await user.tab();
        expect(nav.contains(document.activeElement)).toBe(false);
        expect(document.activeElement).not.toBe(document.body);
    });

    it('growing past phone width closes the drawer, drops the trap and does not steal focus', async () => {
        const resize = resizableViewport(DRAWER_QUERY);
        workspace();
        const {user} = await signIn({route: '/'});
        const nav = await screen.findByRole('complementary', {name: /main navigation/i});
        await user.click(screen.getByRole('button', {name: /open navigation/i}));
        const close = within(nav).getByRole('button', {name: /close navigation/i});
        await waitFor(() => expect(close).toHaveFocus());

        resize(RAIL_QUERY);

        await waitFor(() => expect(document.querySelector('.shell-main')).not.toHaveAttribute('inert'));
        expect(nav).not.toHaveAttribute('inert');
        expect(nav).toHaveClass('is-icon-only'); // now the tablet rail
        expect(within(nav).queryByRole('button', {name: /close navigation/i})).not.toBeInTheDocument();
        expect(screen.getByRole('button', {name: /open navigation/i})).toHaveAttribute('aria-expanded', 'false');

        // the trap is gone: Tab from the rail's last control (Settings; the rail has no toggle) leaves the
        // sidebar for the page instead of wrapping back to its first control
        const settings = within(nav).getByRole('link', {name: /^Settings$/});
        act(() => settings.focus());
        await user.tab();
        expect(nav.contains(document.activeElement)).toBe(false);
        expect(document.activeElement).not.toBe(document.body);

        // back to phone width: the drawer starts closed
        resize(DRAWER_QUERY);
        await waitFor(() => expect(nav).toHaveAttribute('inert'));
        expect(document.querySelector('.shell-main')).not.toHaveAttribute('inert');
    });

    it('unmounting while open removes exactly the listeners the trap added', async () => {
        const add = vi.spyOn(document, 'addEventListener');
        const {unmount} = await openDrawer();
        const remove = vi.spyOn(document, 'removeEventListener');
        const trapHandlers = add.mock.calls.filter(([type]) => type === 'keydown' || type === 'focusin').map(([, fn]) => fn);
        expect(trapHandlers.length).toBeGreaterThanOrEqual(2);

        unmount();

        const removedHandlers = remove.mock.calls.map(([, fn]) => fn);
        for (const [type] of [['keydown'], ['focusin']]) {
            const added = add.mock.calls.filter(([t]) => t === type).map(([, fn]) => fn);
            expect(added.some((fn) => removedHandlers.includes(fn)), type).toBe(true);
        }
    });
});

describe('App shell: responsive CSS contracts', () => {
    // read from disk: Vitest does not process CSS, so a ?raw import is empty here (root = frontend/)
    const read = (name) => readFileSync(resolve(process.cwd(), `src/styles/${name}`), 'utf8');
    const layout = read('layout.css');
    const tokens = read('tokens.css');
    const block = (css, query) => {
        const start = css.indexOf(`@media (${query}) {`);
        expect(start).toBeGreaterThan(-1);
        const next = css.indexOf('@media', start + 1);
        return css.slice(start, next === -1 ? undefined : next);
    };

    it('uses the requested widths and a single easing for the width animation', () => {
        expect(tokens).toMatch(/--sidebar-w:\s*248px/);
        expect(tokens).toMatch(/--sidebar-w-collapsed:\s*72px/);
        expect(layout).toMatch(/\.shell\s*\{[^}]*transition:\s*grid-template-columns var\(--dur-sidebar\) var\(--ease-sidebar\)/);
    });

    it('keeps the sidebar in the grid as the icon rail at 641-960px instead of moving it off-screen', () => {
        const tablet = block(layout, 'max-width: 960px');
        expect(tablet).toContain('grid-template-columns: var(--sidebar-w-collapsed) minmax(0, 1fr)');
        expect(tablet).not.toMatch(/translateX|position:\s*fixed/);
    });

    it('uses the off-canvas drawer only at phone widths', () => {
        const phone = block(layout, 'max-width: 640px');
        expect(phone).toMatch(/\.sidebar\s*\{[^}]*position:\s*fixed[^}]*translateX\(-100%\)[^}]*visibility:\s*hidden/);
        expect(phone).toMatch(/\.header-menu-button\s*\{\s*display:\s*inline-flex/);
    });

    it('never lets the page scroll sideways and lays content out against the room next to the sidebar', () => {
        expect(layout).toMatch(/\.shell\s*\{[^}]*overflow:\s*hidden/);
        expect(layout).toMatch(/\.shell-content\s*\{[^}]*container:\s*content \/ inline-size/);
        expect(layout).toMatch(/\.sidebar-nav\s*\{[^}]*overflow-x:\s*hidden/);
    });

    it('keeps the fixes found by rendering in a real browser (Edge, 390-1440px)', () => {
        // the menu button rule must out-rank .btn { display: inline-flex } from controls.css (loaded later)
        expect(layout).toMatch(/\.header \.header-menu-button,\s*\.mobile-backdrop\s*\{\s*display:\s*none/);
        // the full-bleed chat page must out-rank the narrow-screen .page padding later in the same file
        expect(layout).toMatch(/\.page\.page--flush\s*\{\s*padding:\s*0/);
        // the breadcrumb never wraps
        expect(layout).toMatch(/\.crumbs\s*\{[^}]*white-space:\s*nowrap/);
        // filter tabs scroll inside themselves on phones instead of widening the page
        expect(read('controls.css')).toMatch(/\.tabs\s*\{[^}]*overflow-x:\s*auto/);
    });

    it('lets panels shrink and reflows KPI strips instead of clipping them', () => {
        expect(read('controls.css')).toMatch(/\.panel,\s*\.grid > \*\s*\{\s*min-width:\s*0/);
        const data = read('data.css');
        // balanced KPI rows against the content width: 5 / 3+2 / 2+2+1 / 1 and 4 / 2+2 / 1
        expect(data).toMatch(/\.stat-strip--5\s*\{\s*grid-template-columns:\s*repeat\(5, minmax\(0, 1fr\)\)/);
        expect(data).toMatch(/@container content \(max-width: 999px\)\s*\{\s*\.stat-strip--5\s*\{\s*grid-template-columns:\s*repeat\(6, minmax\(0, 1fr\)\)/);
        expect(data).toMatch(/\.stat-strip--5 > \.stat:nth-child\(n \+ 4\)\s*\{\s*grid-column:\s*span 3/);
        expect(data).toMatch(/\.stat-strip--5 > \.stat:last-child\s*\{\s*grid-column:\s*1 \/ -1/);
        expect(data).not.toMatch(/repeat\(var\(--cols|auto-fit/);
        // page layouts use container queries, not viewport media queries
        expect(read('chat.css')).toMatch(/@container content \(max-width: 780px\)/);
        expect(read('review.css')).toMatch(/@container content \(max-width: 860px\)/);
    });
});
