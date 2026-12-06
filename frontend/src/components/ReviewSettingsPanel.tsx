import { useEffect, useState } from 'react';
import { api, ApiError } from '../api/rest';
import type { BotProfile, BotTemplate, FindingsStrategyInfo, ProviderView, Template } from '../protocol';
import ReviewConfigFields from './ReviewConfigFields';
import { configFromDraft, draftFromConfig } from '../reviewModel';
import type { ReviewDraft } from '../reviewModel';

const blankProfile = (): BotProfile => ({
  name: '', logins: [], firstRound: 'on_open', rerun: 'on_push', triggerComment: null, doneSignal: 'review', checkRunName: null,
  quietSeconds: 60, timeoutMinutes: 30, cleanPattern: null, findingsStrategy: 'all', findingsParams: {},
});

/**
 * Settings → Review (phase 28 proposal 8/9): the defaults the create dialog seeds its Review group from, and the PR-bot
 * profiles — who counts as the bot, what starts a round, how its output is read into findings (a strategy + parameters).
 */
export default function ReviewSettingsPanel() {
  const [defaults, setDefaults] = useState<ReviewDraft | null>(null);
  const [profiles, setProfiles] = useState<BotProfile[]>([]);
  const [templates, setTemplates] = useState<BotTemplate[]>([]);
  const [strategies, setStrategies] = useState<FindingsStrategyInfo[]>([]);
  const [providers, setProviders] = useState<ProviderView[]>([]);
  const [sessionTemplates, setSessionTemplates] = useState<Template[]>([]);
  const [editing, setEditing] = useState<number | null>(null);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState<string | null>(null);
  const [savedAt, setSavedAt] = useState(0);

  useEffect(() => {
    api.reviewSettings().then((r) => {
      setDefaults(draftFromConfig(r.defaults));
      setProfiles(r.botProfiles);
      setTemplates(r.templates);
      setStrategies(r.strategies);
    }).catch((e) => setError(e instanceof ApiError ? e.message : String(e)));
    api.listProviders().then(setProviders).catch(() => undefined);
    api.listTemplates().then(setSessionTemplates).catch(() => undefined);
  }, []);

  const save = async (what: string, patch: { defaults?: Record<string, unknown>; botProfiles?: BotProfile[] }) => {
    setSaving(what);
    setError('');
    try {
      const next = await api.saveReviewSettings(patch);
      setDefaults(draftFromConfig(next.defaults));
      setProfiles(next.botProfiles);
      setSavedAt(Date.now());
      return true;
    } catch (e) {
      setError(e instanceof ApiError ? e.message : String(e));
      return false;
    } finally {
      setSaving(null);
    }
  };

  const small = { color: 'var(--muted)', fontSize: 'calc(12px * var(--font-scale))' } as const;
  const edit = editing !== null ? profiles[editing] ?? null : null;
  const setEdit = (p: BotProfile) => setProfiles((all) => all.map((x, i) => (i === editing ? p : x)));
  const strategy = strategies.find((s) => s.id === edit?.findingsStrategy);

  return (
    <>
      <h3 className="settings-h">Review</h3>
      <div style={{ ...small, marginBottom: 8 }}>
        Review loops: an agent-requested review of its committed work by a second session, then the pull request (Artus pushes and
        opens it as you, never merges), then PR-bot rounds and failing CI sent back to the agent. These are the defaults the create
        dialog starts from; each session keeps its own snapshot.
      </div>
      {error && <div className="error-text">{error}</div>}
      <div className="form-grid">
        {defaults && (
          <ReviewConfigFields draft={defaults} onChange={setDefaults} providers={providers} templates={sessionTemplates}
                              botProfiles={profiles} developerProvider="claude" />
        )}
        <span />
        <div>
          <button className={`primary ${saving === 'defaults' ? 'pulse' : ''}`} disabled={saving !== null || !defaults}
                  onClick={() => defaults && void save('defaults', { defaults: configFromDraft(defaults) ?? {} })}>Save defaults</button>
          {savedAt > 0 && !saving && <span style={{ ...small, marginLeft: 8 }}>saved</span>}
        </div>
      </div>

      <h3 className="settings-h">PR bot profiles</h3>
      <div style={{ ...small, marginBottom: 6 }}>
        A profile says who the bot is, what starts a round (on open, on push, or a trigger comment such as <code>/review</code>), when a round is over,
        and how its output becomes findings. Bots lay their output out differently — pick the strategy that matches yours after looking at one of its pull requests.
      </div>
      {profiles.map((p, i) => (
        <div key={i} className="rv-profile-row">
          <b style={{ flex: 'none', whiteSpace: 'nowrap' }}>{p.name || '(unnamed)'}</b>
          <span style={small}>{p.logins.join(', ')} · first: {p.firstRound} · rerun: {p.rerun}{p.triggerComment ? ` (${p.triggerComment})` : ''} · findings: {p.findingsStrategy}</span>
          <span style={{ flex: 1 }} />
          <button onClick={() => setEditing(editing === i ? null : i)}>{editing === i ? 'Close' : 'Edit'}</button>
          <button className="danger" onClick={() => { setEditing(null); setProfiles((all) => all.filter((_, j) => j !== i)); }}>Remove</button>
        </div>
      ))}
      <div style={{ display: 'flex', gap: 6, margin: '6px 0', flexWrap: 'wrap', alignItems: 'center' }}>
        <button onClick={() => { setProfiles((all) => [...all, blankProfile()]); setEditing(profiles.length); }}>Add profile</button>
        <select value="" onChange={(e) => {
          const t = templates.find((x) => x.id === e.target.value);
          if (t) { setProfiles((all) => [...all, { ...t.profile }]); setEditing(profiles.length); }
        }} title="starting points — check the logins and the findings strategy against a real pull request of that bot">
          <option value="">New profile from template…</option>
          {templates.map((t) => <option key={t.id} value={t.id} title={t.description}>{t.label}</option>)}
        </select>
        <button className={`primary ${saving === 'profiles' ? 'pulse' : ''}`} disabled={saving !== null}
                onClick={async () => { if (await save('profiles', { botProfiles: profiles })) setEditing(null); }}>Save profiles</button>
      </div>
      {edit && (
        <div className="form-grid rv-profile-edit">
          <label>Name</label>
          <input value={edit.name} onChange={(e) => setEdit({ ...edit, name: e.target.value })} />
          <label title="whose reviews and comments count — GitHub logins, e.g. my-bot[bot]">Logins</label>
          <input value={edit.logins.join(', ')} onChange={(e) => setEdit({ ...edit, logins: e.target.value.split(',').map((x) => x.trim()).filter(Boolean) })} />
          <label>First round</label>
          <select value={edit.firstRound} onChange={(e) => setEdit({ ...edit, firstRound: e.target.value as BotProfile['firstRound'] })}>
            <option value="on_open">the bot reviews by itself when the PR opens</option>
            <option value="on_push">the bot reviews on push</option>
            <option value="comment">Artus posts the trigger comment</option>
          </select>
          <label>Later rounds</label>
          <select value={edit.rerun} onChange={(e) => setEdit({ ...edit, rerun: e.target.value as BotProfile['rerun'] })}>
            <option value="on_push">the bot re-reviews every push</option>
            <option value="comment">Artus posts the trigger comment after pushing</option>
            <option value="none">one round only</option>
          </select>
          {(edit.firstRound === 'comment' || edit.rerun === 'comment') && (
            <>
              <label>Trigger comment</label>
              <input value={edit.triggerComment ?? ''} placeholder="/review" onChange={(e) => setEdit({ ...edit, triggerComment: e.target.value })}
                     title="posted as you; a fixed single line — never agent-written text" />
            </>
          )}
          <label>Round is over when</label>
          <select value={edit.doneSignal} onChange={(e) => setEdit({ ...edit, doneSignal: e.target.value as BotProfile['doneSignal'] })}>
            <option value="review">the bot has posted a PR review</option>
            <option value="check_run">a named check run has completed</option>
          </select>
          {edit.doneSignal === 'check_run' && (
            <>
              <label>Check run name</label>
              <input value={edit.checkRunName ?? ''} onChange={(e) => setEdit({ ...edit, checkRunName: e.target.value })} />
            </>
          )}
          <label title="wait this long after the bot's last activity for inline comments to land">Quiet period (s)</label>
          <input type="number" min={0} max={3600} style={{ width: 90 }} value={edit.quietSeconds} onChange={(e) => setEdit({ ...edit, quietSeconds: Number(e.target.value) })} />
          <label>Timeout (min)</label>
          <input type="number" min={1} max={240} style={{ width: 90 }} value={edit.timeoutMinutes} onChange={(e) => setEdit({ ...edit, timeoutMinutes: Number(e.target.value) })} />
          <label title="regex: a bot comment matching it is the bot's 'no findings' answer">"No findings" pattern</label>
          <input value={edit.cleanPattern ?? ''} placeholder="optional regex" onChange={(e) => setEdit({ ...edit, cleanPattern: e.target.value })} />
          <label>Findings are</label>
          <div>
            <select value={edit.findingsStrategy} onChange={(e) => setEdit({ ...edit, findingsStrategy: e.target.value, findingsParams: {} })}>
              {strategies.map((s) => <option key={s.id} value={s.id}>{s.label}</option>)}
            </select>
            {strategy && <div style={small}>{strategy.description}</div>}
            {strategy?.params.map((param) => (
              <div key={param.name} style={{ marginTop: 4 }}>
                <input value={edit.findingsParams[param.name] ?? ''} placeholder={`${param.name}${param.required ? '' : ' (optional)'}`}
                       title={param.description} onChange={(e) => setEdit({ ...edit, findingsParams: { ...edit.findingsParams, [param.name]: e.target.value } })} />
                <div style={small}>{param.description}</div>
              </div>
            ))}
          </div>
        </div>
      )}
    </>
  );
}
