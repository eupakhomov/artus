import { useCallback, useEffect, useState } from 'react';
import { api, ApiError } from '../api/rest';
import type { AutoStatus } from '../protocol';
import { chipTone, killSwitchTitle } from '../autoModel';

const POLL_MS = 15_000;

/**
 * Topbar chip for auto mode (phase 29): visible while the mode is not off, doubles as the kill switch — click, confirm, and polling, triage
 * and launches stop at the next tick (nothing already running is touched). Turning it back on is a Settings choice, never one click.
 */
export default function AutoModeChip() {
  const [status, setStatus] = useState<AutoStatus | null>(null);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const load = useCallback(() => {
    api.autoStatus().then(setStatus).catch(() => setStatus(null)); // a backend without auto mode, or the demo build: no chip
  }, []);

  useEffect(() => {
    load();
    const timer = setInterval(load, POLL_MS);
    return () => clearInterval(timer);
  }, [load]);

  if (!status || status.mode === 'off') return null;

  const switchOff = () => {
    setBusy(true);
    setError('');
    api.saveAutoSettings({ mode: 'off' })
      .then(() => { setConfirming(false); load(); })
      .catch((e) => setError(e instanceof ApiError ? e.message : String(e)))
      .finally(() => setBusy(false));
  };

  if (confirming) {
    return (
      <span className="auto-chip-confirm" style={{ display: 'inline-flex', gap: 6, alignItems: 'center' }}>
        <span className="chip rv-attention" title={error || undefined}>{error ? 'could not switch off' : `switch auto mode off?`}</span>
        <button className={`danger${busy ? ' pulse' : ''}`} disabled={busy} onClick={switchOff}
                title="stops polling, triage and launches at the next tick; running sessions are not touched">Switch off</button>
        <button disabled={busy} onClick={() => { setConfirming(false); setError(''); }}>Keep</button>
      </span>
    );
  }

  return (
    <button className={`chip rv-${chipTone(status)}`} title={killSwitchTitle(status)} onClick={() => setConfirming(true)}>
      auto: {status.mode}{status.paused ? ' · paused' : ''}
    </button>
  );
}
