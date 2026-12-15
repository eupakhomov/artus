import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { api, ApiError } from '../api/rest';
import { Refresh, PullRequest } from '../icons';
import { dotClass, stateLabel } from '../protocol';
import type { TicketBoard as Board, TicketLaunch, TicketSessionCell, TicketSummary } from '../protocol';
import { reviewChip } from '../reviewModel';
import { EMPTY_FILTER, ageLabel, filterTickets, hasOpenWork, isOpenSession, launchLabel, sortTickets } from '../ticketBoardModel';
import type { BoardFilter, BoardSort } from '../ticketBoardModel';
import TicketLaunchDialog from './TicketLaunchDialog';
import AutoSection from './AutoSection';

const POLL_MS = 10_000;
const SORT_KEY = 'artus.ticketSort';
const SORTS: BoardSort[] = ['default', 'number-desc', 'number-asc', 'sessions'];

const sortAria = (sort: BoardSort, col: 'number' | 'sessions') =>
  col === 'sessions' ? (sort === 'sessions' ? 'descending' : undefined)
    : sort === 'number-asc' ? 'ascending' : sort === 'number-desc' ? 'descending' : undefined;
const sortMark = (sort: BoardSort, col: 'number' | 'sessions') => {
  const a = sortAria(sort, col);
  return a ? (a === 'ascending' ? ' ↑' : ' ↓') : '';
};

function loadSort(): BoardSort {
  try {
    const v = localStorage.getItem(SORT_KEY);
    return SORTS.includes(v as BoardSort) ? (v as BoardSort) : 'default';
  } catch { return 'default'; }
}

/**
 * The "Tickets" view (phase 28 track T): every Linear ticket assigned to me, joined with the sessions started for it (loop state, PR, cost),
 * with multi-select → "Start sessions…". The list itself is cached server-side for 15 minutes; Refresh bypasses that.
 */
