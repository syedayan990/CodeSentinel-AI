import { expect } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import App from '../App';
import { server } from './server';
import { ME, makeJwt } from './fixtures';

/** Moves to another page through the sidebar, like a person would, and waits for it to render. */
export async function navigate(user, route) {
  if (route === '/') return;
  const link = await waitFor(() => {
    const el = document.querySelector(`.sidebar a[href="#${route}"]`) ?? document.querySelector(`a[href="#${route}"]`);
    if (!el) throw new Error(`no link to ${route}`);
    return el;
  });
  await user.click(link);
  await waitFor(() => expect(window.location.hash).toBe(`#${route}`));
  await waitFor(() => expect(document.querySelector('.route-view.is-leaving')).toBeNull());
}

/** Renders the whole app (all providers, HashRouter) at a hash route. */
export function renderApp(route = '/login') {
  window.location.hash = `#${route}`;
  const user = userEvent.setup();
  const utils = render(<App />);
  return { user, ...utils };
}

/**
 * Signs in the way the real app does after "Continue with GitHub": the backend has sent the browser to
 * #/auth/callback with its HttpOnly hand-off cookie, and the page redeems it with POST /api/auth/exchange.
 * `exchange` records each exchange request so tests can inspect it.
 */
export async function signIn({ route = '/', token = makeJwt(), me = ME } = {}) {
  const exchange = [];
  server.use(
    http.post('/api/auth/exchange', ({ request }) => {
      exchange.push({ header: request.headers.get('X-CodeSentinel-Login'), authorization: request.headers.get('Authorization') });
      return HttpResponse.json({ accessToken: token, tokenType: 'Bearer', expiresIn: 900 });
    }),
    http.get('/api/me', () => HttpResponse.json(me)),
  );
  const app = renderApp('/auth/callback');
  await waitFor(() => expect(window.location.hash).toBe('#/'));
  await navigate(app.user, route);
  return { ...app, token, exchange };
}

/** Enters demo mode through the sign-in page. */
export async function enterDemo(route = '/') {
  const app = renderApp('/login');
  await app.user.click(await screen.findByRole('button', { name: /explore with sample data/i }));
  await waitFor(() => expect(window.location.hash).toBe('#/'));
  await navigate(app.user, route);
  return app;
}
