import { useState } from 'react';
import { Check, CircleAlert, ExternalLink, Hourglass, KeyRound, MessageSquare, RotateCcw, ShieldAlert, SquarePen, X } from 'lucide-react';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Indicators';
import { Modal } from '../ui/Modal';
import { useNow } from '../../hooks/useNow';
import { dateTime, remaining, timeAgo } from '../../lib/format';
import { EXECUTION_TEXT, RISK_FLAG_TEXT, TAINT_TEXT } from '../../lib/labels';
import { resolveBackendUrl, safeExternalUrl } from '../../lib/links';

export const ACTION_LABEL = { COMMENT_ON_PR: 'Comment on pull request', CREATE_ISSUE: 'Create issue' };
export const ACTION_ICON = { COMMENT_ON_PR: MessageSquare, CREATE_ISSUE: SquarePen };
const STATUS_TONE = { PENDING: 'warn', APPROVED: 'ok', REJECTED: 'danger', EXPIRED: undefined };

export function Expiry({ approval }) {
  const now = useNow(1000);
  if (approval.status !== 'PENDING') return null;
  const left = new Date(approval.expiresAt).getTime() - now;
  return (
    <span className={`inline-flex items-center gap-1 ${left < 3_600_000 ? 'text-warn' : ''}`} title={`Expires ${dateTime(approval.expiresAt)}`}>
      <Hourglass size={12} aria-hidden="true" />
      <span className="mono tabular">{remaining(left)}</span>
    </span>
  );
}

function Target({ approval }) {
  return approval.actionType === 'COMMENT_ON_PR' ? (
    <>
      Pull request <span className="mono">#{approval.prNumber}</span>
    </>
  ) : (
    'A new issue'
  );
}

function RiskList({ taintLabels = [], riskFlags = [] }) {
  return (
    <div className="flex flex-wrap gap-1.5">
      {taintLabels.map((t) => (
        <Badge key={`t-${t}`} tone={t === 'INJECTION_SUSPECTED' ? 'warn' : undefined} title={t}>
          {TAINT_TEXT[t] ?? t}
        </Badge>
      ))}
      {riskFlags.map((f) => (
        <Badge key={`f-${f}`} tone="danger" title={f}>
          {RISK_FLAG_TEXT[f] ?? f}
        </Badge>
      ))}
    </div>
  );
}

function ConfirmDialog({ approval, decision, isLive, busy, risks, onCancel, onConfirm }) {
  const approve = decision === 'APPROVE';
  const kind = approval.actionType === 'COMMENT_ON_PR' ? 'comment' : 'issue';
  const title = approve ? (isLive ? `Approve and post this ${kind} to GitHub?` : 'Approve and allow posting?') : 'Reject this proposal?';
  const description = approve
    ? isLive
      ? `Approving lets CodeSentinel post this ${kind} to ${approval.repoFullName} with your GitHub connection. It is sent by the server's outbox shortly after you confirm, and cannot be undone from here.`
      : `CodeSentinel will post this ${kind} to ${approval.repoFullName} using your GitHub connection. This cannot be undone from here.`
    : 'Nothing is posted. The proposal is closed and kept for the audit trail.';

  return (
    <Modal
      open={Boolean(decision)}
      onClose={busy ? () => {} : onCancel}
      title={title}
      description={description}
      footer={
        <>
          <Button onClick={onCancel} disabled={busy}>
            Cancel
          </Button>
          <Button variant={approve ? 'approve' : 'danger'} onClick={onConfirm} loading={busy}>
            {approve ? <Check size={15} /> : <X size={15} />} {approve ? (isLive ? 'Approve and post' : 'Approve') : 'Reject'}
          </Button>
        </>
      }
    >
      <dl className="kv">
        <dt>Action</dt>
        <dd>{ACTION_LABEL[approval.actionType] ?? approval.actionType}</dd>
        <dt>Repository</dt>
        <dd className="mono">{approval.repoFullName}</dd>
        <dt>Target</dt>
        <dd>
          <Target approval={approval} />
        </dd>
        <dt>Title</dt>
        <dd>{approval.title}</dd>
        {approval.payloadSha256 && (
          <>
            <dt>Payload hash</dt>
            <dd className="mono text-ink-3">{approval.payloadSha256.slice(0, 16)}…</dd>
          </>
        )}
      </dl>
      {approve && risks && (
        <div className="mt-4 flex flex-col gap-2">
          <div className="finding-label">You acknowledged these risks</div>
          <RiskList {...risks} />
        </div>
      )}
      {isLive ? (
        approve && (
          <div className="gate mt-4 text-[13px]">
            <ShieldAlert size={16} className="text-warn flex-none mt-0.5" />
            <span className="text-ink-2">This is a real action on GitHub, not a preview. Only the exact draft shown (matching the payload hash) is posted.</span>
          </div>
        )
      ) : (
        <div className="gate mt-4 text-[13px]">
          <CircleAlert size={16} className="text-warn flex-none mt-0.5" />
          <span className="text-ink-2">This is a demo. Your decision is recorded in this browser tab only and nothing is sent to GitHub.</span>
        </div>
      )}
    </Modal>
  );
}

