import { useState } from 'react';
import { Modal } from '../ui/Modal';
import { Button } from '../ui/Button';
import { InlineError } from '../ui/LoadState';

/**
 * Phase K: confirms DELETE /api/repos/{id}. Disconnecting removes CodeSentinel's index of the repository (chunks,
 * symbols, cached answers, index jobs); agent runs, approvals and the audit log are kept. Nothing on GitHub changes.
 */
export function DisconnectRepoModal({ repo, onClose, onDisconnect, isLive }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const open = Boolean(repo);

  const close = () => {
    if (busy) return;
    setError(null);
    onClose();
  };

  const confirm = async () => {
    setBusy(true);
    setError(null);
    const result = await onDisconnect(repo);
    setBusy(false);
    if (result?.ok) {
      onClose(repo);
    } else if (result?.error) {
      setError(result.error);
    }
  };

  return (
    <Modal
      open={open}
      onClose={close}
      title={repo ? `Disconnect ${repo.fullName}?` : 'Disconnect repository'}
      description={
        isLive
          ? 'CodeSentinel deletes its index of this repository and its cached answers. Agent runs, approvals and the audit log are kept. Nothing on GitHub is changed. You can connect and index it again later.'
          : 'Removes it from this demo workspace only.'
      }
      footer={
        <>
          <Button onClick={close} disabled={busy}>
            Cancel
          </Button>
          <Button variant="danger" onClick={confirm} loading={busy}>
            Disconnect{repo ? ` ${repo.fullName.split('/')[1]}` : ''}
          </Button>
        </>
      }
    >
      {error && <InlineError error={error} />}
    </Modal>
  );
}
