import { createContext, useContext } from 'react';

/*
 * One interface, two implementations: context/DemoWorkspace.jsx (sample data, simulated in this tab)
 * and context/LiveWorkspace.jsx (the CodeSentinel API). Pages only use this shape:
 *
 *   isLive
 *   repos, reposStatus ('loading' | 'ready' | 'error'), reposError, reloadRepos()
 *   selectedRepo (null when there is none), setSelectedRepoId(id)
 *   indexingRepoIds: Set of repo ids with an index request in flight
 *   startIndexing(repo)            -> Promise<{ok, job?, error?}>
 *   connectRepo(fullName)          -> Promise<{ok, repo?, error?}>
 *   loadGitHubRepos(page, options) -> Promise<GitHubRepo[]>
 *   approvals (for approvalFilter), approvalFilter, setApprovalFilter(filter)
 *   approvalsStatus, approvalsError, reloadApprovals(), refreshApproval(id)
 *   approvalCounts {PENDING?, APPROVED?, REJECTED?, EXPIRED?, ALL?}  (unknown counts are absent)
 *   pendingApprovals (number, or null while unknown)
 *   decideApproval(id, decision, {acknowledgeRisks}) -> Promise<{ok, approval?, alreadyDecided?, error?}>
 *   notifications, notificationsAvailable, markNotificationsRead()
 */
export const WorkspaceContext = createContext(null);

export function useWorkspace() {
  return useContext(WorkspaceContext);
}
