import { useCallback, useEffect, useState } from 'react';
import { api, ApiError } from '../api/rest';
import type { ReviewFinding, ReviewLoopView, ReviewRoundView } from '../protocol';
import { Retry, Interrupt } from '../icons';
import { findingLocation, groupByService, REVIEW_FINISHED, sortFindings, stageName } from '../reviewModel';
import type { ReviewLoopSummary } from '../store/store';


/**
 * The review loop's panel on a developer widget (phase 28 proposal 20): the rounds with their findings, and — when the loop
 * waits for the user — the controls: edit/untick a held round's findings and send them, retry a failed PR step, stop.
 * Fetches `GET …/review` on mount and whenever the loop's state (from the journal) changes.
 */
export default function ReviewStrip({ sessionId, summary, onOpenFile, onClose }: {
  sessionId: string;
  summary: ReviewLoopSummary | null;
  onOpenFile?: (path: string, line?: number) => void;
  onClose: () => void;
}) {
  const [loop, setLoop] = useState<ReviewLoopView | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState<string | null>(null);
  // held-round editor: which findings stay, and their (possibly edited) text
  const [keep, setKeep] = useState<Record<string, boolean>>({});
  const [text, setText] = useState<Record<string, string>>({});

  const load = useCallback(() => {
    api.reviewLoop(sessionId).then((v) => { setLoop(v); setError(''); }).catch((e) => setError(e instanceof ApiError ? e.message : String(e)));
  }, [sessionId]);
  useEffect(load, [load, summary?.state, summary?.round]);

  const held = loop?.rounds.find((r) => r.state === 'held') ?? null;
  useEffect(() => {
    if (!held?.heldFindings) return;
    setKeep(Object.fromEntries(held.heldFindings.map((f) => [f.id, true])));
    setText(Object.fromEntries(held.heldFindings.map((f) => [f.id, f.body])));
  }, [held?.round, held?.stage]); // eslint-disable-line react-hooks/exhaustive-deps

  const run = async (name: string, fn: () => Promise<unknown>) => {
    setBusy(name);
    setError('');
    try {
      await fn();
      load();
    } catch (e) {
      setError(e instanceof ApiError ? e.message : String(e));
    } finally {
      setBusy(null);
    }
  };

  const state = loop?.state ?? summary?.state ?? null;
  const finished = state !== null && REVIEW_FINISHED.has(state);
  const sendHeld = () => {
    if (!held?.heldFindings) return;
    const chosen = held.heldFindings.filter((f) => keep[f.id]).map((f) => ({ ...f, body: text[f.id] ?? f.body }));
    void run('release', () => api.reviewRelease(sessionId, held.round, chosen));
  };

  return (
    <div className="rv-strip" onMouseDown={(e) => e.stopPropagation()}>
      <div className="rv-head">
        <span>review loop{state ? ` — ${state.replace(/_/g, ' ')}` : ' — not started'}</span>
        <span className="rv-actions">
          {state === 'awaiting_user' && !held && (
            <button className="with-icon" disabled={busy !== null} onClick={() => void run('retry', () => api.reviewRetry(sessionId))}
                    title="try the failed step again (opens the pull request / asks the bot again)"><Retry />Retry</button>
          )}
          {state && !finished && (
            <button className="with-icon danger" disabled={busy !== null} onClick={() => void run('stop', () => api.reviewStop(sessionId))}
                    title="stop the loop — the reviewer session is closed, nothing else changes"><Interrupt />Stop</button>
          )}
          <button className="icon-btn" onClick={onClose} title="hide the review panel">×</button>
        </span>
      </div>
      {error && <div className="error-text">{error}</div>}
      {loop?.waitingOn && <div className="rv-hint" title="what the review loop is waiting for">waiting on — {loop.waitingOn}</div>}
      {!loop && !error && <div className="rv-empty">loading…</div>}
      {loop && loop.rounds.length === 0 && <div className="rv-empty">no round yet — the agent asks for one with request_review (or use ⋯ → Request review now)</div>}
      {held && held.heldFindings && (
        <div className="rv-held">
          <div className="rv-held-title">Held — {stageName(held.stage)} round {held.round}: choose what the agent gets</div>
          {sortFindings(held.heldFindings).map((f) => (
            <div key={f.id} className="rv-held-row">
              <label className="rv-held-pick">
                <input type="checkbox" checked={!!keep[f.id]} onChange={(e) => setKeep((k) => ({ ...k, [f.id]: e.target.checked }))} />
                <span className={`rv-sev sev-${f.severity}`}>{f.severity}</span>
                <FindingLocation f={f} onOpenFile={onOpenFile} />
              </label>
              <textarea rows={2} value={text[f.id] ?? ''} disabled={!keep[f.id]} onChange={(e) => setText((t) => ({ ...t, [f.id]: e.target.value }))} />
            </div>
          ))}
          <div className="rv-held-actions">
            <button className={`primary${busy === 'release' ? ' pulse' : ''}`} disabled={busy !== null} onClick={sendHeld}
                    title="the agent receives exactly the ticked findings, with your edits">
              Send {Object.values(keep).filter(Boolean).length} to agent
            </button>
            <button disabled={busy !== null} onClick={() => void run('skip', () => api.reviewRelease(sessionId, held.round, []))}
                    title="send nothing and move the loop on">Skip round</button>
          </div>
        </div>
      )}
      {loop?.rounds.filter((r) => r.state !== 'held').map((r) => <RoundRow key={`${r.stage}${r.round}`} r={r} onOpenFile={onOpenFile} />)}
    </div>
  );
}

