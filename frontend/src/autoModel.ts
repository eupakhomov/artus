import type { AutoConfig, AutoFilter, AutoStatus, TicketTriage } from './protocol';

/** Pure helpers of auto mode's UI (phase 29): the triage chip, the settings draft, "what is it waiting for". */

export type TriageTone = 'neutral' | 'active' | 'attention' | 'ok' | 'error';

export interface TriageChip {
  label: string;
  tone: TriageTone;
  title: string;
}

const pct = (c: number) => `${Math.round(c * 100)}%`;

export function triageChip(t: Pick<TicketTriage, 'state' | 'verdict' | 'note'>): TriageChip {
  const confidence = t.verdict ? ` ${pct(t.verdict.confidence)}` : '';
  switch (t.state) {
    case 'queued': return { label: 'queued', tone: 'neutral', title: t.note ?? 'waiting for the router to start' };
    case 'triaging': return { label: 'triaging…', tone: 'active', title: 'a router session is reading the ticket against the code and the data tools' };
    case 'ready': return { label: `ready${confidence}`, tone: 'ok', title: 'enough information to start; see the definition of done' };
    case 'needs_info': return { label: `needs info${confidence}`, tone: 'attention', title: 'the router has questions for the ticket author' };
    case 'rejected': return { label: `rejected${confidence}`, tone: 'neutral', title: 'not code work, a duplicate, or out of scope' };
    case 'approved': return { label: 'approved', tone: 'active', title: 'approved to start' };
    case 'launched': return { label: 'launched', tone: 'ok', title: 'sessions were started for this ticket' };
    case 'skipped': return { label: 'skipped', tone: 'neutral', title: 'left alone until you ask for a fresh look' };
    case 'failed': return { label: 'failed', tone: 'error', title: t.note ?? 'triage failed' };
    default: return { label: t.state, tone: 'neutral', title: '' };
  }
}

/** Newest verdict first; a ticket that is queued/triaging again shows what it was before in its history. */
export const hasHistory = (t: TicketTriage): boolean => (t.runs?.length ?? 0) > 1;

/** Re-triage is for a settled row; a running router is not interrupted. */
export const canRetriage = (t: Pick<TicketTriage, 'state'>): boolean =>
  ['ready', 'needs_info', 'rejected', 'failed', 'skipped'].includes(t.state);
export const canSkip = (t: Pick<TicketTriage, 'state'>): boolean => t.state !== 'triaging' && t.state !== 'skipped';

/** Gate P: which board actions a verdict offers. They only exist while the mode is approve or auto — shadow writes nothing. */
export const actionsEnabled = (mode: string): boolean => mode === 'approve' || mode === 'auto';
export const canStart = (t: Pick<TicketTriage, 'state'>): boolean => t.state === 'ready';
export const canStartAnyway = (t: Pick<TicketTriage, 'state'>): boolean => t.state === 'needs_info' || t.state === 'rejected';
export const canPostQuestions = (t: Pick<TicketTriage, 'state' | 'verdict'>): boolean =>
  t.state === 'needs_info' && (t.verdict?.questions.length ?? 0) > 0;
export const questionsPosted = (t: Pick<TicketTriage, 'commentId'>): boolean => !!t.commentId;

/** Chip colour of the topbar's auto mode chip: paused = attention, an unattended mode = attention too (it acts on its own), the rest quiet. */
export function chipTone(s: Pick<AutoStatus, 'mode' | 'paused'>): TriageTone {
  if (s.paused) return 'attention';
  return s.mode === 'auto' ? 'active' : 'neutral';
}

export function killSwitchTitle(s: Pick<AutoStatus, 'mode' | 'paused'>): string {
  const what = s.mode === 'auto' ? 'posts questions and starts sessions by itself' : s.mode === 'approve' ? 'triages tickets and waits for your click' : 'triages tickets and only shows verdicts';
  return `Auto mode (${s.mode}) ${what}${s.paused ? ` — paused: ${s.paused}` : ''}. Click to switch it off.`;
}

/** The one line under the board's Auto header: what it is doing or why it is not. */
export function statusLine(s: AutoStatus): string {
  if (s.mode === 'off') return 'off';
  const parts: string[] = [s.mode];
  if (s.paused) parts.push(s.paused);
  else {
    parts.push(`${s.triaging} triaging, ${s.queued} queued`);
    parts.push(`$${s.spentToday.toFixed(2)} of $${s.dailyBudgetUsd.toFixed(0)} today`);
  }
  if (s.lastPollError) parts.push(`Linear: ${s.lastPollError}`);
  return parts.join(' · ');
}

// ---- the settings draft: lists are edited as comma-separated text ----

export interface FilterDraft {
  team: string;
  project: string;
  labels: string;
  states: string;
}

export const splitList = (text: string): string[] =>
  [...new Set(text.split(/[,\n]/).map((x) => x.trim()).filter(Boolean))];

export const draftFromFilter = (f: AutoFilter): FilterDraft => ({
  team: f.team ?? '', project: f.project ?? '', labels: f.labels.join(', '), states: f.states.join(', '),
});

export const filterFromDraft = (d: FilterDraft): AutoFilter => ({
  team: d.team.trim() || null,
  project: d.project.trim() || null,
  labels: splitList(d.labels),
  states: splitList(d.states),
});

export const emptyFilterDraft = (): FilterDraft => ({ team: '', project: '', labels: 'artus', states: 'unstarted, backlog' });

/** Client-side hint only — the backend validates for real; this just avoids a round trip for the obvious. */
export function configProblem(c: Pick<AutoConfig, 'mode' | 'filters'>): string | null {
  if (c.mode === 'off') return null;
  if (c.filters.length === 0) return 'add at least one filter';
  for (const f of c.filters) {
    if (f.labels.length === 0) return 'every filter needs a label — adding it is what hands a ticket to Artus';
  }
  return null;
}
