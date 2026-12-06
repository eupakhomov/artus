// Pure helpers for phase 28's review loops: the config group's draft <-> block conversion and the widget chip's wording.
import type { ReviewConfigBlock, ReviewFinding } from './protocol';

/** The create dialog / quick session / template editor's form state for the `review` block. */
export interface ReviewDraft {
  selfEnabled: boolean;
  provider: string;
  model: string;
  effort: string;
  templateId: string;
  selfRounds: number;
  openPr: 'auto' | 'manual';
  botEnabled: boolean;
  botProfile: string;
  botRounds: number;
  ciFix: boolean;
  ciRounds: number;
  pauseBeforeFix: boolean;
}

export const emptyReviewDraft = (): ReviewDraft => ({
  selfEnabled: false, provider: '', model: '', effort: '', templateId: '', selfRounds: 2,
  openPr: 'auto', botEnabled: false, botProfile: '', botRounds: 2, ciFix: false, ciRounds: 3, pauseBeforeFix: false,
});

const str = (v: unknown): string => (typeof v === 'string' ? v : '');
const num = (v: unknown, fallback: number): number => (typeof v === 'number' && Number.isFinite(v) ? v : fallback);
const obj = (v: unknown): Record<string, unknown> => (v && typeof v === 'object' && !Array.isArray(v) ? v as Record<string, unknown> : {});

/** A stored/seeded `review` block (or anything) → form state; unknown or absent = everything off. */
export function draftFromConfig(cfg: unknown): ReviewDraft {
  const c = obj(cfg);
  const self = obj(c['self']);
  const bot = obj(c['bot']);
  const ci = obj(c['ci']);
  return {
    selfEnabled: self['enabled'] === true,
    provider: str(self['provider']), model: str(self['model']), effort: str(self['effort']), templateId: str(self['templateId']),
    selfRounds: num(self['maxRounds'], 2),
    openPr: c['openPr'] === 'manual' ? 'manual' : 'auto',
    botEnabled: bot['enabled'] === true, botProfile: str(bot['profile']), botRounds: num(bot['maxRounds'], 2),
    ciFix: ci['fix'] === true, ciRounds: num(ci['maxRounds'], 3),
    pauseBeforeFix: c['pauseBeforeFix'] === true,
  };
}

/**
 * The ticket board's launch dialog starts with the loop on: Settings → Review defaults when they switch anything on, otherwise
 * self-review + CI fixing, plus the PR bot when a bot profile exists (the first one — a bot without a profile cannot be sent).
 */
export function launchReviewDraft(defaults: unknown, botProfiles: string[]): ReviewDraft {
  const d = draftFromConfig(defaults);
  if (d.selfEnabled || d.botEnabled || d.ciFix) return d;
  const profile = botProfiles[0] ?? '';
  return { ...d, selfEnabled: true, ciFix: true, botEnabled: !!profile, botProfile: d.botProfile || profile };
}

/** Form state → the block to send, or null when no part of the loop is on (sent as an explicit null: it must beat a template's). */
export function configFromDraft(d: ReviewDraft): Record<string, unknown> | null {
  if (!d.selfEnabled && !d.botEnabled && !d.ciFix) return null;
  const self: Record<string, unknown> = { enabled: d.selfEnabled, maxRounds: d.selfRounds };
  if (d.provider) self['provider'] = d.provider;
  if (d.model.trim()) self['model'] = d.model.trim();
  if (d.effort) self['effort'] = d.effort;
  if (d.templateId) self['templateId'] = d.templateId;
  const bot: Record<string, unknown> = { enabled: d.botEnabled, maxRounds: d.botRounds };
  if (d.botEnabled && d.botProfile) bot['profile'] = d.botProfile;
  return { self, openPr: d.openPr, bot, ci: { fix: d.ciFix, maxRounds: d.ciRounds }, pauseBeforeFix: d.pauseBeforeFix };
}

/** Whether the draft is complete enough to send (a bot needs a profile). */
export function draftProblem(d: ReviewDraft): string | null {
  if (d.botEnabled && !d.botProfile) return 'pick a bot profile (Settings → Review) or untick "Wait for the PR bot"';
  return null;
}

/** One line for a read-only summary of a block. */
export function summarizeReview(cfg: unknown): string {
  const d = draftFromConfig(cfg);
  const parts: string[] = [];
  if (d.selfEnabled) parts.push(`self-review (${d.provider || 'same provider'}${d.model ? ` ${d.model}` : ''}, ${d.selfRounds} round${d.selfRounds === 1 ? '' : 's'})`);
  if (d.selfEnabled || d.botEnabled || d.ciFix) parts.push(d.openPr === 'auto' ? 'Artus opens the PR' : 'PR opened manually');
  if (d.botEnabled) parts.push(`bot ${d.botProfile || '?'} (${d.botRounds})`);
  if (d.ciFix) parts.push(`fix CI (${d.ciRounds})`);
  if (d.pauseBeforeFix) parts.push('pauses before fixing');
  return parts.length ? parts.join(' → ') : 'off';
}

