import { useEffect, useState } from 'react';
import { api, ApiError } from '../api/rest';
import type { AutoConfig, AutoMatchedTicket, AutoMode } from '../protocol';
import { configProblem, draftFromFilter, emptyFilterDraft, filterFromDraft } from '../autoModel';
import type { FilterDraft } from '../autoModel';

const MODES: { id: AutoMode; label: string; ready: boolean }[] = [
  { id: 'off', label: 'off — nothing is polled', ready: true },
  { id: 'shadow', label: 'shadow — triage only, nothing is written or started', ready: true },
  { id: 'approve', label: 'approve — a click on the board starts sessions or posts questions', ready: true },
  { id: 'auto', label: 'auto — posts questions and starts sessions without a click (confident verdicts only)', ready: true },
];

/**
 * Settings → Auto mode (phase 29): which Linear tickets the poller picks up, how the router judges them, and the limits. Gate S
 * (shadow): triage only — the session/Linear parts of the config arrive with gates P and A.
 */
export default function AutoSettingsPanel() {
  const [config, setConfig] = useState<AutoConfig | null>(null);
  const [filters, setFilters] = useState<FilterDraft[]>([]);
  const [problems, setProblems] = useState<string[]>([]);
  const [toolNames, setToolNames] = useState<string[]>([]);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const [savedAt, setSavedAt] = useState(0);
  const [matched, setMatched] = useState<AutoMatchedTicket[] | null>(null);
  const [testing, setTesting] = useState(false);

  const adopt = (view: { config: AutoConfig; problems: string[]; toolNames: string[] }) => {
    setConfig(view.config);
    setFilters(view.config.filters.map(draftFromFilter));
    setProblems(view.problems);
    setToolNames(view.toolNames);
  };

  useEffect(() => {
    api.autoSettings().then(adopt).catch((e) => setError(e instanceof ApiError ? e.message : String(e)));
  }, []);

  if (!config) {
    return (<><h3 className="settings-h">Auto mode</h3>{error ? <div className="error-text">{error}</div> : <div className="rv-hint">Loading…</div>}</>);
  }

  const patch = <K extends keyof AutoConfig>(key: K, value: AutoConfig[K]) => setConfig({ ...config, [key]: value });
  const draftConfig = (): AutoConfig => ({ ...config, filters: filters.map(filterFromDraft) });
  const hint = configProblem(draftConfig());

  const save = async () => {
    setError('');
    setSaving(true);
    try {
      const next = draftConfig();
      adopt(await api.saveAutoSettings(next));
      setSavedAt(Date.now());
    } catch (e) {
      setError(e instanceof ApiError ? e.message : String(e));
    } finally {
      setSaving(false);
    }
  };

  const test = async () => {
    setError('');
    setTesting(true);
    setMatched(null);
    try {
      // the preview reads the SAVED filters — save first so what is shown is what will be polled
      adopt(await api.saveAutoSettings(draftConfig()));
      setMatched(await api.autoPreview());
    } catch (e) {
      setError(e instanceof ApiError ? e.message : String(e));
    } finally {
      setTesting(false);
    }
  };

  const toggleTool = (name: string) => {
    const tools = config.router.tools.includes(name) ? config.router.tools.filter((t) => t !== name) : [...config.router.tools, name];
    patch('router', { ...config.router, tools });
  };
  const setFilter = (i: number, part: Partial<FilterDraft>) => setFilters(filters.map((f, j) => (j === i ? { ...f, ...part } : f)));
  const small = { color: 'var(--muted)', fontSize: 'calc(12px * var(--font-scale))' } as const;

  return (
    <>
      <h3 className="settings-h">Auto mode</h3>
      <div style={{ ...small, marginBottom: 8 }}>
        Artus picks up Linear tickets that match a filter and a router session judges each one: enough information to start (with a
        definition of done), questions for the author, or not code work. The label in the filter is the human act that hands a ticket over.
        Routers run in Docker, read-only, and may use the tools below to check a ticket's claims against the code and the data.
      </div>
      <div className="form-grid">
        <label>Mode</label>
        <select value={config.mode} onChange={(e) => patch('mode', e.target.value as AutoMode)}>
          {MODES.map((m) => <option key={m.id} value={m.id} disabled={!m.ready}>{m.label}</option>)}
        </select>
        {config.mode !== 'off' && problems.length > 0 && (
          <div className="error-text" style={{ gridColumn: '2 / -1' }}>{problems.map((p) => <div key={p}>{p}</div>)}</div>
        )}

        <label>Filters</label>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 6, minWidth: 0 }}>
          {filters.map((f, i) => (
            <div key={i} className="rv-profile-row" style={{ flexWrap: 'wrap' }}>
              <input style={{ width: 90 }} placeholder="team" title="team key or name" value={f.team} onChange={(e) => setFilter(i, { team: e.target.value })} />
              <input style={{ width: 120 }} placeholder="project" title="project name" value={f.project} onChange={(e) => setFilter(i, { project: e.target.value })} />
              <input style={{ width: 130 }} placeholder="labels (all)" title="comma-separated; a ticket needs every one" value={f.labels} onChange={(e) => setFilter(i, { labels: e.target.value })} />
              <input style={{ width: 170 }} placeholder="states" title="workflow state types: triage, backlog, unstarted, started" value={f.states} onChange={(e) => setFilter(i, { states: e.target.value })} />
              <button onClick={() => setFilters(filters.filter((_, j) => j !== i))} title="remove this filter">Remove</button>
            </div>
          ))}
          <div><button onClick={() => setFilters([...filters, emptyFilterDraft()])}>Add filter</button></div>
          <div style={small}>team and/or project (leave both empty to match the label in every team and project), plus at least one label; states are Linear workflow state <em>types</em> (default: unstarted, backlog).</div>
        </div>

        <label>Poll every</label>
        <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
          <input type="number" min={5} style={{ width: 80 }} value={config.pollMinutes} onChange={(e) => patch('pollMinutes', Number(e.target.value))} />
          <span style={small}>minutes (at least 5); a ticket is looked at again only when its text or someone else's comments change</span>
        </div>

        <label>Router</label>
        <div style={{ display: 'flex', gap: 6, alignItems: 'center', flexWrap: 'wrap' }}>
          <select value={config.router.model} onChange={(e) => patch('router', { ...config.router, model: e.target.value })} title="model tier">
            <option value="cheap">cheap</option>
            <option value="standard">standard</option>
            <option value="premium">premium</option>
          </select>
          <select value={config.router.effort} onChange={(e) => patch('router', { ...config.router, effort: e.target.value })} title="effort">
            {['low', 'medium', 'high', 'xhigh', 'max'].map((x) => <option key={x} value={x}>{x} effort</option>)}
          </select>
        </div>

        <label>Router tools</label>
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 10 }}>
          {toolNames.length === 0 && <span style={small}>no tools in the catalog yet (Settings → Tools)</span>}
          {toolNames.map((n) => (
            <label key={n} style={{ display: 'inline-flex', gap: 5, alignItems: 'center', cursor: 'pointer' }}>
              <input type="checkbox" checked={config.router.tools.includes(n)} onChange={() => toggleTool(n)} /> {n}
            </label>
          ))}
        </div>

        <label>Limits</label>
        <div style={{ display: 'flex', gap: 10, alignItems: 'center', flexWrap: 'wrap' }}>
          <span style={small}>routers at once</span>
          <input type="number" min={1} style={{ width: 60 }} value={config.limits.maxRouters ?? config.limits.maxInFlight} onChange={(e) => patch('limits', { ...config.limits, maxRouters: Number(e.target.value) })} />
          <span style={small}>sessions without a PR</span>
          <input type="number" min={1} style={{ width: 60 }} value={config.limits.maxInFlight} onChange={(e) => patch('limits', { ...config.limits, maxInFlight: Number(e.target.value) })} />
          <span style={small}>queued starts</span>
          <input type="number" min={1} style={{ width: 60 }} value={config.limits.queueLimit} onChange={(e) => patch('limits', { ...config.limits, queueLimit: Number(e.target.value) })} />
          <span style={small}>slots kept free</span>
          <input type="number" min={0} style={{ width: 60 }} value={config.limits.reserveSlots} onChange={(e) => patch('limits', { ...config.limits, reserveSlots: Number(e.target.value) })} />
          <span style={small}>$ per day</span>
          <input type="number" min={1} style={{ width: 80 }} value={config.limits.dailyBudgetUsd} onChange={(e) => patch('limits', { ...config.limits, dailyBudgetUsd: Number(e.target.value) })} />
        </div>

        <label>Linear</label>
        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
          <input style={{ width: 130 }} placeholder="needs-info label" title="label added when questions are posted" value={config.linear.needsInfoLabel}
            onChange={(e) => patch('linear', { ...config.linear, needsInfoLabel: e.target.value })} />
          <input style={{ width: 100 }} placeholder="started" title="workflow state type a started ticket moves to" value={config.linear.startedState}
            onChange={(e) => patch('linear', { ...config.linear, startedState: e.target.value })} />
          <label style={{ display: 'inline-flex', gap: 5, alignItems: 'center', cursor: 'pointer' }}>
            <input type="checkbox" checked={config.linear.assignOnStart} onChange={(e) => patch('linear', { ...config.linear, assignOnStart: e.target.checked })} /> assign to me on start
          </label>
        </div>

        <label>Sessions</label>
        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
          <select value={config.session.permissionMode} onChange={(e) => patch('session', { ...config.session, permissionMode: e.target.value })} title="permission mode of started sessions (they always run in Docker)">
            <option value="bypassPermissions">bypass permissions</option>
            <option value="acceptEdits">accept edits</option>
            <option value="default">ask</option>
          </select>
          <span style={small}>$ budget per session</span>
          <input type="number" min={0} style={{ width: 80 }} placeholder="none" value={config.session.costBudgetUsd ?? ''}
            onChange={(e) => patch('session', { ...config.session, costBudgetUsd: e.target.value === '' ? null : Number(e.target.value) })} />
          <span style={small}>started sessions always run in Docker; one service with enough confidence starts a session, anything else starts an aggregate</span>
        </div>

        <label>Rubric</label>
        <textarea rows={8} value={config.rubric} onChange={(e) => patch('rubric', e.target.value)} title="what the router checks a ticket against" />

        <label />
        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
          <button className={`primary ${saving ? 'pulse' : ''}`} disabled={saving || !!hint} title={hint ?? undefined} onClick={() => void save()}>Save</button>
          <button className={testing ? 'pulse' : ''} disabled={testing || filters.length === 0 || !!hint} onClick={() => void test()} title="saves, then lists what the filters match right now — queues nothing">Test filters</button>
          {hint && <span style={small}>{hint}</span>}
          {!hint && savedAt > 0 && <span style={small}>saved</span>}
        </div>
        {error && <div className="error-text" style={{ gridColumn: '2 / -1' }}>{error}</div>}
        {matched && (
          <div style={{ gridColumn: '2 / -1', display: 'flex', flexDirection: 'column', gap: 3 }}>
            <div style={small}>{matched.length === 0 ? 'no ticket matches right now' : `${matched.length} ticket(s) match right now`}</div>
            {matched.map((m) => (
              <div key={m.ref} className="rv-profile-row">
                <strong>{m.ref}</strong> <span style={{ minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{m.title}</span>
                <span className="chip">{m.state}</span>
                {m.assignedToOther && <span className="chip rv-attention" title="assigned to someone else — auto mode leaves it alone">assigned to someone else</span>}
              </div>
            ))}
          </div>
        )}
      </div>
    </>
  );
}