export default function TicketBoard({ onOpenSession }: { onOpenSession: (id: string) => void }) {
  const [board, setBoard] = useState<Board | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [filter, setFilter] = useState<BoardFilter>(EMPTY_FILTER);
  const [sort, setSortState] = useState<BoardSort>(loadSort);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [launching, setLaunching] = useState(false);
  const abort = useRef<AbortController | null>(null);
  const boardRef = useRef<HTMLDivElement>(null);
  const toolbarRef = useRef<HTMLDivElement>(null);

  // the toolbar wraps on narrow windows, so the column headers' sticky offset has to follow its real height
  useLayoutEffect(() => {
    const bar = toolbarRef.current;
    const root = boardRef.current;
    if (!bar || !root) return;
    const sync = () => root.style.setProperty('--tb-toolbar-h', `${bar.offsetHeight}px`);
    sync();
    const ro = new ResizeObserver(sync);
    ro.observe(bar);
    return () => ro.disconnect();
  }, []);

  const load = useCallback((refresh: boolean) => {
    abort.current?.abort();
    const ctl = new AbortController();
    abort.current = ctl;
    if (refresh) setLoading(true);
    api.ticketBoard(refresh, ctl.signal)
      .then((b) => { setBoard(b); setError(''); })
      .catch((e) => { if (!ctl.signal.aborted) setError(e instanceof ApiError ? e.message : String(e)); })
      .finally(() => { if (!ctl.signal.aborted) setLoading(false); });
  }, []);

  useEffect(() => {
    load(false);
    const timer = setInterval(() => load(false), POLL_MS);
    return () => { clearInterval(timer); abort.current?.abort(); };
  }, [load]);

  const setSort = (s: BoardSort) => {
    setSortState(s);
    try { localStorage.setItem(SORT_KEY, s); } catch { /* storage unavailable — the choice just isn't remembered */ }
  };
  const shown = useMemo(
    () => (board ? sortTickets(filterTickets(board.tickets, board.sessions, board.launches, filter), board.sessions, board.launches, sort) : []),
    [board, filter, sort],
  );
  const states = useMemo(() => [...new Set((board?.tickets ?? []).map((t) => t.status))].sort(), [board]);
  const teams = useMemo(() => [...new Set((board?.tickets ?? []).map((t) => t.team).filter((x): x is string => !!x))].sort(), [board]);
  const chosen = shown.filter((t) => selected.has(t.ref));

  const toggle = (ref: string) => setSelected((cur) => {
    const next = new Set(cur);
    if (next.has(ref)) next.delete(ref); else next.add(ref);
    return next;
  });
  const allShownSelected = shown.length > 0 && shown.every((t) => selected.has(t.ref));

  return (
    <div className="ticket-board" ref={boardRef}>
      <div className="tb-toolbar" ref={toolbarRef}>
        <input className="tb-search" placeholder="Filter tickets…" value={filter.text} onChange={(e) => setFilter({ ...filter, text: e.target.value })} />
        <select value={filter.state} onChange={(e) => setFilter({ ...filter, state: e.target.value })} title="ticket state">
          <option value="">all states</option>
          {states.map((s) => <option key={s} value={s}>{s}</option>)}
        </select>
        {teams.length > 1 && (
          <select value={filter.team} onChange={(e) => setFilter({ ...filter, team: e.target.value })} title="team">
            <option value="">all teams</option>
            {teams.map((s) => <option key={s} value={s}>{s}</option>)}
          </select>
        )}
        <select value={filter.sessions} onChange={(e) => setFilter({ ...filter, sessions: e.target.value as BoardFilter['sessions'] })} title="sessions">
          <option value="all">with or without session</option>
          <option value="with">has a session</option>
          <option value="without">no session yet</option>
        </select>
        <span className="topbar-spacer" />
        <span className="tb-count">{board ? `${shown.length} of ${board.tickets.length} tickets` : ''}</span>
        <button className={`icon-btn${loading ? ' pulse' : ''}`} title="Refresh — bypasses the 15-minute cache" disabled={loading} onClick={() => load(true)}><Refresh /></button>
        <button className="primary" disabled={chosen.length === 0} onClick={() => setLaunching(true)}>Start sessions…{chosen.length > 0 ? ` (${chosen.length})` : ''}</button>
      </div>
      {error && <div className="error-text">{error}</div>}
      <AutoSection />
      {!board && !error && <div className="tb-empty">Loading your tickets…</div>}
      {board && board.tickets.length === 0 && <div className="tb-empty">No open tickets are assigned to you.</div>}
      {board && board.tickets.length > 0 && (
        <div className="tb-scroll">
          <table className="tb-table">
            <thead>
              <tr>
                <th><input type="checkbox" checked={allShownSelected} onChange={() => setSelected(allShownSelected ? new Set() : new Set(shown.map((t) => t.ref)))} /></th>
                <th className="tb-sortable" aria-sort={sortAria(sort, 'number')} title="Sort by ticket number" onClick={() => setSort(sort === 'number-desc' ? 'number-asc' : 'number-desc')}>Ticket{sortMark(sort, 'number')}</th><th>State</th><th>Priority</th><th>Team / project</th><th>Labels</th><th>Updated</th><th className="tb-sortable" aria-sort={sortAria(sort, 'sessions')} title="Sort by active sessions (click again to reset)" onClick={() => setSort(sort === 'sessions' ? 'default' : 'sessions')}>Sessions{sortMark(sort, 'sessions')}</th>
              </tr>
            </thead>
            <tbody>
              {shown.map((t) => (
                <TicketRow key={t.ref} ticket={t} board={board} selected={selected.has(t.ref)} onToggle={() => toggle(t.ref)}
                           onOpenSession={onOpenSession} onChanged={() => load(false)} />
              ))}
            </tbody>
          </table>
        </div>
      )}
      {launching && board && (
        <TicketLaunchDialog tickets={chosen} board={board} onCancel={() => setLaunching(false)}
                            onLaunched={() => { setLaunching(false); setSelected(new Set()); load(false); }} />
      )}
    </div>
  );
}

