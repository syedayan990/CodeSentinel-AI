import { ago } from './time';

// DEMO DATA: recent engineering activity across the workspace.
export const DEMO_ACTIVITY = [
  { id: 'a1', kind: 'review', at: ago.minutes(14), repo: 'harbor-labs/payments-gateway', text: 'Review of PR #214 finished with 1 critical and 1 high finding', to: '/review' },
  { id: 'a2', kind: 'approval', at: ago.minutes(14), repo: 'harbor-labs/payments-gateway', text: '2 proposed GitHub actions are waiting for your approval', to: '/approvals' },
  { id: 'a3', kind: 'index', at: ago.minutes(36), repo: 'harbor-labs/payments-gateway', text: 'Incremental index from a push webhook: 9 files changed, 2 removed', to: '/repositories' },
  { id: 'a4', kind: 'index', at: ago.minutes(3), repo: 'harbor-labs/notification-hub', text: 'Full index started (196 files)', to: '/repositories' },
  { id: 'a5', kind: 'chat', at: ago.hours(2), repo: 'harbor-labs/ledger-service', text: '14 questions answered, 5 from cache', to: '/chat' },
  { id: 'a6', kind: 'approval', at: ago.hours(19), repo: 'harbor-labs/ledger-service', text: 'You approved a comment on PR #88; it was posted to GitHub', to: '/approvals' },
  { id: 'a7', kind: 'error', at: ago.days(3), repo: 'harbor-labs/legacy-billing', text: 'Indexing failed: GitHub returned 403 for the repository tree', to: '/repositories' },
];

export const DEMO_NOTIFICATIONS = [
  { id: 'n1', tone: 'warn', title: '2 actions need your approval', body: 'payments-gateway · PR #214', at: ago.minutes(14), to: '/approvals' },
  { id: 'n2', tone: 'ok', title: 'Indexing finished', body: 'payments-gateway · 412 files', at: ago.minutes(36), to: '/repositories' },
  { id: 'n3', tone: 'danger', title: 'Indexing failed', body: 'legacy-billing · reconnect GitHub', at: ago.days(3), to: '/repositories' },
];
