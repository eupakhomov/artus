import { configFromDraft, summarizeReview } from '../reviewModel';
import type { ReviewDraft } from '../reviewModel';
import type { BotProfile, ProviderView, Template } from '../protocol';

const row: React.CSSProperties = { display: 'flex', alignItems: 'center', gap: 6, fontWeight: 'normal' };

/**
 * The "Review" group of the create dialog, the quick-session dialog and the template editor (phase 28 proposal 20).
 * Renders label/content pairs for the dialogs' two-column grid. Nothing here sends anything: the parent turns the draft
 * into the `review` override with {@link configFromDraft}.
 */
export default function ReviewConfigFields({ draft, onChange, providers, templates, botProfiles, developerProvider, aggregate = false }: {
  draft: ReviewDraft;
  onChange: (next: ReviewDraft) => void;
  providers: ProviderView[];
  /** session templates, for the reviewer's skills/agents/instructions */
  templates: Template[];
  botProfiles: BotProfile[];
  /** the developer's own provider — the reviewer uses it unless one is picked */
  developerProvider: string;
  /** an aggregate session: the self-review is the cross-service review of its finished tasks, bot and CI apply to its children's PRs */
  aggregate?: boolean;
}) {
  const set = (patch: Partial<ReviewDraft>) => onChange({ ...draft, ...patch });
  const reviewerProvider = draft.provider || developerProvider;
  const models = providers.find((p) => p.id === reviewerProvider)?.capabilities.models ?? [];
  const num = (value: string, fallback: number) => Math.min(10, Math.max(1, Number(value) || fallback));
  const anything = !!configFromDraft(draft);
  return (
    <>
      <label style={{ alignSelf: 'start' }} title="an agent-requested review of the committed work by a second session, then the pull request, then the PR bot and CI">Review</label>
      <div className="rv-config">
        <label style={row}>
          <input type="checkbox" checked={draft.selfEnabled} onChange={(e) => set({ selfEnabled: e.target.checked })} />
          {aggregate ? 'Cross-service review — a reviewer checks the finished services together (and a publisher\'s contract before its PR opens)' : 'Self-review — a reviewer session checks the committed work before the pull request'}
        </label>
        {draft.selfEnabled && (
          <div className="rv-sub">
            <select value={draft.provider} onChange={(e) => set({ provider: e.target.value, model: '' })} title="reviewer provider — a different model catches different mistakes">
              <option value="">same provider ({developerProvider})</option>
              {providers.map((p) => <option key={p.id} value={p.id}>{p.id}</option>)}
            </select>
            <input list="rv-models" value={draft.model} onChange={(e) => set({ model: e.target.value })} placeholder="model (empty = provider default)" />
            <datalist id="rv-models">{models.map((m) => <option key={m.id} value={m.id}>{m.label}</option>)}</datalist>
            <select value={draft.effort} onChange={(e) => set({ effort: e.target.value })} title="reviewer effort">
              <option value="">effort: default</option>
              {['low', 'medium', 'high', 'xhigh', 'max'].map((e) => <option key={e} value={e}>{e}</option>)}
            </select>
            <select value={draft.templateId} onChange={(e) => set({ templateId: e.target.value })} title="a template whose skills, agents and instructions the reviewer gets">
              <option value="">reviewer template: none</option>
              {templates.map((t) => <option key={t.id} value={t.id}>{t.name}</option>)}
            </select>
            <label style={row}>rounds
              <input type="number" min={1} max={10} style={{ width: 54 }} value={draft.selfRounds} onChange={(e) => set({ selfRounds: num(e.target.value, 2) })} />
            </label>
          </div>
        )}
        {anything && (
          <label style={row} title="Artus pushes the branch and opens the PR as you, without a prompt — the stored config is the approval. It never merges.">
            {aggregate ? 'Open every child\'s PR when done' : 'Open the PR when done'}
            <select value={draft.openPr} onChange={(e) => set({ openPr: e.target.value as 'auto' | 'manual' })}>
              <option value="auto">auto — Artus pushes and opens it as you</option>
              <option value="manual">manual — I open it</option>
            </select>
          </label>
        )}
        <label style={row}>
          <input type="checkbox" checked={draft.botEnabled} onChange={(e) => set({ botEnabled: e.target.checked })} />
          {aggregate ? 'Wait for the PR bot on each child\'s PR — its comments go to that child, Artus pushes the fixes' : 'Wait for the PR bot — its comments go to the agent, Artus pushes the fixes and asks for another round'}
        </label>
        {draft.botEnabled && (
          <div className="rv-sub">
            <select value={draft.botProfile} onChange={(e) => set({ botProfile: e.target.value })} title="bot profiles are edited in Settings → Review">
              <option value="">— pick a bot profile —</option>
              {botProfiles.map((p) => <option key={p.name} value={p.name}>{p.name}</option>)}
            </select>
            <label style={row}>rounds
              <input type="number" min={1} max={10} style={{ width: 54 }} value={draft.botRounds} onChange={(e) => set({ botRounds: num(e.target.value, 2) })} />
            </label>
          </div>
        )}
        <label style={row} title="needs Settings → PR checks on">
          <input type="checkbox" checked={draft.ciFix} onChange={(e) => set({ ciFix: e.target.checked })} />
          {aggregate ? 'Fix failing CI on each child\'s PR (a publisher\'s CI stays with its publish chain)' : 'Fix failing CI — the failed checks and their log tails go back to the agent'}
        </label>
        {draft.ciFix && (
          <div className="rv-sub">
            <label style={row}>rounds
              <input type="number" min={1} max={10} style={{ width: 54 }} value={draft.ciRounds} onChange={(e) => set({ ciRounds: num(e.target.value, 3) })} />
            </label>
          </div>
        )}
        {anything && (
          <label style={row} title="each round's findings wait on a card: untick or edit them, then send them to the agent">
            <input type="checkbox" checked={draft.pauseBeforeFix} onChange={(e) => set({ pauseBeforeFix: e.target.checked })} />
            Pause before fixing — I review the findings before the agent sees them
          </label>
        )}
        {anything && <div className="rv-hint">{summarizeReview(configFromDraft(draft))}</div>}
      </div>
    </>
  );
}
