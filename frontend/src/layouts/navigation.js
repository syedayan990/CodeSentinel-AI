import { Activity, FolderGit2, GitPullRequest, LayoutGrid, MessageSquareCode, Settings, ShieldCheck } from 'lucide-react';

/* `repoScoped` pages show the selected repository in the header. */
export const NAV_SECTIONS = [
  {
    label: 'Workspace',
    items: [
      { to: '/', label: 'Overview', icon: LayoutGrid, end: true },
      { to: '/repositories', label: 'Repositories', icon: FolderGit2 },
    ],
  },
  {
    label: 'Intelligence',
    items: [
      { to: '/chat', label: 'Code Chat', icon: MessageSquareCode, repoScoped: true },
      { to: '/review', label: 'PR Review', icon: GitPullRequest, repoScoped: true },
      { to: '/approvals', label: 'Approvals', icon: ShieldCheck, badge: 'pendingApprovals' },
    ],
  },
  {
    label: 'System',
    items: [
      { to: '/observability', label: 'Observability', icon: Activity },
      { to: '/settings', label: 'Settings', icon: Settings },
    ],
  },
];

export const NAV_ITEMS = NAV_SECTIONS.flatMap((s) => s.items.map((item) => ({ ...item, section: s.label })));

export function findNavItem(pathname) {
  return NAV_ITEMS.find((item) => (item.end ? pathname === item.to : pathname.startsWith(item.to))) ?? null;
}