export function FindingLocation({ f, onOpenFile }: { f: Pick<ReviewFinding, 'path' | 'line'>; onOpenFile?: (path: string, line?: number) => void }) {
  const loc = findingLocation(f);
  if (!loc) return null;
  return f.path && onOpenFile
    ? <button className="rv-loc" onClick={(e) => { e.stopPropagation(); onOpenFile(f.path!, f.line); }} title="open in the Changes panel">{loc}</button>
    : <span className="rv-loc">{loc}</span>;
}

function RoundRow({ r, onOpenFile }: { r: ReviewRoundView; onOpenFile?: (path: string, line?: number) => void }) {
  const [open, setOpen] = useState(r.state === 'failed'); // a failed round's reason is the thing to read
  const count = r.findings?.length ?? 0;
  const verdict = r.verdict ? r.verdict.replace('_', ' ') : r.state;
  return (
    <div className="rv-round">
      <button className="rv-round-head" onClick={() => setOpen((o) => !o)}>
        <span className={`rv-dot state-${r.verdict ?? r.state}`} />
        <span className="rv-round-title">{stageName(r.stage)} · round {r.round}</span>
        <span className="rv-round-meta">{verdict}{count > 0 ? ` · ${count} finding${count === 1 ? '' : 's'}` : ''}</span>
      </button>
      {open && (
        <div className="rv-round-body">
          {r.summary && <div className="rv-summary">{r.summary}</div>}
          {groupByService(sortFindings(r.findings ?? [])).map((g) => (
            <div key={g.service}>
              {g.findings.some((f) => f.service) && <div className="rv-service">{g.service}</div>}
              {g.findings.map((f) => <FindingLine key={f.id} f={f} onOpenFile={onOpenFile} />)}
            </div>
          ))}
          {r.answer && <div className="rv-answer"><b>Developer's answer:</b> {r.answer}</div>}
        </div>
      )}
    </div>
  );
}

export function FindingLine({ f, onOpenFile }: { f: ReviewFinding; onOpenFile?: (path: string, line?: number) => void }) {
  return (
    <div className="rv-finding">
      <span className={`rv-sev sev-${f.severity}`}>{f.severity}</span>
      <span className="rv-id">{f.id}</span>
      {f.service && <span className="rv-svc" title="the service this finding is about">{f.service}</span>}
      {f.skipped && <span className="rv-id" title="you skipped this round — the agent never got it">skipped</span>}
      <FindingLocation f={f} onOpenFile={onOpenFile} />
      <div className="rv-finding-body">{f.body}</div>
    </div>
  );
}
