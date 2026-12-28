import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '../test/server';
import { ME, repo } from '../test/fixtures';
import { enterDemo, signIn } from '../test/renderApp';
import { sseResponse } from '../test/sse';
import { chatWelcomeHeading, greetingName } from '../lib/chatGreeting';

/** Code Chat start screen: greeting from the signed-in user's own profile, repo name from the selected repository. */

function workspace(repos = [repo()]) {
  server.use(
    http.get('/api/repos', () => HttpResponse.json(repos)),
    http.get('/api/approvals', () => HttpResponse.json([])),
  );
}

const heading = () => screen.findByRole('heading', { level: 1, name: /what would you like to know about/i });

describe('greetingName / chatWelcomeHeading', () => {
  it('uses the first word of the display name, else the login, else nothing', () => {
    expect(greetingName({ name: 'Syed Ayan Husain', login: 'syed' })).toBe('Syed');
    expect(greetingName({ name: '  Priya   Sharma ', login: 'priya' })).toBe('Priya');
    expect(greetingName({ name: null, login: 'rahul123' })).toBe('rahul123');
    expect(greetingName({ name: '   ', login: 'rahul123' })).toBe('rahul123');
    expect(greetingName({ name: null, login: null })).toBeNull();
    expect(greetingName(null)).toBeNull();
  });

  it('demo mode never greets by name', () => {
    expect(chatWelcomeHeading({ mode: 'demo', identity: { name: 'Demo workspace' }, repoName: 'x' })).toBe('What would you like to know about x?');
    expect(chatWelcomeHeading({ mode: 'session', identity: { name: 'Priya Sharma' }, repoName: 'x' })).toBe('Hi Priya, what would you like to know about x?');
  });
});

describe('Code Chat start screen (live)', () => {
  it('greets the signed-in user by the first word of their GitHub display name', async () => {
    workspace();
    await signIn({ route: '/chat', me: { ...ME, name: 'Octo Developer' } });
    expect(await heading()).toHaveTextContent('Hi Octo, what would you like to know about ledger-api?');
    expect(screen.getByText('Answers come straight from the code, with the exact files and lines.')).toBeInTheDocument();
    expect(screen.queryByText(/try one of these/i)).not.toBeInTheDocument();
  });

  it('falls back to the GitHub login when there is no display name', async () => {
    workspace();
    await signIn({ route: '/chat', me: { ...ME, name: null, login: 'rahul123' } });
    expect(await heading()).toHaveTextContent('Hi rahul123, what would you like to know about ledger-api?');
  });

  it('drops the greeting when neither a name nor a login is available', async () => {
    workspace();
    await signIn({ route: '/chat', me: { ...ME, name: '', login: '' } });
    expect(await heading()).toHaveTextContent(/^What would you like to know about ledger-api\?$/);
  });

  it('the repository name follows the selected repository', async () => {
    workspace([repo(), repo({ id: 12, fullName: 'octo-org/spring-petclinic' })]);
    const { user } = await signIn({ route: '/chat' });
    expect(await heading()).toHaveTextContent(/about ledger-api\?$/);
    await user.selectOptions(screen.getByLabelText('Repository'), '12');
    expect(await heading()).toHaveTextContent(/about spring-petclinic\?$/);
  });

  it('a repository that is not indexed yet gets the existing guidance and no greeting', async () => {
    workspace([repo({ status: 'CONNECTED' })]);
    await signIn({ route: '/chat' });
    const conversation = await screen.findByRole('region', { name: 'Conversation' });
    expect(await within(conversation).findByText(/octo-org\/ledger-api is not indexed yet\. Index it from Repositories first\./)).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: /what would you like to know/i })).not.toBeInTheDocument();
  });
});

describe('Code Chat start screen: live starter questions', () => {
  it('shows the 4 generic starter chips, and clicking one sends exactly that question', async () => {
    workspace();
    let body = null;
    server.use(
      http.post('/api/chat/stream', async ({ request }) => {
        body = await request.json();
        return sseResponse([]);
      }),
    );
    const { user } = await signIn({ route: '/chat' });
    const chips = await screen.findByLabelText('Suggested questions');
    expect(chips).toHaveClass('suggestions--chips');
    expect(within(chips).getAllByRole('button').map((b) => b.textContent)).toEqual([
      'What does this project do?',
      'How is the code organised?',
      'Where is the configuration?',
      'What are the main entry points?',
    ]);
    await user.click(within(chips).getByRole('button', { name: 'Where is the configuration?' }));
    await waitFor(() => expect(body).toEqual({ repoId: 11, question: 'Where is the configuration?' }));
  });
});

describe('Code Chat start screen (demo)', () => {
  it('uses the plain form with no personal name, and keeps the suggestions as chips', async () => {
    await enterDemo('/chat');
    const h = await heading();
    expect(h).toHaveTextContent(/^What would you like to know about [\w.-]+\?$/);
    expect(h).not.toHaveTextContent(/^Hi /);
    const chips = screen.getByLabelText('Suggested questions');
    expect(chips).toHaveClass('suggestions--chips');
    expect(within(chips).getAllByRole('button').length).toBeGreaterThan(0);
    expect(within(chips).queryByRole('button', { name: 'What does this project do?' })).not.toBeInTheDocument(); // demo keeps its own
  });
});
