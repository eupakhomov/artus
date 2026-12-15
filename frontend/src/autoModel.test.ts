import { describe, expect, it } from 'vitest';
import { chipTone, killSwitchTitle, actionsEnabled, canPostQuestions, canStart, canStartAnyway, questionsPosted, canRetriage, canSkip, configProblem, draftFromFilter, filterFromDraft, splitList, statusLine, triageChip } from './autoModel';
import type { AutoStatus, TriageVerdict } from './protocol';

const verdict = (c: number): TriageVerdict => ({ verdict: 'ready', summary: 's', confidence: c, dod: [], questions: [], services: [], droppedServices: [] });

describe('triageChip', () => {
  it('shows the confidence of a verdict', () => {
    expect(triageChip({ state: 'ready', verdict: verdict(0.876), note: null })).toMatchObject({ label: 'ready 88%', tone: 'ok' });
    expect(triageChip({ state: 'needs_info', verdict: verdict(0.5), note: null })).toMatchObject({ label: 'needs info 50%', tone: 'attention' });
  });
  it('explains a failure and a wait with the stored note', () => {
    expect(triageChip({ state: 'failed', verdict: null, note: 'router crashed' })).toMatchObject({ tone: 'error', title: 'router crashed' });
    expect(triageChip({ state: 'queued', verdict: null, note: 'waiting for a free session slot' }).title).toBe('waiting for a free session slot');
  });
});

describe('actions', () => {
  it('only a settled ticket can be triaged again, and a running router is never skipped', () => {
    expect(canRetriage({ state: 'needs_info' })).toBe(true);
    expect(canRetriage({ state: 'triaging' })).toBe(false);
    expect(canRetriage({ state: 'queued' })).toBe(false);
    expect(canSkip({ state: 'triaging' })).toBe(false);
    expect(canSkip({ state: 'skipped' })).toBe(false);
    expect(canSkip({ state: 'ready' })).toBe(true);
  });
});

describe('statusLine', () => {
  const base: AutoStatus = { mode: 'shadow', problems: [], lastPollAt: null, lastPollError: null, lastPollTickets: 0, spentToday: 1.5, dailyBudgetUsd: 60,
    budgetReached: false, queued: 2, triaging: 1, paused: null };
  it('says what it is doing, or why it is not', () => {
    expect(statusLine(base)).toBe('shadow · 1 triaging, 2 queued · $1.50 of $60 today');
    expect(statusLine({ ...base, paused: 'daily budget reached — no new triage until midnight' })).toContain('daily budget reached');
    expect(statusLine({ ...base, lastPollError: 'HTTP 502' })).toContain('Linear: HTTP 502');
    expect(statusLine({ ...base, mode: 'off' })).toBe('off');
  });
});

describe('settings draft', () => {
  it('round-trips a filter through comma-separated text', () => {
    const f = { team: 'PAY', project: null, labels: ['artus', 'backend'], states: ['unstarted'] };
    expect(filterFromDraft(draftFromFilter(f))).toEqual(f);
    expect(splitList(' a, b ,, a\nc ')).toEqual(['a', 'b', 'c']);
  });
  it('hints at the obvious mistakes before the round trip', () => {
    expect(configProblem({ mode: 'off', filters: [] })).toBeNull();
    expect(configProblem({ mode: 'shadow', filters: [] })).toContain('at least one filter');
    expect(configProblem({ mode: 'shadow', filters: [{ team: null, project: null, labels: ['a'], states: [] }] })).toBeNull(); // label only = whole workspace
    expect(configProblem({ mode: 'shadow', filters: [{ team: 'PAY', project: null, labels: [], states: [] }] })).toContain('label');
    expect(configProblem({ mode: 'shadow', filters: [{ team: 'PAY', project: null, labels: ['a'], states: [] }] })).toBeNull();
  });
});

describe('gate P actions', () => {
  const verdict = (questions: string[]) => ({ verdict: 'needs_info', summary: '', confidence: 0.5, dod: [], questions, services: [], droppedServices: [] }) as never;
  it('offers actions only in approve and auto mode', () => {
    expect(actionsEnabled('shadow')).toBe(false);
    expect(actionsEnabled('approve')).toBe(true);
    expect(actionsEnabled('auto')).toBe(true);
  });
  it('maps each verdict to its actions', () => {
    expect(canStart({ state: 'ready' })).toBe(true);
    expect(canStart({ state: 'needs_info' })).toBe(false);
    expect(canStartAnyway({ state: 'needs_info' })).toBe(true);
    expect(canStartAnyway({ state: 'rejected' })).toBe(true);
    expect(canStartAnyway({ state: 'ready' })).toBe(false);
    expect(canPostQuestions({ state: 'needs_info', verdict: verdict(['why?']) })).toBe(true);
    expect(canPostQuestions({ state: 'needs_info', verdict: verdict([]) })).toBe(false);
    expect(canPostQuestions({ state: 'ready', verdict: verdict(['why?']) })).toBe(false);
  });
  it('knows when questions were already posted', () => {
    expect(questionsPosted({ commentId: 'c1' })).toBe(true);
    expect(questionsPosted({ commentId: null })).toBe(false);
  });
});

describe('kill switch chip', () => {
  it('is attention while paused, active in auto and quiet otherwise', () => {
    expect(chipTone({ mode: 'auto', paused: null })).toBe('active');
    expect(chipTone({ mode: 'auto', paused: 'daily budget reached' })).toBe('attention');
    expect(chipTone({ mode: 'shadow', paused: null })).toBe('neutral');
  });
  it('says what the mode does and how to stop it', () => {
    expect(killSwitchTitle({ mode: 'auto', paused: null })).toContain('by itself');
    expect(killSwitchTitle({ mode: 'approve', paused: 'x' })).toContain('paused: x');
    expect(killSwitchTitle({ mode: 'shadow', paused: null })).toContain('switch it off');
  });
});
