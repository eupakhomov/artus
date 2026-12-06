import { useState } from 'react';
import { api, ApiError } from '../api/rest';
import type { SessionType } from '../protocol';
import { useBackdropDismiss } from '../hooks/useBackdropDismiss';

export default function CloseDialog({
  sessionId,
  sessionType,
  openChildren = 0,
  onClosed,
  onCancel,
}: {
  sessionId: string;
  sessionType: SessionType;
  /** an aggregate's children that are still open — enables the "close them too" option */
  openChildren?: number;
  onClosed: () => void;
  onCancel: () => void;
}) {
  // closing an aggregate removes nothing of the children's work: only clean worktrees are closed, the rest stay open
  // (a child with uncommitted changes stays open and says so in its own transcript — this dialog is gone by then,
  // because the aggregate's widget unmounts as soon as the aggregate is closed)
  const [closeChildren, setCloseChildren] = useState(true);
  const [dirtyFiles, setDirtyFiles] = useState<string[] | null>(null);
  const [commitMessage, setCommitMessage] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  const close = async (dirty: string) => {
    setError('');
    setBusy(true);
    try {
      await api.closeSession(sessionId, dirty, dirty === 'commit' ? commitMessage : undefined,
        sessionType === 'aggregate' && openChildren > 0 && closeChildren);
      onClosed();
    } catch (e) {
      if (e instanceof ApiError && e.status === 409 && Array.isArray(e.body?.['dirtyFiles'])) {
        setDirtyFiles(e.body['dirtyFiles'] as string[]);
      } else {
        setError(e instanceof Error ? e.message : String(e));
      }
    } finally {
      setBusy(false);
    }
  };

  const backdropDismiss = useBackdropDismiss(onCancel);

  return (
    <div className="modal-backdrop" {...backdropDismiss}>
      <div className="modal" onClick={(e) => e.stopPropagation()}>
        <h2>Close session</h2>
        {dirtyFiles === null ? (
          <>
            <p style={{ color: 'var(--muted)' }}>
              {sessionType === 'aggregate'
                ? 'Ends the aggregate session. It has no worktree of its own, so there is nothing to commit or discard here.'
                : 'Ends the agent session and removes the worktree. Uncommitted changes will be detected first.'}
            </p>
            {sessionType === 'aggregate' && openChildren > 0 && (
              <label style={{ display: 'flex', alignItems: 'center', gap: 6, margin: '6px 0' }}>
                <input type="checkbox" checked={closeChildren} onChange={(e) => setCloseChildren(e.target.checked)} />
                Also close its {openChildren} open child session{openChildren === 1 ? '' : 's'} — only those without uncommitted changes; the rest stay open
              </label>
            )}
            {error && <div className="error-text">{error}</div>}
            <div className="actions">
              <button onClick={onCancel}>Cancel</button>
              <button className="danger" disabled={busy} onClick={() => void close('fail')}>Close session</button>
            </div>
          </>
        ) : (
          <>
            <p>The worktree has uncommitted changes:</p>
            <pre style={{ background: 'var(--panel2)', padding: 10, borderRadius: 6, maxHeight: 180, overflow: 'auto' }}>
              {dirtyFiles.join('\n')}
            </pre>
            {sessionType !== 'review' && (
              <div className="form-grid">
                <label>Commit message</label>
                <input
                  value={commitMessage}
                  onChange={(e) => setCommitMessage(e.target.value)}
                  placeholder="used by Commit & close"
                />
              </div>
            )}
            {error && <div className="error-text">{error}</div>}
            <div className="actions">
              <button onClick={onCancel}>Cancel</button>
              {sessionType !== 'review' && (
                <button className="primary" disabled={busy} onClick={() => void close('commit')}>Commit &amp; close</button>
              )}
              <button
                className={sessionType === 'review' ? 'primary' : undefined}
                disabled={busy}
                onClick={() => void close('stash')}
              >
                Stash &amp; close
              </button>
              <button
                className="danger"
                disabled={busy}
                onClick={() => {
                  if (confirm('Discard ALL uncommitted changes in this worktree? This cannot be undone.')) {
                    void close('discard');
                  }
                }}
              >
                Discard &amp; close
              </button>
            </div>
          </>
        )}
      </div>
    </div>
  );
}