export type ChipTone = 'neutral' | 'active' | 'attention' | 'ok' | 'error';

export interface ReviewChip {
  label: string;
  tone: ChipTone;
  title: string;
}

/**
 * The widget chip for a developer session's loop (`A 1/2 · reviewing`, `B · waiting for bot`, …); null when there is no loop.
 * Colour = state: amber waits on the user, red failed, green done.
 */
export function reviewChip(state: string | null | undefined, round: number, maxRounds: number, configured: boolean, reviewerBlocked = false): ReviewChip | null {
  if (!state) return configured ? { label: 'review', tone: 'neutral', title: 'review loop configured — it starts when the agent calls request_review' } : null;
  const a = `A ${round > 0 ? `${round}/${maxRounds}` : ''}`.trim();
  switch (state) {
    case 'self_queued': return { label: `${a} · queued`, tone: 'active', title: 'waiting for a free session slot to start the reviewer' };
    case 'self_reviewing':
      if (reviewerBlocked) return { label: `${a} · reviewer needs you`, tone: 'attention', title: 'the reviewer session is waiting for an approval (or crashed) — open it from its widget or the sidebar' };
      return { label: `${a} · reviewing`, tone: 'active', title: 'the reviewer session is reviewing the committed work' };
    case 'self_fixing': return { label: `${a} · fixing`, tone: 'active', title: 'the findings are with the developer — it fixes, commits and calls request_review' };
    case 'opening_pr': return { label: 'opening PR', tone: 'active', title: 'Artus is pushing the branch and opening the pull request' };
    case 'waiting_for_pr': return { label: 'waiting for PR', tone: 'neutral', title: 'open the pull request yourself (Git panel) — the loop continues from there' };
    case 'bot_waiting': return { label: 'B · waiting for bot/CI', tone: 'active', title: 'the pull request is open; waiting for the PR bot and/or CI' };
    case 'bot_fixing': return { label: 'B · fixing', tone: 'active', title: 'bot or CI findings are with the developer' };
    case 'awaiting_user': return { label: 'review · needs you', tone: 'attention', title: 'the loop is waiting for your decision' };
    case 'idle': return { label: 'review · idle', tone: 'neutral', title: 'no cross-service review is running — one starts when the tasks are done (or a publisher reports)' };
    case 'done': return { label: 'review done', tone: 'ok', title: 'the review loop finished' };
    case 'stopped': return { label: 'review stopped', tone: 'neutral', title: 'the review loop was stopped' };
    case 'failed': return { label: 'review failed', tone: 'error', title: 'the review loop failed' };
    default: return { label: state.replace(/_/g, ' '), tone: 'neutral', title: state };
  }
}

/**
 * Human name of a review round's stage: A self-review, I integration, K:<task> contract, B the PR bot, C CI.
 * A round of an earlier loop (the loop was started again) carries `~<n>`: `A~1` = the self-review of loop 1.
 */
export function stageName(stage: string): string {
  const archived = stage.indexOf('~');
  if (archived >= 0) return `${stageName(stage.slice(0, archived))}, earlier loop ${stage.slice(archived + 1)}`;
  if (stage === 'A') return 'self-review';
  if (stage === 'I') return 'integration review';
  if (stage.startsWith('K:')) return `contract review (${stage.slice(2)})`;
  if (stage === 'C') return 'CI';
  return 'PR bot';
}

/** Findings of a cross-service review grouped by service, `cross-service` first, otherwise in order of appearance. */
export function groupByService<T extends { service?: string }>(findings: T[]): { service: string; findings: T[] }[] {
  const order: string[] = ['cross-service'];
  const map = new Map<string, T[]>([['cross-service', []]]);
  for (const f of findings) {
    const key = f.service ?? 'cross-service';
    if (!map.has(key)) { map.set(key, []); order.push(key); }
    map.get(key)!.push(f);
  }
  return order.map((service) => ({ service, findings: map.get(service)! })).filter((g) => g.findings.length > 0);
}

/** States in which the loop is over (no more actions but the transcript); a new request starts another loop. */
export const REVIEW_FINISHED = new Set(['done', 'stopped', 'failed']);

/** `path:line` for a finding, or '' when it is not anchored. */
export function findingLocation(f: Pick<ReviewFinding, 'path' | 'line'>): string {
  return f.path ? (f.line ? `${f.path}:${f.line}` : f.path) : '';
}

const SEVERITY_ORDER: Record<string, number> = { blocker: 0, major: 1, minor: 2, nit: 3, unknown: 4 };

/** Most severe first, stable inside a severity. */
export function sortFindings<T extends { severity: string }>(findings: T[]): T[] {
  return findings.map((f, i) => ({ f, i })).sort((a, b) => (SEVERITY_ORDER[a.f.severity] ?? 5) - (SEVERITY_ORDER[b.f.severity] ?? 5) || a.i - b.i).map((x) => x.f);
}
