import { useState } from 'react';
import { Inbox, MessageSquare, ShieldCheck } from 'lucide-react';
import { useWorkspace } from '../context/WorkspaceContext';
import { useToast } from '../context/ToastContext';
import { ACTION_ICON, ACTION_LABEL, ApprovalDetail, Expiry } from '../components/approvals/ApprovalDetail';
import { Badge, DemoFlag, EmptyState } from '../components/ui/Indicators';
import { LoadState } from '../components/ui/LoadState';
import { Tabs } from '../components/ui/SlidingTabs';
import { timeAgo } from '../lib/format';

const FILTERS = ['PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'ALL'];
const FILTER_LABEL = { PENDING: 'Pending', APPROVED: 'Approved', REJECTED: 'Rejected', EXPIRED: 'Expired', ALL: 'All' };
const EMPTY_TEXT = {
  PENDING: 'When a review drafts a GitHub comment or issue, it appears here for your decision.',
  EXPIRED: 'Proposals nobody decided on within their time limit are listed here.',
};

export default function ApprovalsPage() {
  const {
    isLive,
    approvals,
    approvalFilter: filter,
    setApprovalFilter: setFilter,
    approvalsStatus,
    approvalsError,
    reloadApprovals,
    refreshApproval,
    approvalCounts,
    decideApproval,
  } = useWorkspace();
  const { notify } = useToast();
  // A decision can move a proposal out of the current filter; it leaves the list here too.
  const visible = approvals.filter((a) => filter === 'ALL' || a.status === filter);
  const [selectedId, setSelectedId] = useState(null);
  const selected = visible.find((a) => a.id === selectedId) ?? visible[0];

  const decide = async (approval, decision, options) => {
    const result = await decideApproval(approval.id, decision, options);
    if (result.ok) {
      if (!isLive) {
        notify(
          decision === 'APPROVE'
            ? { tone: 'success', title: 'Approved in this demo', body: 'Nothing was posted to GitHub. With a live backend, approval is what allows posting.' }
            : { tone: 'info', title: 'Proposal rejected', body: 'Nothing was posted. Recorded in this browser tab only.' },
        );
      } else if (result.alreadyDecided) {
        notify({ tone: 'info', title: 'Already decided', body: `This proposal was already ${String(result.approval?.status ?? '').toLowerCase()}. Nothing changed.` });
      } else if (decision === 'APPROVE') {
        notify({ tone: 'success', title: 'Approved', body: `The outbox will post it to ${approval.repoFullName}. Its status is shown in the Approved list.` });
      } else {
        notify({ tone: 'info', title: 'Proposal rejected', body: 'Nothing was posted. The decision is recorded on CodeSentinel.' });
      }
      return result;
    }
    if (result.error && !['RISK_ACKNOWLEDGEMENT_REQUIRED', 'SCOPE_UPGRADE_REQUIRED'].includes(result.error.code)) {
      notify({ tone: 'error', title: 'Decision not recorded', body: result.error.message });
    } else if (result.error?.code === 'RISK_ACKNOWLEDGEMENT_REQUIRED') {
      notify({ tone: 'warn', title: 'Acknowledgement needed', body: 'Review the content checks, confirm you accept the risks, then approve again.' });
    }
    return result;
  };

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1 className="page-title">Approvals</h1>
          <p className="page-lede">
            The review agent can only propose. Each comment or issue it drafts waits here, and nothing reaches GitHub unless a person approves it.
          </p>
        </div>
        {isLive ? (
          <Badge tone="ok" dot title="Read from the CodeSentinel API. Approving here can post to GitHub.">
            Live
          </Badge>
        ) : (
          <DemoFlag />
        )}
      </div>

      <div className="mb-5">
        <Tabs
          label="Filter proposals"
          value={filter}
          onChange={(f) => {
            setFilter(f);
            setSelectedId(null);
          }}
          items={FILTERS.map((f) => ({ key: f, label: FILTER_LABEL[f], count: approvalCounts[f] }))}
        />
      </div>

      {approvalsStatus !== 'ready' ? (
        <div className="panel">
          <LoadState status={approvalsStatus} error={approvalsError} onRetry={reloadApprovals} what="proposals" />
        </div>
      ) : visible.length === 0 ? (
        <div className="panel">
          <EmptyState icon={filter === 'PENDING' ? ShieldCheck : Inbox} title={filter === 'PENDING' ? 'Nothing waiting for you' : 'No proposals here'}>
            {EMPTY_TEXT[filter] ?? 'Decided proposals will be listed here.'}
          </EmptyState>
        </div>
      ) : (
        <div className="approvals">
          <div className="approval-list stagger" role="listbox" aria-label="Proposals">
            {visible.map((a, i) => {
              const Icon = ACTION_ICON[a.actionType] ?? MessageSquare;
              return (
                <button
                  key={a.id}
                  type="button"
                  role="option"
                  aria-selected={selected?.id === a.id}
                  className={`approval-item${selected?.id === a.id ? ' is-selected' : ''}`}
                  style={{ '--i': i }}
                  onClick={() => setSelectedId(a.id)}
                >
                  <div className="flex items-center gap-2 text-xs text-ink-3">
                    <Icon size={13} />
                    {ACTION_LABEL[a.actionType] ?? a.actionType}
                    {a.requiresRiskAcknowledgement && a.status === 'PENDING' && (
                      <Badge tone="danger" className="ml-auto">
                        Needs care
                      </Badge>
                    )}
                  </div>
                  <div className="approval-item-title">{a.title}</div>
                  <div className="approval-item-meta">
                    <span className="mono truncate">
                      {(a.repoFullName ?? '').split('/')[1] ?? a.repoFullName}
                      {a.prNumber ? ` #${a.prNumber}` : ''}
                    </span>
                    {a.status === 'PENDING' ? <Expiry approval={a} /> : <span>{timeAgo(a.decidedAt ?? a.expiresAt)}</span>}
                  </div>
                </button>
              );
            })}
          </div>
          {selected && <ApprovalDetail approval={selected} onDecide={decide} isLive={isLive} onRefresh={refreshApproval} />}
        </div>
      )}
      {isLive && approvalsStatus === 'ready' && visible.length >= 50 && (
        <p className="mt-3 text-xs text-ink-3">CodeSentinel returns at most 50 proposals per list, so older ones may not be shown.</p>
      )}
    </div>
  );
}
