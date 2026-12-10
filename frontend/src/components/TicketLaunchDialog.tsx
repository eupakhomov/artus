import { useEffect, useMemo, useRef, useState } from 'react';
import { api, ApiError } from '../api/rest';
import { useBackdropDismiss } from '../hooks/useBackdropDismiss';
import type { BotProfile, ProviderView, ServiceInfo, Template, TicketBoard, TicketLaunchItem, TicketSummary } from '../protocol';
import ReviewConfigFields from './ReviewConfigFields';
import { configFromDraft, draftProblem, launchReviewDraft, summarizeReview } from '../reviewModel';
import type { ReviewDraft } from '../reviewModel';
import { hasOpenWork, launchKind, serviceMatches, suggestedServices } from '../ticketBoardModel';

/**
 * Starts sessions for the ticket board's selection (phase 28 track T). The shared config is seeded exactly like a quick session
 * (the last session's config, or a template, plus the Review block); each ticket picks its services — one service is a development
 * session, none or several an aggregate. Nothing is imported here: the backend queue imports and starts them one by one.
 */
export default function TicketLaunchDialog({ tickets, board, onLaunched, onCancel }: {
  tickets: TicketSummary[];
  board: TicketBoard;
  onLaunched: () => void;
  onCancel: () => void;
}) {
  const [services, setServices] = useState<ServiceInfo[]>([]);
  const [templates, setTemplates] = useState<Template[]>([]);
  const [templateId, setTemplateId] = useState('');
  const [providers, setProviders] = useState<ProviderView[]>([]);
  const [botProfiles, setBotProfiles] = useState<BotProfile[]>([]);
  const [lastConfig, setLastConfig] = useState<Record<string, unknown>>({});
  const [reviewDraft, setReviewDraft] = useState<ReviewDraft>(() => launchReviewDraft(null, []));
  const [serviceFilters, setServiceFilters] = useState<Record<string, string>>({});
  const [picked, setPicked] = useState<Record<string, string[]>>({});
  const [included, setIncluded] = useState<Record<string, boolean>>(() =>
    Object.fromEntries(tickets.map((t) => [t.ref, !hasOpenWork(t.ref, board.sessions, board.launches)])));
  const [childPermission, setChildPermission] = useState('bypassPermissions');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  // Seeded once, from the tickets/board as they were when the dialog opened: the board re-polls every 10 s and hands us new
  // arrays each time — re-seeding on that would silently reset every service the user picked (and the review choices).
  const opened = useRef({ tickets, teamServices: board.teamServices });
  useEffect(() => {
    const { tickets: initial, teamServices } = opened.current;
    api.services().then((info) => {
      setServices(info.services);
      const known = info.services.map((s) => s.path);
      setPicked((cur) => Object.fromEntries(initial.map((t) => [t.ref, cur[t.ref] ?? suggestedServices(t.team, teamServices, known)])));
    }).catch(() => setServices([]));
    api.listTemplates().then(setTemplates).catch(() => setTemplates([]));
    api.lastSessionConfig().then((c) => setLastConfig(c as Record<string, unknown>)).catch(() => undefined);
    api.reviewSettings().then((r) => {
      setBotProfiles(r.botProfiles);
      setReviewDraft(launchReviewDraft(r.defaults, r.botProfiles.map((p) => p.name)));
    }).catch(() => undefined);
    api.listProviders().then(setProviders).catch(() => undefined);
  }, []);

  const template = templates.find((t) => t.id === templateId) ?? null;
  const chosen = tickets.filter((t) => included[t.ref]);
  const backdrop = useBackdropDismiss(() => { if (!busy) onCancel(); });

  const toggleService = (ref: string, path: string) =>
    setPicked((cur) => {
      const list = cur[ref] ?? [];
      return { ...cur, [ref]: list.includes(path) ? list.filter((p) => p !== path) : [...list, path] };
    });

  const counts = useMemo(() => {
    let dev = 0;
    let agg = 0;
    chosen.forEach((t) => (launchKind(picked[t.ref] ?? []) === 'development' ? dev++ : agg++));
    return { dev, agg };
  }, [chosen, picked]);

  const launch = async () => {
    setError('');
    setBusy(true);
    try {
      const overrides: Record<string, unknown> = { ...lastConfig };
      if (template) {
        for (const key of Object.keys(template.config)) delete overrides[key];
        delete overrides['skillSources'];
        delete overrides['agentSources'];
      }
      if (!(template && 'review' in template.config)) {
        const problem = draftProblem(reviewDraft);
        if (problem) throw new Error(problem);
        overrides['review'] = configFromDraft(reviewDraft);
      }
      delete overrides['ticketRef'];
      overrides['childPermissionMode'] = childPermission;
      overrides['kickoffPrompt'] = '';
      const items: TicketLaunchItem[] = chosen.map((t) => ({ ticketRef: t.ref, title: t.title, team: t.team ?? null, servicePaths: picked[t.ref] ?? [] }));
      await api.launchTickets(items, overrides, template?.id ?? null);
      onLaunched();
    } catch (e) {
      setError(e instanceof ApiError ? `${e.status}: ${e.message}` : e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="modal-backdrop" {...backdrop}>
      <div className="modal tb-launch" onClick={(e) => e.stopPropagation()}>
        <h2>Start sessions for {chosen.length} ticket{chosen.length === 1 ? '' : 's'}</h2>
        <p style={{ color: 'var(--muted)' }}>
          Each ticket is imported (branch + prompt) and started in the background, one by one, as session slots free up. Model, permissions,
          MCP and skills come from your last session or the template below; the Review loop is set here (on by default). One service starts a development session; none or several start an aggregate
          that plans one child per service (you approve its plan).
        </p>
        <div className="form-grid">
          {templates.length > 0 && (
            <>
              <label>Template</label>
              <select value={templateId} onChange={(e) => setTemplateId(e.target.value)}>
                <option value="">— last session —</option>
                {templates.map((t) => <option key={t.id} value={t.id}>{t.name}</option>)}
              </select>
            </>
          )}
        </div>
        {counts.agg > 0 && (
          <div className="form-grid">
            <label>Aggregate children</label>
            <select value={childPermission} onChange={(e) => setChildPermission(e.target.value)}
                    title="The permission mode the child sessions of the aggregates start in (the aggregates themselves never bypass permissions)">
              <option value="bypassPermissions">Bypass permissions — no prompts</option>
              <option value="acceptEdits">Accept edits — still asks for commands</option>
              <option value="default">Default — asks for edits and commands</option>
            </select>
          </div>
        )}
        {!(template && 'review' in template.config) && (
          <details className="advanced-toggle">
            <summary>Review — {summarizeReview(configFromDraft(reviewDraft))}</summary>
            <div className="form-grid">
              <ReviewConfigFields draft={reviewDraft} onChange={setReviewDraft} providers={providers} templates={templates}
                                  botProfiles={botProfiles} developerProvider="claude" />
            </div>
          </details>
        )}
        <div className="tb-rows">
          {tickets.map((t) => {
            const open = hasOpenWork(t.ref, board.sessions, board.launches);
            const list = picked[t.ref] ?? [];
            const filter = serviceFilters[t.ref] ?? '';
            return (
              <div key={t.ref} className={`tb-row${included[t.ref] ? '' : ' off'}`}>
                <label className="tb-row-head">
                  <input type="checkbox" checked={!!included[t.ref]} onChange={(e) => setIncluded((c) => ({ ...c, [t.ref]: e.target.checked }))} />
                  <strong>{t.ref}</strong> <span className="tb-title">{t.title}</span>
                  {open && <span className="chip mode-plan" title="this ticket already has an open session or a pending launch">already has a session</span>}
                  <span className="chip">{launchKind(list) === 'development' ? 'development' : list.length === 0 ? 'aggregate · decides services' : `aggregate · ${list.length} services`}</span>
                </label>
                {included[t.ref] && (
                  <>
                  {services.length > 0 && (
                    <div className="tb-services-head">
                      <input className="tb-service-filter" type="search" value={filter} placeholder="Filter services…"
                             onChange={(e) => setServiceFilters((c) => ({ ...c, [t.ref]: e.target.value }))}
                             title="show only the services whose name contains this text (picked services stay visible)" />
                    </div>
                  )}
                  <div className="tb-services">
                    {services.length === 0 && <span className="rv-hint">no services found under the ecosystem root</span>}
                    {services.filter((s) => serviceMatches(s.name, filter) || list.includes(s.path)).map((s) => (
                      <label key={s.path} className={`chip clickable${list.includes(s.path) ? ' selected' : ''}`} title={s.path}>
                        <input type="checkbox" hidden checked={list.includes(s.path)} onChange={() => toggleService(t.ref, s.path)} />
                        {s.name}
                      </label>
                    ))}
                  </div>
                  </>
                )}
              </div>
            );
          })}
        </div>
        {error && <div className="error-text">{error}</div>}
        <div className="modal-actions">
          <span style={{ color: 'var(--muted)', marginRight: 'auto' }}>{counts.dev} development · {counts.agg} aggregate</span>
          <button onClick={onCancel} disabled={busy}>Cancel</button>
          <button className={`primary${busy ? ' pulse' : ''}`} disabled={busy || chosen.length === 0} onClick={() => void launch()}>Launch</button>
        </div>
      </div>
    </div>
  );
}