function ExecutionStatus({ approval, isLive, onRefresh }) {
  const [refreshing, setRefreshing] = useState(false);
  if (approval.demoDecision || !isLive) {
    return <span className="text-ink-2">Approved in this demo. Nothing was posted to GitHub.</span>;
  }
  const execution = approval.execution;
  const link = safeExternalUrl(execution?.externalUrl);
  const refresh = async () => {
    setRefreshing(true);
    await onRefresh?.(approval.id);
    setRefreshing(false);
  };
  return (
    <div className="flex flex-col gap-1.5 min-w-0">
      <span className="text-ink-2">
        {!execution ? (
          'Approved. Waiting for the outbox to pick it up.'
        ) : execution.status === 'DONE' ? (
          <>
            {EXECUTION_TEXT.DONE}
            {execution.completedAt ? ` ${timeAgo(execution.completedAt)}` : ''}.{' '}
            {link && (
              <a href={link} target="_blank" rel="noreferrer noopener" className="inline-flex items-center gap-1">
                View on GitHub <ExternalLink size={12} />
              </a>
            )}
          </>
        ) : (
          <>
            {EXECUTION_TEXT[execution.status] ?? execution.status}
            {execution.attempts ? ` · attempt ${execution.attempts}` : ''}
            {execution.lastErrorCode ? <span className="mono text-ink-3"> · {execution.lastErrorCode}</span> : null}
          </>
        )}
      </span>
      {execution?.status !== 'DONE' && execution?.status !== 'FAILED' && (
        <span>
          <Button variant="ghost" size="sm" onClick={refresh} loading={refreshing}>
            <RotateCcw size={13} /> Check status
          </Button>
        </span>
      )}
    </div>
  );
}

