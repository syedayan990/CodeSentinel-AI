import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '../../../test/server';
import { signIn } from '../../../test/renderApp';
import { Progress } from '../Indicators';

/** Phase L3: a bar at 0 is empty; a tiny non-zero value keeps a minimal visible sliver; aria-valuenow is the value. */

const fill = (bar) => bar.querySelector('.progress-fill').style.width;

describe('Progress', () => {
  it('0 and no value render an empty bar, announced as 0', () => {
    render(<Progress value={0} label="zero" />);
    render(<Progress value={null} label="none" />);
    for (const name of ['zero', 'none']) {
      const bar = screen.getByRole('progressbar', { name });
      expect(fill(bar)).toBe('0%');
      expect(bar).toHaveAttribute('aria-valuenow', '0');
    }
  });

  it('a tiny non-zero value shows a minimal sliver and is not announced as 0', () => {
    render(<Progress value={0.02} label="tiny" />);
    const bar = screen.getByRole('progressbar', { name: 'tiny' });
    expect(fill(bar)).toBe('2%');
    expect(bar).toHaveAttribute('aria-valuenow', '0');
    render(<Progress value={0.4} label="small" />);
    expect(screen.getByRole('progressbar', { name: 'small' })).toHaveAttribute('aria-valuenow', '0.4');
  });

  it('normal values are unchanged and clamped to 0..100', () => {
    render(<Progress value={40} label="forty" />);
    render(<Progress value={250} label="over" />);
    render(<Progress value={-5} label="under" />);
    expect(fill(screen.getByRole('progressbar', { name: 'forty' }))).toBe('40%');
    expect(screen.getByRole('progressbar', { name: 'forty' })).toHaveAttribute('aria-valuenow', '40');
    expect(fill(screen.getByRole('progressbar', { name: 'over' }))).toBe('100%');
    expect(screen.getByRole('progressbar', { name: 'over' })).toHaveAttribute('aria-valuenow', '100');
    expect(fill(screen.getByRole('progressbar', { name: 'under' }))).toBe('0%');
    expect(screen.getByRole('progressbar', { name: 'under' })).toHaveAttribute('aria-valuenow', '0');
  });

  it('an indeterminate bar has no aria-valuenow', () => {
    render(<Progress indeterminate label="busy" />);
    expect(screen.getByRole('progressbar', { name: 'busy' })).not.toHaveAttribute('aria-valuenow');
  });
});

describe('Settings -> Usage bars', () => {
  it('a budget at 0 is an empty bar; a tiny usage is a visible sliver', async () => {
    server.use(
      http.get('/api/repos', () => HttpResponse.json([])),
      http.get('/api/approvals', () => HttpResponse.json([])),
      http.get('/api/me/usage', () =>
        HttpResponse.json({
          chat: { used: 0, limit: 600000, resetsAt: '2026-12-29T00:00:00Z' },
          indexing: { used: 100, limit: 2000000, resetsAt: '2026-12-29T00:00:00Z' },
          chatRequests: { limit: 20, remaining: 20, resetsInSeconds: 60 },
          indexRequests: { limit: 5, remaining: 5, resetsInSeconds: 3600 },
        }),
      ),
    );
    const { user } = await signIn({ route: '/settings' });
    await user.click(await screen.findByRole('tab', { name: /^usage$/i }));
    const chat = await screen.findByRole('progressbar', { name: 'Chat used today' });
    expect(fill(chat)).toBe('0%');
    expect(chat).toHaveAttribute('aria-valuenow', '0');
    const indexing = screen.getByRole('progressbar', { name: 'Indexing used today' });
    expect(fill(indexing)).toBe('2%');                       // 100 of 2,000,000 = 0.005 %
    expect(indexing).toHaveAttribute('aria-valuenow', '0');
  });
});
