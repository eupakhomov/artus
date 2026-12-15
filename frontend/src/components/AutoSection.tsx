import { useCallback, useEffect, useState } from 'react';
import { api, ApiError } from '../api/rest';
import { Refresh } from '../icons';
import type { AutoStatus, TicketTriage } from '../protocol';
import { actionsEnabled, canPostQuestions, canRetriage, canSkip, canStart, canStartAnyway, hasHistory, questionsPosted, statusLine, triageChip } from '../autoModel';

const POLL_MS = 10_000;

/**
 * The ticket board's Auto section (phase 29 gate S): what auto mode has picked up and what the router decided. Shown while the mode is not
 * off or rows exist. Its tickets need not be assigned to you, so it is its own table, not a column of the assigned list.
 */
export default function AutoSection() {
  const [status, setStatus] = useState<AutoStatus | null>(null);
  const [rows, setRows] = useState<TicketTriage[]>([]);
  const [open, setOpen] = useState<string | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  const load = useCallback(() => {
    // the demo build and a backend without auto mode answer with an error: the section simply stays away
    Promise.all([api.autoStatus(), api.autoTriage()])
      .then(([s, r]) => { setStatus(s); setRows(r); })
      .catch(() => undefined);
  }, []);

  useEffect(() => {
    load();
    const timer = setInterval(load, POLL_MS);
    return () => clearInterval(timer);
  }, [load]);

  const act = (fn: () => Promise<unknown>) => {
    setBusy(true);
    setError('');
    void fn().catch((e) => setError(e instanceof ApiError ? e.message : String(e))).finally(() => { setBusy(false); load(); });
  };

  if (!status || (status.mode === 'off' && rows.length === 0)) return null;

  return (
    <div className="tb-auto">
      <div className="tb-auto-head">
        <strong>Auto mode</strong>
        <span className={`chip ${status.paused ? 'rv-attention' : status.mode === 'off' ? '' : 'rv-active'}`}>{status.mode}</span>
        <span className="rv-hint" title={status.problems.join('\n')}>{statusLine(status)}</span>
        <span className="topbar-spacer" />
        {status.mode !== 'off' && (
          <button className={`icon-btn${busy ? ' pulse' : ''}`} disabled={busy} title="Poll Linear now" onClick={() => act(() => api.autoPoll())}><Refresh /></button>
        )}
      </div>
      {error && <div className="error-text">{error}</div>}
      {rows.length === 0 ? (
        <div className="rv-hint">Nothing picked up yet{status.lastPollAt ? ` — last poll matched ${status.lastPollTickets} ticket(s)` : ''}.</div>
      ) : (
        <table className="tb-table">
          <tbody>
            {rows.map((r) => {
              const chip = triageChip(r);
              const expanded = open === r.ticketRef;
              return (
                <tr key={r.ticketRef} className="tb-auto-row">
                  <td className="tb-ticket">
                    <a href={`https://linear.app/issue/${r.ticketRef}`} target="_blank" rel="noreferrer" title="open in Linear"><strong>{r.ticketRef}</strong></a>
                    <span className="tb-title">{r.title}</span>
                    {expanded && r.verdict && <Verdict row={r} />}
                  </td>
                  <td><span className={`chip rv-${chip.tone}`} title={chip.title}>{chip.label}</span></td>
                  <td className="tb-auto-summary" title={r.verdict?.summary ?? r.note ?? ''}>{r.verdict?.summary ?? r.note ?? ''}</td>
                  <td>{r.costUsd > 0 && <span className="rv-hint">${r.costUsd.toFixed(2)}</span>}</td>
                  <td className="tb-auto-actions">
                    {actionsEnabled(status.mode) && canStart(r) && (
                      <button className="primary" disabled={busy} onClick={() => act(() => api.startTicket(r.ticketRef))}
                        title="move the ticket to started and start Docker sessions with this definition of done">Start</button>
                    )}
                    {actionsEnabled(status.mode) && canPostQuestions(r) && (
                      <button disabled={busy} onClick={() => act(() => api.postQuestions(r.ticketRef))}
                        title="label the ticket and post the questions as one comment (edited in place on a re-post)">{questionsPosted(r) ? 'Update questions' : 'Post questions'}</button>
                    )}
                    {actionsEnabled(status.mode) && canStartAnyway(r) && (
                      <button disabled={busy} onClick={() => act(() => api.startTicket(r.ticketRef, true))}
                        title="start despite the verdict — you take the router's concerns on yourself">Start anyway</button>
                    )}
                    {r.verdict && <button onClick={() => setOpen(expanded ? null : r.ticketRef)}>{expanded ? 'Hide' : 'Details'}</button>}
                    {canRetriage(r) && <button disabled={busy} onClick={() => act(() => api.retriageTicket(r.ticketRef))} title="have the router look at it again">Re-triage</button>}
                    {canSkip(r) && <button disabled={busy} onClick={() => act(() => api.skipTicket(r.ticketRef))} title="leave this ticket alone until you ask for a fresh look">Skip</button>}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
    </div>
  );
}

function Verdict({ row }: { row: TicketTriage }) {
  const v = row.verdict!;
  return (
    <div className="tb-auto-verdict">
      <div>{v.summary}</div>
      {v.dod.length > 0 && (
        <>
          <div className="rv-hint">Definition of done</div>
          <ul>{v.dod.map((d, i) => <li key={i}>{d.item}{d.check && <span className="rv-hint"> — {d.check}</span>}</li>)}</ul>
        </>
      )}
      {v.questions.length > 0 && (
        <>
          <div className="rv-hint">Questions for the author</div>
          <ul>{v.questions.map((q, i) => <li key={i}>{q}</li>)}</ul>
        </>
      )}
      {v.services.length > 0 && <div className="rv-hint">Services: {v.services.map((s) => s.name).join(', ')}</div>}
      {hasHistory(row) && <div className="rv-hint">{row.runs.length} verdicts so far for this ticket</div>}
    </div>
  );
}
