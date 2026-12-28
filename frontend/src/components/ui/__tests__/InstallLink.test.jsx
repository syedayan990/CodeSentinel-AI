import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';

/** Phase O2: "Install the GitHub App" appears only for GITHUB_APP_NOT_INSTALLED, in App mode, with an https link. */

const info = vi.hoisted(() => ({ value: { authMode: 'app', installUrl: 'https://github.com/apps/codesentinel/installations/new' } }));

vi.mock('../../../services/codesentinelApi', () => ({
  getGitHubAppInfo: vi.fn(() => Promise.resolve(info.value)),
}));

const { InlineError } = await import('../LoadState');
const { resetGitHubAppInfo } = await import('../../../lib/githubAppInfo');

const NOT_INSTALLED = {
  code: 'GITHUB_APP_NOT_INSTALLED',
  message: 'The CodeSentinel GitHub App is not installed for this repository on your account. Install it, then try again.',
};

describe('InlineError install link', () => {
  afterEach(() => resetGitHubAppInfo());

  it('shows the configured install link for a repository without the App', async () => {
    info.value = { authMode: 'app', installUrl: 'https://github.com/apps/codesentinel/installations/new' };
    render(<InlineError error={NOT_INSTALLED} />);
    const link = await screen.findByRole('link', { name: /install the github app/i });
    expect(link).toHaveAttribute('href', 'https://github.com/apps/codesentinel/installations/new');
    expect(link).toHaveAttribute('target', '_blank');
    expect(link.getAttribute('rel')).toContain('noopener');
    expect(screen.getByRole('alert')).toHaveTextContent(/not installed for this repository/);
  });

  it('shows nothing extra in OAuth mode, for another error, or without an https link', async () => {
    info.value = { authMode: 'oauth', installUrl: '' };
    const { unmount } = render(<InlineError error={NOT_INSTALLED} />);
    await waitFor(() => expect(screen.getByRole('alert')).toBeInTheDocument());
    await new Promise((r) => setTimeout(r, 0));
    expect(screen.queryByRole('link', { name: /install the github app/i })).not.toBeInTheDocument();
    unmount();

    resetGitHubAppInfo();
    info.value = { authMode: 'app', installUrl: 'javascript:alert(1)' };
    const second = render(<InlineError error={NOT_INSTALLED} />);
    await new Promise((r) => setTimeout(r, 0));
    expect(screen.queryByRole('link', { name: /install the github app/i })).not.toBeInTheDocument();
    second.unmount();

    render(<InlineError error={{ code: 'GITHUB_NOT_FOUND', message: 'Repository not found.' }} />);
    await new Promise((r) => setTimeout(r, 0));
    expect(screen.queryByRole('link', { name: /install the github app/i })).not.toBeInTheDocument();
  });
});