function TicketRow({ ticket, board, selected, onToggle, onOpenSession, onChanged }: {
  ticket: TicketSummary; board: Board; selected: boolean; onToggle: () => void; onOpenSession: (id: string) => void; onChanged: () => void;
}) {
  const key = ticket.ref.toUpperCase();
  const sessions = board.sessions[key] ?? [];
  const launches = board.launches.filter((l) => l.ticketRef.toUpperCase() === key);
  const busy = hasOpenWork(ticket.ref, board.sessions, board.launches);
  return (
    <tr className={selected ? 'selected' : ''}>
      <td><input type="checkbox" checked={selected} onChange={onToggle} title={busy ? 'already has a session — starting another is allowed but not suggested' : undefined} /></td>
      <td className="tb-ticket">
        {ticket.url ? <a href={ticket.url} target="_blank" rel="noreferrer" title="open in Linear"><strong>{ticket.ref}</strong></a> : <strong>{ticket.ref}</strong>}
        <span className="tb-title">{ticket.title}</span>
      </td>
      <td><span className="chip">{ticket.status || '—'}</span></td>
      <td>{ticket.priority ?? '—'}</td>
      <td>{[ticket.team, ticket.project].filter(Boolean).join(' · ') || '—'}</td>
      <td>{(ticket.labels ?? []).map((l) => <span key={l} className="chip">{l}</span>)}</td>
      <td title={ticket.updatedAt ?? ''}>{ageLabel(ticket.updatedAt) || '—'}</td>
      <td className="tb-sessions">
        {launches.map((l) => <LaunchCell key={l.id} launch={l} onChanged={onChanged} />)}
        {sessions.map((s) => <SessionCellView key={s.id} cell={s} onOpen={onOpenSession} />)}
        {sessions.length === 0 && launches.length === 0 && <span className="rv-hint">—</span>}
      </td>
    </tr>
  );
}

function SessionCellView({ cell, onOpen }: { cell: TicketSessionCell; onOpen: (id: string) => void }) {
  const chip = reviewChip(cell.reviewState, 0, 0, false);
  const open = isOpenSession(cell);
  return (
    <div className={`tb-session${open ? '' : ' closed'}`}>
      <button className="link" disabled={!open} title={open ? 'open this session' : 'closed'} onClick={() => onOpen(cell.id)}>
        <span className={dotClass(cell.state)} title={stateLabel(cell.state)} /> {cell.sessionType === 'aggregate' ? 'aggregate' : cell.name}
      </button>
      {chip && <span className={`chip rv-${chip.tone}`} title={cell.reviewNote ? `${chip.title} — ${cell.reviewNote}` : chip.title}>{chip.label}</span>}
      {cell.reviewNote && <span className={`tb-review-note${cell.reviewState === 'awaiting_user' ? '' : ' info'}`} title={cell.reviewNote}>{cell.reviewNote}</span>}
      {cell.prUrl && (
        <a className="chip" href={cell.prUrl} target="_blank" rel="noreferrer" title={`pull request${cell.prCheckStatus ? ` — ${cell.prCheckStatus}` : ''}`}>
          <PullRequest /> {cell.prCheckStatus ? cell.prCheckStatus.toLowerCase() : 'PR'}
        </a>
      )}
      {cell.costUsd > 0 && <span className="rv-hint">${cell.costUsd.toFixed(2)}</span>}
    </div>
  );
}

function LaunchCell({ launch, onChanged }: { launch: TicketLaunch; onChanged: () => void }) {
  const [busy, setBusy] = useState(false);
  const act = (fn: () => Promise<unknown>) => { setBusy(true); void fn().finally(() => { setBusy(false); onChanged(); }); };
  return (
    <div className={`tb-session launch ${launch.state}`}>
      <span className={`chip ${launch.state === 'failed' ? 'rv-error' : 'rv-active'}`} title={launchLabel(launch)}>{launchLabel(launch)}</span>
      {launch.state === 'failed' && (
        <>
          <button disabled={busy} onClick={() => act(() => api.retryTicketLaunch(launch.id))}>Retry</button>
          <button disabled={busy} onClick={() => act(() => api.dismissTicketLaunch(launch.id))}>Dismiss</button>
        </>
      )}
    </div>
  );
}