export function ApprovalDetail({ approval, onDecide, isLive = false, onRefresh }) {
  const [acknowledged, setAcknowledged] = useState(false);
  const [decision, setDecision] = useState(null);
  const [busy, setBusy] = useState(false);
  const [serverRisk, setServerRisk] = useState(null); // from a 409 RISK_ACKNOWLEDGEMENT_REQUIRED
  const [scope, setScope] = useState(null); // from a 409 SCOPE_UPGRADE_REQUIRED
  const [lastId, setLastId] = useState(approval.id);
  const Icon = ACTION_ICON[approval.actionType] ?? SquarePen;
  const pending = approval.status === 'PENDING';
  const needsAck = pending && (approval.requiresRiskAcknowledgement || Boolean(serverRisk));
  const taintLabels = serverRisk?.taintLabels?.length ? serverRisk.taintLabels : (approval.taintLabels ?? []);
  const riskFlags = serverRisk?.riskFlags?.length ? serverRisk.riskFlags : (approval.riskFlags ?? []);

  if (approval.id !== lastId) {
    setLastId(approval.id);
    setAcknowledged(false);
    setServerRisk(null);
    setScope(null);
    setDecision(null);
  }

  const confirm = async () => {
    if (busy || !decision) return;
    setBusy(true);
    const result = await onDecide(approval, decision, { acknowledgeRisks: decision === 'APPROVE' && needsAck && acknowledged });
    setBusy(false);
    setDecision(null);
    if (result?.ok || !result?.error) return;
    if (result.error.code === 'RISK_ACKNOWLEDGEMENT_REQUIRED') {
      setServerRisk({ taintLabels: result.error.taintLabels ?? [], riskFlags: result.error.riskFlags ?? [] });
      setAcknowledged(false);
    } else if (result.error.code === 'SCOPE_UPGRADE_REQUIRED') {
      setScope({ requiredScope: result.error.requiredScope, upgradeUrl: resolveBackendUrl(result.error.upgradeUrl), message: result.error.message });
    }
  };

  return (
    <section className="panel enter-rise" key={approval.id} aria-label="Proposal">
      <div className="panel-head items-start">
        <div className="flex gap-3 min-w-0">
          <span className="run-pr" style={{ background: 'var(--accent-soft)', color: 'var(--blue-300)' }}>
            <Icon size={18} />
          </span>
          <div className="min-w-0">
            <div className="text-xs text-ink-3">{ACTION_LABEL[approval.actionType] ?? approval.actionType}</div>
            <h2 className="text-[15px] font-semibold mt-0.5">{approval.title}</h2>
          </div>
        </div>
        <Badge tone={STATUS_TONE[approval.status]} dot>
          {approval.status.charAt(0) + approval.status.slice(1).toLowerCase()}
        </Badge>
      </div>

      <div className="panel-body flex flex-col gap-5">
        <dl className="kv">
          <dt>Repository</dt>
          <dd className="mono">{approval.repoFullName}</dd>
          <dt>Target</dt>
          <dd>
            <Target approval={approval} />
          </dd>
          <dt>Proposed</dt>
          <dd>
            {timeAgo(approval.createdAt)} by the review agent{approval.runId ? (
              <>
                {' '}(run <span className="mono">{String(approval.runId).slice(0, 8)}</span>)
              </>
            ) : null}
          </dd>
          {pending ? (
            <>
              <dt>Expires</dt>
              <dd>
                <Expiry approval={approval} /> <span className="text-ink-3">· {dateTime(approval.expiresAt)}</span>
              </dd>
            </>
          ) : approval.status === 'EXPIRED' ? (
            <>
              <dt>Expired</dt>
              <dd>{dateTime(approval.expiresAt)}</dd>
            </>
          ) : (
            <>
              <dt>Decided</dt>
              <dd>{approval.decidedAt ? dateTime(approval.decidedAt) : 'Not decided'}</dd>
            </>
          )}
          {approval.payloadSha256 && (
            <>
              <dt>Payload hash</dt>
              <dd className="mono text-ink-3" title="SHA-256 of the exact text that would be posted. Approval applies to this version only.">
                {approval.payloadSha256.slice(0, 16)}…
              </dd>
            </>
          )}
        </dl>

        <div className="draft">
          <div className="draft-head">
            <span>Draft · not posted</span>
            <span className="mono">{approval.actionType === 'COMMENT_ON_PR' ? `#${approval.prNumber}` : 'new issue'}</span>
          </div>
          <div className="draft-title">{approval.title}</div>
          <div className="draft-body">{approval.body}</div>
        </div>

        <div className="flex flex-col gap-2">
          <div className="finding-label">Content checks</div>
          <div className="flex flex-wrap gap-1.5">
            <RiskList taintLabels={taintLabels} riskFlags={riskFlags} />
            {!riskFlags.length && <Badge tone="ok">No risky content found</Badge>}
          </div>
        </div>

        {approval.status === 'APPROVED' && (
          <div className="gate gate--info text-[13px]">
            <Check size={16} className="text-ok flex-none mt-0.5" />
            <ExecutionStatus approval={approval} isLive={isLive} onRefresh={onRefresh} />
          </div>
        )}
        {approval.status === 'REJECTED' && <p className="text-[13px] text-ink-3">Rejected. Nothing was posted.</p>}
        {approval.status === 'EXPIRED' && <p className="text-[13px] text-ink-3">Expired before anyone decided. Nothing was posted.</p>}

        {pending && scope && (
          <div className="gate" role="alert">
            <KeyRound size={18} className="text-warn flex-none mt-0.5" />
            <div className="flex flex-col gap-2 text-[13px] text-ink-2">
              <p>
                {scope.message} Posting needs the GitHub permission <span className="mono text-ink">{scope.requiredScope ?? 'unknown'}</span>, which
                your sign-in has not granted. Nothing was approved or posted.
              </p>
              <p className="text-ink-3">
                Granting it takes you through GitHub sign-in again, asking for that permission, and brings you straight back to
                CodeSentinel. Then open this proposal and approve again.
              </p>
              {scope.upgradeUrl ? (
                <span>
                  <a href={scope.upgradeUrl} rel="noreferrer" className="btn btn--sm">
                    <KeyRound size={13} /> Grant {scope.requiredScope ?? 'permission'} on GitHub <ExternalLink size={12} />
                  </a>
                </span>
              ) : (
                <span className="text-ink-3">The server did not provide a usable upgrade link.</span>
              )}
            </div>
          </div>
        )}

        {pending && (
          <>
            {needsAck && (
              <div className="gate">
                <ShieldAlert size={18} className="text-warn flex-none mt-0.5" />
                <div className="flex flex-col gap-3">
                  <p className="text-[13px] text-ink-2">
                    {serverRisk
                      ? 'CodeSentinel refused to approve without an explicit acknowledgement. '
                      : ''}
                    This draft was written from repository content that contained instruction-like text, and it includes content that is risky
                    to post. Read the draft above and the content checks before approving.
                  </p>
                  {serverRisk && <RiskList taintLabels={taintLabels} riskFlags={riskFlags} />}
                  <label className="check text-[13px]">
                    <input type="checkbox" checked={acknowledged} onChange={(e) => setAcknowledged(e.target.checked)} />
                    I have read the draft and accept these risks
                  </label>
                </div>
              </div>
            )}
            <div className="flex flex-wrap items-center justify-end gap-2 pt-1">
              <span className="mr-auto text-xs text-ink-3">
                {isLive ? 'Approving posts this to GitHub. Nothing is posted without your approval.' : 'Nothing is posted to GitHub without your approval.'}
              </span>
              <Button variant="danger" onClick={() => setDecision('REJECT')} disabled={busy}>
                <X size={15} /> Reject
              </Button>
              <Button
                variant="approve"
                onClick={() => setDecision('APPROVE')}
                disabled={busy || (needsAck && !acknowledged)}
                title={needsAck && !acknowledged ? 'Acknowledge the risks first' : undefined}
              >
                <Check size={15} /> Approve
              </Button>
            </div>
          </>
        )}
      </div>

      <ConfirmDialog
        approval={approval}
        decision={decision}
        isLive={isLive}
        busy={busy}
        risks={needsAck && acknowledged ? { taintLabels, riskFlags } : null}
        onCancel={() => setDecision(null)}
        onConfirm={confirm}
      />
    </section>
  );
}
