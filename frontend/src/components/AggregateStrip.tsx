import { useState } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { api, ApiError } from '../api/rest';
import { useStore } from '../store/store';
import type { AggregateTaskState, AggregateTaskView, AggregateView, ReviewLoopSummary } from '../store/store';
import { reviewChip } from '../reviewModel';

/** Colour = state, never decoration (CLAUDE.md "Visual style"): the dot is the row's only saturated element. */
const STATE_COLOR: Record<AggregateTaskState, string> = {
  waiting: 'var(--muted)',
  running: 'var(--accent)',
  done: 'var(--green)',
  blocked: 'var(--amber)',
  failed: 'var(--red)',
  in_review: 'var(--accent)',
  pushing: 'var(--accent)',
  awaiting_merge: 'var(--amber)',
  publishing: 'var(--accent)',
  awaiting_version: 'var(--amber)',
  dropped: 'var(--muted)',
};

const STATE_LABEL: Record<AggregateTaskState, string> = {
  waiting: 'waiting', running: 'running', done: 'done', blocked: 'blocked', failed: 'failed',
  in_review: 'in review', pushing: 'pushing the PR', awaiting_merge: 'waiting for the merge', publishing: 'publishing', awaiting_version: 'needs the version',
  dropped: 'dropped',
};

/** The publish chain's prompt: link to the PR, and one field per artifact that still has no version. */
function VersionPrompt({ sessionId, task }: { sessionId: string; task: AggregateTaskView }) {
  const [draft, setDraft] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState('');
  const missing = task.artifacts.filter((a) => !task.versions[a]);
  const save = async (name: string) => {
    const value = (draft[name] ?? '').trim();
    if (!value) return;
    setBusy(name);
    setError('');
    try {
      await api.setTaskVersions(sessionId, task.key, { [name]: value });
      setDraft((d) => ({ ...d, [name]: '' }));
    } catch (e) {
      setError(e instanceof ApiError ? e.message : String(e));
    } finally {
      setBusy(null);
    }
  };
  return (
    <div className="agg-version" onClick={(e) => e.stopPropagation()}>
      {task.prUrl && <div>Pull request: <a href={task.prUrl} target="_blank" rel="noopener noreferrer">{task.prUrl}</a></div>}
      {task.state === 'awaiting_merge' && (
        <div className="agg-hint">{task.needsYou ? 'CI is green — merge it on GitHub.' : 'CI is running — you can merge once it is green.'}</div>
      )}
      {Object.entries(task.versions).map(([n, v]) => <div key={n} className="agg-hint">{n}: version {v}</div>)}
      {missing.map((name) => (
        <div key={name} className="agg-version-row">
          <label>{task.state === 'awaiting_version' ? `Published version of ${name}?` : `Version of ${name} (can be entered now)`}</label>
          <input
            value={draft[name] ?? ''} placeholder="e.g. 2.4.0"
            onChange={(e) => setDraft((d) => ({ ...d, [name]: e.target.value }))}
            onKeyDown={(e) => { if (e.key === 'Enter') void save(name); }}
          />
          <button className={busy === name ? 'pulse' : ''} disabled={busy !== null || !(draft[name] ?? '').trim()} onClick={() => void save(name)}>Save</button>
        </div>
      ))}
      {error && <div className="error-text">{error}</div>}
    </div>
  );
}

const baseName = (path: string) => path.split('/').filter(Boolean).pop() ?? path;

