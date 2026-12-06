import { describe, expect, it } from 'vitest';
import { configFromDraft, draftFromConfig, draftProblem, emptyReviewDraft, findingLocation, launchReviewDraft, groupByService, reviewChip, sortFindings, stageName, summarizeReview } from './reviewModel';

describe('review draft <-> config', () => {
  it('round-trips a full block', () => {
    const block = {
      self: { enabled: true, provider: 'codex', model: 'gpt-x', effort: 'high', templateId: 't1', maxRounds: 3 },
      openPr: 'manual', bot: { enabled: true, profile: 'moss-review', maxRounds: 2 }, ci: { fix: true, maxRounds: 4 }, pauseBeforeFix: true,
    };
    expect(configFromDraft(draftFromConfig(block))).toEqual(block);
  });

  it('is null (an explicit "off") when nothing is enabled, and unknown input reads as off', () => {
    expect(configFromDraft(emptyReviewDraft())).toBeNull();
    expect(configFromDraft(draftFromConfig(null))).toBeNull();
    expect(configFromDraft(draftFromConfig('nonsense'))).toBeNull();
    expect(configFromDraft(draftFromConfig({ self: { enabled: false }, bot: { enabled: false }, ci: { fix: false } }))).toBeNull();
  });

  it('CI fixing or the bot alone is a loop; the profile is only sent with the bot on', () => {
    expect(configFromDraft({ ...emptyReviewDraft(), ciFix: true })).toMatchObject({ ci: { fix: true }, self: { enabled: false } });
    const d = { ...emptyReviewDraft(), botProfile: 'x' };
    expect(configFromDraft({ ...d, ciFix: true })?.['bot']).toEqual({ enabled: false, maxRounds: 2 });
  });

  it('a bot without a profile is a problem', () => {
    expect(draftProblem({ ...emptyReviewDraft(), botEnabled: true })).toMatch(/profile/);
    expect(draftProblem({ ...emptyReviewDraft(), botEnabled: true, botProfile: 'p' })).toBeNull();
  });

  it('summarizes for the quick session dialog', () => {
    expect(summarizeReview(null)).toBe('off');
    expect(summarizeReview({ self: { enabled: true, provider: 'codex', maxRounds: 2 }, openPr: 'auto', bot: { enabled: true, profile: 'moss-review', maxRounds: 2 }, ci: { fix: true, maxRounds: 3 }, pauseBeforeFix: true }))
      .toBe('self-review (codex, 2 rounds) → Artus opens the PR → bot moss-review (2) → fix CI (3) → pauses before fixing');
  });
});

describe('reviewChip', () => {
  it('words every state and colours by meaning', () => {
    expect(reviewChip(null, 0, 2, false)).toBeNull();
    expect(reviewChip(null, 0, 2, true)?.label).toBe('review');
    expect(reviewChip('self_reviewing', 1, 2, true)).toMatchObject({ label: 'A 1/2 · reviewing', tone: 'active' });
    expect(reviewChip('self_fixing', 2, 2, true)?.label).toBe('A 2/2 · fixing');
    expect(reviewChip('self_reviewing', 1, 2, true, true)).toMatchObject({ label: 'A 1/2 · reviewer needs you', tone: 'attention' });
    expect(reviewChip('bot_waiting', 0, 2, true)?.label).toBe('B · waiting for bot/CI');
    expect(reviewChip('awaiting_user', 1, 2, true)?.tone).toBe('attention');
    expect(reviewChip('done', 0, 2, true)?.tone).toBe('ok');
    expect(reviewChip('failed', 0, 2, true)?.tone).toBe('error');
    expect(reviewChip('mystery_state', 0, 2, true)?.label).toBe('mystery state');
  });
});

describe('findings helpers', () => {
  it('formats locations and sorts by severity, stably', () => {
    expect(findingLocation({ path: 'A.java', line: 3 })).toBe('A.java:3');
    expect(findingLocation({ path: 'A.java' })).toBe('A.java');
    expect(findingLocation({})).toBe('');
    const sorted = sortFindings([
      { id: 'a', severity: 'nit' }, { id: 'b', severity: 'major' }, { id: 'c', severity: 'unknown' }, { id: 'd', severity: 'major' }, { id: 'e', severity: 'blocker' },
    ]);
    expect(sorted.map((f) => f.id)).toEqual(['e', 'b', 'd', 'a', 'c']);
  });
});

describe('cross-service review helpers (phase 28 track X)', () => {
  it('names every stage', () => {
    expect(['A', 'I', 'K:lib', 'B', 'C'].map(stageName)).toEqual(['self-review', 'integration review', 'contract review (lib)', 'PR bot', 'CI']);
    expect(['A~1', 'B~2'].map(stageName)).toEqual(['self-review, earlier loop 1', 'PR bot, earlier loop 2']);
  });

  it('groups findings by service with cross-service first and keeps order of appearance', () => {
    const groups = groupByService([
      { id: '1', service: 'billing' }, { id: '2', service: 'cross-service' }, { id: '3', service: 'orders' }, { id: '4', service: 'billing' }, { id: '5' },
    ]);
    expect(groups.map((g) => g.service)).toEqual(['cross-service', 'billing', 'orders']);
    expect(groups[0]!.findings.map((f) => f.id)).toEqual(['2', '5']); // no service = cross-service
    expect(groups[1]!.findings.map((f) => f.id)).toEqual(['1', '4']);
    expect(groupByService([])).toEqual([]);
  });

  it('shows an idle coordinator as a quiet chip', () => {
    expect(reviewChip('idle', 0, 2, true)).toMatchObject({ label: 'review · idle', tone: 'neutral' });
  });
});

describe('launchReviewDraft (ticket board launch dialog)', () => {
  it('turns the loop on when the settings defaults leave it off', () => {
    const d = launchReviewDraft(null, ['moss-review', 'other']);
    expect(d.selfEnabled).toBe(true);
    expect(d.ciFix).toBe(true);
    expect(d.botEnabled).toBe(true);
    expect(d.botProfile).toBe('moss-review');
    expect(draftProblem(d)).toBeNull();
  });

  it('leaves the bot off when no profile exists, so the draft stays sendable', () => {
    const d = launchReviewDraft({}, []);
    expect(d.selfEnabled && d.ciFix).toBe(true);
    expect(d.botEnabled).toBe(false);
    expect(draftProblem(d)).toBeNull();
  });

  it('keeps settings defaults that already switch something on', () => {
    const d = launchReviewDraft({ self: { enabled: false }, ci: { fix: true, maxRounds: 5 } }, ['moss-review']);
    expect(d.selfEnabled).toBe(false);
    expect(d.botEnabled).toBe(false);
    expect(d.ciRounds).toBe(5);
  });
});
