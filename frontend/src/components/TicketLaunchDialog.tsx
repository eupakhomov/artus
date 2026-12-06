import { useEffect, useMemo, useState } from 'react';
import { api, ApiError } from '../api/rest';
import { useBackdropDismiss } from '../hooks/useBackdropDismiss';
import type { BotProfile, ProviderView, ServiceInfo, Template, TicketBoard, TicketLaunchItem, TicketSummary } from '../protocol';
import ReviewConfigFields from './ReviewConfigFields';
import { configFromDraft, draftFromConfig, draftProblem, emptyReviewDraft, summarizeReview } from '../reviewModel';
import type { ReviewDraft } from '../reviewModel';
import { hasOpenWork, launchKind, suggestedServices } from '../ticketBoardModel';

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
  const [reviewDraft, setReviewDraft] = useState<ReviewDraft>(emptyReviewDraft());
  const [reviewOpen, setReviewOpen] = useState(false);
  const [picked, setPicked] = useState<Record<string, string[]>>({});
  const [included, setIncluded] = useState<Record<string, boolean>>(() =>
    Object.fromEntries(tickets.map((t) => [t.ref, !hasOpenWork(t.ref, board.sessions, board.launches)])));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    api.services().then((info) => {
      setServices(info.services);
      const known = info.services.map((s) => s.path);
      setPicked(Object.fromEntries(tickets.map((t) => [t.ref, suggestedServices(t.team, board.teamServices, known)])));
    }).catch(() => setServices([]));
    api.listTemplates().then(setTemplates).catch(() => setTemplates([]));
    api.lastSessionConfig().then((c) => {
      setLastConfig(c as Record<string, unknown>);
      setReviewDraft(draftFromConfig((c as Record<string, unknown>)['review']));
    }).catch(() => undefined);
    api.reviewSettings().then((r) => setBotProfiles(r.botProfiles)).catch(() => undefined);
    api.listProviders().then(setProviders).catch(() => undefined);
  }, [tickets, board.teamServices]);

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
          Each ticket is imported (branch + prompt) and started in the background, one by one, as session slots free up. Model, permissions, MCP, skills and
          the Review loop come from your last session or the template below. One service starts a development session; none or several start an aggregate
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
          {!(template && 'review' in template.config) && (reviewOpen ? (
            <ReviewConfigFields draft={reviewDraft} onChange={setReviewDraft} providers={providers} templates={templates}
                                botProfiles={botProfiles} developerProvider="claude" />
          ) : (
            <>
              <label>Review</label>
              <div className="rv-config">
                <span className="rv-hint" style={{ margin: 0 }}>{summarizeReview(configFromDraft(reviewDraft))}</span>{' '}
                <button type="button" onClick={() => setReviewOpen(true)}>Edit…</button>
              </div>
            </>
          ))}
        </div>
        <div className="tb-rows">
          {tickets.map((t) => {
            const open = hasOpenWork(t.ref, board.sessions, board.launches);
            const list = picked[t.ref] ?? [];
            return (
              <div key={t.ref} className={`tb-row${included[t.ref] ? '' : ' off'}`}>
                <label className="tb-row-head">
                  <input type="checkbox" checked={!!included[t.ref]} onChange={(e) => setIncluded((c) => ({ ...c, [t.ref]: e.target.checked }))} />
                  <strong>{t.ref}</strong> <span className="tb-title">{t.title}</span>
                  {open && <span className="chip mode-plan" title="this ticket already has an open session or a pending launch">already has a session</span>}
                  <span className="chip">{launchKind(list) === 'development' ? 'development' : list.length === 0 ? 'aggregate · decides services' : `aggregate · ${list.length} services`}</span>
                </label>
                {included[t.ref] && (
                  <div className="tb-services">
                    {services.length === 0 && <span className="rv-hint">no services found under the ecosystem root</span>}
                    {services.map((s) => (
                      <label key={s.path} className={`chip clickable${list.includes(s.path) ? ' selected' : ''}`} title={s.path}>
                        <input type="checkbox" hidden checked={list.includes(s.path)} onChange={() => toggleService(t.ref, s.path)} />
                        {s.name}
                      </label>
                    ))}
                  </div>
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