function TaskRow({ sessionId, task, all, onOpen }: { sessionId: string; task: AggregateTaskView; all: AggregateTaskView[]; onOpen: (id: string) => void }) {
  // the child's own cost/state straight from the store, so the row stays live without a fetch
  const cost = useStore((s) => (task.childId ? s.views[task.childId]?.costToDate ?? null : null));
  const childState = useStore((s) => (task.childId ? s.views[task.childId]?.state ?? null : null));
  const unmet = task.state === 'waiting' ? task.dependsOn.filter((k) => all.find((t) => t.key === k)?.state !== 'done') : [];
  const needsYou = childState === 'WAITING_INPUT';
  const inChain = task.publishes && ['awaiting_merge', 'publishing', 'awaiting_version'].includes(task.state);
  return (
    <>
    <div
      className={`agg-row${task.childId ? ' clickable' : ''}${task.state === 'dropped' ? ' dropped' : ''}`}
      title={[task.summary, task.childId ? 'click to open the child session' : null].filter(Boolean).join('\n\n') || undefined}
      onClick={() => task.childId && onOpen(task.childId)}
    >
      <span className="agg-dot" style={{ background: STATE_COLOR[task.state] }} aria-hidden />
      <span className="agg-key">{task.key}</span>
      <span className="agg-meta">{baseName(task.servicePath)}{task.branch ? ` · ${task.branch}` : ''}</span>
      <span className="agg-state">
        {unmet.length > 0 ? `waiting on ${unmet.join(', ')}`
          : task.state === 'dropped' && task.droppedBy ? `replaced by ${task.droppedBy}` : STATE_LABEL[task.state]}
        {needsYou && ' · needs your approval'}
      </span>
      {cost !== null && cost > 0 && <span className="agg-cost">${cost.toFixed(2)}</span>}
    </div>
    {inChain && <VersionPrompt sessionId={sessionId} task={task} />}
    </>
  );
}

/**
 * The aggregate's cross-service summary. Rendered at the top of the transcript's own scroll flow (not in the pinned
 * plan strip): it is long, and pinning it left the conversation squeezed into a small scroll area underneath.
 */
export function AggregateSummary({ summary }: { summary: string }) {
  const [open, setOpen] = useState(true);
  return (
    <div className="agg-summary">
      <button className="agg-summary-head" onClick={() => setOpen((v) => !v)} aria-expanded={open}>
        Cross-service summary <span className="agg-toggle">({open ? 'hide' : 'show'})</span>
      </button>
      {open && (
        <div className="t-text agg-summary-body">
          <ReactMarkdown remarkPlugins={[remarkGfm]}>{summary}</ReactMarkdown>
        </div>
      )}
    </div>
  );
}

/** The aggregate's plan: one row per task, click opens the child (the summary is {@link AggregateSummary}). */
export default function AggregateStrip({ sessionId, aggregate, onOpen, awaitingApproval = false, review = null, onOpenReview }: {
  sessionId: string; aggregate: AggregateView | null; onOpen: (id: string) => void;
  /** phase 28 track X: the aggregate's own cross-service review (integration / contract), null when none is configured */
  review?: ReviewLoopSummary | null;
  onOpenReview?: () => void;
  /** a `plan_children` prompt is open: the plan exists, it just is not stored yet */
  awaitingApproval?: boolean;
}) {
  if (aggregate && aggregate.tasks.length === 0 && aggregate.summary) return null; // only a summary: it shows in the transcript
  if (!aggregate || aggregate.tasks.length === 0) {
    return (
      <div className="agg-strip agg-empty">
        {awaitingApproval
          ? 'A plan is waiting for your approval below — nothing starts until you approve it.'
          : 'No plan yet — the aggregate proposes one child task per service for your approval before anything starts.'}
      </div>
    );
  }
  const done = aggregate.tasks.filter((t) => t.state === 'done').length;
  const live = aggregate.tasks.filter((t) => t.state !== 'dropped').length; // a dropped task left the plan
  return (
    <div className="agg-strip">
      <div className="agg-head">
        <span>Plan</span>
        <span className="agg-progress">{done}/{live} done</span>
      </div>
      {review?.configured && (() => {
        const chip = reviewChip(review.state, review.round, review.maxRounds, true, review.reviewerBlocked);
        return (
          <div className="agg-row clickable" onClick={onOpenReview} title={chip?.title}>
            <span className="agg-dot" style={{ background: chip?.tone === 'attention' ? 'var(--amber)' : chip?.tone === 'error' ? 'var(--red)' : chip?.tone === 'ok' ? 'var(--green)' : chip?.tone === 'active' ? 'var(--accent)' : 'var(--muted)' }} aria-hidden />
            <span className="agg-key">cross-service review</span>
            <span className="agg-meta">integration review of the finished services; contract review of a publisher before its PR</span>
            <span className="agg-state">{chip?.label ?? 'not started'}</span>
          </div>
        );
      })()}
      {aggregate.tasks.map((t) => <TaskRow key={t.key} sessionId={sessionId} task={t} all={aggregate.tasks} onOpen={onOpen} />)}
    </div>
  );
}
