import { describe, expect, it } from 'vitest';
import type { TicketLaunch, TicketSessionCell, TicketSummary } from './protocol';
import { EMPTY_FILTER, ageLabel, filterTickets, hasOpenWork, launchKind, launchLabel, serviceMatches, sortTickets, suggestedServices } from './ticketBoardModel';

const t = (ref: string, over: Partial<TicketSummary> = {}): TicketSummary => ({ ref, title: `title ${ref}`, status: 'Todo', ...over });
const cell = (over: Partial<TicketSessionCell> = {}): TicketSessionCell => ({
  id: 'x', name: 'n', sessionType: 'development', state: 'IDLE', reviewState: null, prUrl: null, prCheckStatus: null, costUsd: 0, closedAt: null, hidden: false, ...over,
});
const launch = (over: Partial<TicketLaunch> = {}): TicketLaunch => ({
  id: 'l', ticketRef: 'ENG-1', title: null, team: null, servicePaths: [], state: 'queued', note: null, sessionId: null, error: null, ...over,
});

describe('filterTickets', () => {
  const tickets = [t('ENG-1', { team: 'ENG', labels: ['bug'] }), t('OPS-2', { team: 'OPS', status: 'In Progress', project: 'Q4' }), t('ENG-3', { team: 'ENG' })];
  const sessions = { 'ENG-1': [cell()] };

  it('matches text over ref, title, project and labels, case-insensitively', () => {
    expect(filterTickets(tickets, sessions, [], { ...EMPTY_FILTER, text: 'BUG' }).map((x) => x.ref)).toEqual(['ENG-1']);
    expect(filterTickets(tickets, sessions, [], { ...EMPTY_FILTER, text: 'q4' }).map((x) => x.ref)).toEqual(['OPS-2']);
  });
  it('filters by state and team', () => {
    expect(filterTickets(tickets, sessions, [], { ...EMPTY_FILTER, state: 'In Progress' }).map((x) => x.ref)).toEqual(['OPS-2']);
    expect(filterTickets(tickets, sessions, [], { ...EMPTY_FILTER, team: 'ENG' })).toHaveLength(2);
  });
  it('has session / no session counts a pending launch as having one', () => {
    expect(filterTickets(tickets, sessions, [], { ...EMPTY_FILTER, sessions: 'with' }).map((x) => x.ref)).toEqual(['ENG-1']);
    expect(filterTickets(tickets, sessions, [launch({ ticketRef: 'eng-3' })], { ...EMPTY_FILTER, sessions: 'without' }).map((x) => x.ref)).toEqual(['OPS-2']);
  });
});

describe('hasOpenWork', () => {
  it('an open session or a pending launch blocks, a closed session or a failed launch does not', () => {
    expect(hasOpenWork('ENG-1', { 'ENG-1': [cell()] }, [])).toBe(true);
    expect(hasOpenWork('ENG-1', { 'ENG-1': [cell({ state: 'CLOSED' })] }, [])).toBe(false);
    expect(hasOpenWork('eng-1', {}, [launch({ state: 'importing' })])).toBe(true);
    expect(hasOpenWork('ENG-1', {}, [launch({ state: 'failed' })])).toBe(false);
  });
});

describe('suggestedServices / launchKind', () => {
  it('suggests only the team\'s last services that still exist', () => {
    expect(suggestedServices('ENG', { ENG: ['/a', '/gone'] }, ['/a', '/b'])).toEqual(['/a']);
    expect(suggestedServices(null, { ENG: ['/a'] }, ['/a'])).toEqual([]);
    expect(suggestedServices('OPS', { ENG: ['/a'] }, ['/a'])).toEqual([]);
  });
  it('one service is a development session, none or several an aggregate', () => {
    expect(launchKind(['/a'])).toBe('development');
    expect(launchKind([])).toBe('aggregate');
    expect(launchKind(['/a', '/b'])).toBe('aggregate');
  });
});

describe('labels', () => {
  it('formats ages', () => {
    const now = Date.parse('2026-12-05T12:00:00Z');
    expect(ageLabel('2026-12-05T11:59:40Z', now)).toBe('now');
    expect(ageLabel('2026-12-05T11:15:00Z', now)).toBe('45 min ago');
    expect(ageLabel('2026-12-05T07:00:00Z', now)).toBe('5 h ago');
    expect(ageLabel('2026-12-01T12:00:00Z', now)).toBe('4 d ago');
    expect(ageLabel(null, now)).toBe('');
    expect(ageLabel('garbage', now)).toBe('');
  });
  it('describes the launch states', () => {
    expect(launchLabel(launch({ note: 'waiting for a free session slot' }))).toBe('queued — waiting for a free session slot');
    expect(launchLabel(launch({ state: 'failed', error: 'Linear down' }))).toBe('failed — Linear down');
    expect(launchLabel(launch({ state: 'importing' }))).toContain('importing');
  });
});

describe('serviceMatches', () => {
  it('keeps only names containing the typed text, case-insensitively', () => {
    const names = ['public-api', 'public-mcp', 'billing', 'Publisher'];
    expect(names.filter((n) => serviceMatches(n, 'pub'))).toEqual(['public-api', 'public-mcp', 'Publisher']);
    expect(names.filter((n) => serviceMatches(n, ' PUBLIC- '))).toEqual(['public-api', 'public-mcp']);
  });

  it('shows everything for a blank filter', () => {
    expect(serviceMatches('billing', '')).toBe(true);
    expect(serviceMatches('billing', '   ')).toBe(true);
  });
});

describe('sortTickets', () => {
  const tickets = [t('ENG-10'), t('OPS-2'), t('ENG-3'), t('ENG-100')];
  const sessions = { 'ENG-3': [cell(), cell({ state: 'CLOSED' })], 'OPS-2': [cell(), cell()] };

  it('keeps the server order by default and never mutates the input', () => {
    expect(sortTickets(tickets, sessions, [], 'default')).toBe(tickets);
    sortTickets(tickets, sessions, [], 'number-asc');
    expect(tickets.map((x) => x.ref)).toEqual(['ENG-10', 'OPS-2', 'ENG-3', 'ENG-100']);
  });
  it('sorts by the numeric part, not alphabetically', () => {
    expect(sortTickets(tickets, sessions, [], 'number-asc').map((x) => x.ref)).toEqual(['OPS-2', 'ENG-3', 'ENG-10', 'ENG-100']);
    expect(sortTickets(tickets, sessions, [], 'number-desc').map((x) => x.ref)).toEqual(['ENG-100', 'ENG-10', 'ENG-3', 'OPS-2']);
  });
  it('active sessions first: open sessions and pending launches count, closed and failed do not', () => {
    const launches = [launch({ ticketRef: 'eng-10' }), launch({ ticketRef: 'ENG-100', state: 'failed' })];
    expect(sortTickets(tickets, sessions, launches, 'sessions').map((x) => x.ref)).toEqual(['OPS-2', 'ENG-10', 'ENG-3', 'ENG-100']);
  });
});
