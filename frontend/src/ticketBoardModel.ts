import type { TicketLaunch, TicketSessionCell, TicketSummary } from './protocol';

/** Pure helpers of the ticket board (phase 28 track T): filtering, "has a session", launch defaults. */

export type SessionFilter = 'all' | 'with' | 'without';

export interface BoardFilter {
  text: string;
  state: string;
  team: string;
  sessions: SessionFilter;
}

export const EMPTY_FILTER: BoardFilter = { text: '', state: '', team: '', sessions: 'all' };

/** A session that still counts as "work in progress" for a ticket: not closed. */
export const isOpenSession = (s: TicketSessionCell): boolean => s.state !== 'CLOSED' && s.state !== 'CLOSING';

export function filterTickets(
  tickets: TicketSummary[],
  sessions: Record<string, TicketSessionCell[]>,
  launches: TicketLaunch[],
  f: BoardFilter,
): TicketSummary[] {
  const q = f.text.trim().toLowerCase();
  return tickets.filter((t) => {
    if (q && !`${t.ref} ${t.title} ${t.project ?? ''} ${(t.labels ?? []).join(' ')}`.toLowerCase().includes(q)) return false;
    if (f.state && t.status !== f.state) return false;
    if (f.team && (t.team ?? '') !== f.team) return false;
    const has = (sessions[t.ref.toUpperCase()] ?? []).length > 0 || launches.some((l) => l.ticketRef.toUpperCase() === t.ref.toUpperCase());
    if (f.sessions === 'with' && !has) return false;
    if (f.sessions === 'without' && has) return false;
    return true;
  });
}

export type BoardSort = 'default' | 'number-desc' | 'number-asc' | 'sessions';

/** "TKT-530" → prefix "TKT", number 530; a ref without a trailing number sorts by prefix alone. */
function refParts(ref: string): { prefix: string; num: number } {
  const m = /^(.*?)-?(\d+)$/.exec(ref.trim());
  return m ? { prefix: (m[1] ?? '').toUpperCase(), num: Number(m[2]) } : { prefix: ref.toUpperCase(), num: -1 };
}

/** Compares ticket refs by number (prefix as tie-break, so teams stay grouped for equal numbers). */
export function compareRefs(a: string, b: string): number {
  const x = refParts(a);
  const y = refParts(b);
  return x.num - y.num || x.prefix.localeCompare(y.prefix);
}

/** Open sessions plus launches still in flight (failed launches are not activity). */
export function activeCount(ref: string, sessions: Record<string, TicketSessionCell[]>, launches: TicketLaunch[]): number {
  const key = ref.toUpperCase();
  return (sessions[key] ?? []).filter(isOpenSession).length
    + launches.filter((l) => l.ticketRef.toUpperCase() === key && l.state !== 'failed').length;
}

/** Returns a sorted copy; `default` keeps the server's order. "sessions" = most active first, then the highest ticket number. */
export function sortTickets(
  tickets: TicketSummary[],
  sessions: Record<string, TicketSessionCell[]>,
  launches: TicketLaunch[],
  sort: BoardSort,
): TicketSummary[] {
  if (sort === 'default') return tickets;
  const out = [...tickets];
  if (sort === 'number-asc') return out.sort((a, b) => compareRefs(a.ref, b.ref));
  if (sort === 'number-desc') return out.sort((a, b) => compareRefs(b.ref, a.ref));
  return out.sort((a, b) => activeCount(b.ref, sessions, launches) - activeCount(a.ref, sessions, launches) || compareRefs(b.ref, a.ref));
}

/** A ticket with an open session (or a launch still pending) is not started again by accident. */
export function hasOpenWork(ref: string, sessions: Record<string, TicketSessionCell[]>, launches: TicketLaunch[]): boolean {
  const key = ref.toUpperCase();
  return (sessions[key] ?? []).some(isOpenSession)
    || launches.some((l) => l.ticketRef.toUpperCase() === key && l.state !== 'failed');
}

/**
 * Services pre-ticked for a ticket: what its team used last time, limited to services that still exist.
 * Never guesses beyond that — an empty result means "let the aggregate decide" unless the user ticks some.
 */
export function suggestedServices(team: string | null | undefined, teamServices: Record<string, string[]>, known: string[]): string[] {
  if (!team) return [];
  const mine = teamServices[team] ?? [];
  return mine.filter((p) => known.includes(p));
}

/** The launch dialog's service filter: case-insensitive substring of the service name; a blank filter shows everything. */
export function serviceMatches(name: string, filter: string): boolean {
  const q = filter.trim().toLowerCase();
  return !q || name.toLowerCase().includes(q);
}

/** What a row will become: one service = a development session, otherwise an aggregate. */
export function launchKind(servicePaths: string[]): 'development' | 'aggregate' {
  return servicePaths.length === 1 ? 'development' : 'aggregate';
}

/** "3 h ago" style age for the Updated column; empty for a missing/invalid date. */
export function ageLabel(iso: string | null | undefined, now: number = Date.now()): string {
  if (!iso) return '';
  const t = Date.parse(iso);
  if (Number.isNaN(t)) return '';
  const min = Math.max(0, Math.round((now - t) / 60000));
  if (min < 1) return 'now';
  if (min < 60) return `${min} min ago`;
  const h = Math.round(min / 60);
  if (h < 48) return `${h} h ago`;
  return `${Math.round(h / 24)} d ago`;
}

/** The launch's one-line status for the board: queued (why), importing, starting, failed (reason). */
export function launchLabel(l: TicketLaunch): string {
  switch (l.state) {
    case 'queued': return l.note ? `queued — ${l.note}` : 'queued';
    case 'importing': return 'importing the ticket…';
    case 'starting': return 'starting the session…';
    case 'failed': return `failed — ${l.error ?? 'unknown error'}`;
    default: return l.state;
  }
}
