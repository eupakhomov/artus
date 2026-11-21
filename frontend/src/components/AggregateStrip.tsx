import { useState } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { useStore } from '../store/store';
import type { AggregateTaskState, AggregateTaskView, AggregateView } from '../store/store';

/** Colour = state, never decoration (CLAUDE.md "Visual style"): the dot is the row's only saturated element. */
const STATE_COLOR: Record<AggregateTaskState, string> = {
  waiting: 'var(--muted)',
  running: 'var(--accent)',
  done: 'var(--green)',
  blocked: 'var(--amber)',
  failed: 'var(--red)',
};

const STATE_LABEL: Record<AggregateTaskState, string> = {
  waiting: 'waiting', running: 'running', done: 'done', blocked: 'blocked', failed: 'failed',
};

const baseName = (path: string) => path.split('/').filter(Boolean).pop() ?? path;

function TaskRow({ task, all, onOpen }: { task: AggregateTaskView; all: AggregateTaskView[]; onOpen: (id: string) => void }) {
  // the child's own cost/state straight from the store, so the row stays live without a fetch
  const cost = useStore((s) => (task.childId ? s.views[task.childId]?.costToDate ?? null : null));
  const childState = useStore((s) => (task.childId ? s.views[task.childId]?.state ?? null : null));
  const unmet = task.state === 'waiting' ? task.dependsOn.filter((k) => all.find((t) => t.key === k)?.state !== 'done') : [];
  const needsYou = childState === 'WAITING_INPUT';
  return (
    <div
      className={`agg-row${task.childId ? ' clickable' : ''}`}
      title={[task.summary, task.childId ? 'click to open the child session' : null].filter(Boolean).join('\n\n') || undefined}
      onClick={() => task.childId && onOpen(task.childId)}
    >
      <span className="agg-dot" style={{ background: STATE_COLOR[task.state] }} aria-hidden />
      <span className="agg-key">{task.key}</span>
      <span className="agg-meta">{baseName(task.servicePath)}{task.branch ? ` · ${task.branch}` : ''}</span>
      <span className="agg-state">
        {unmet.length > 0 ? `waiting on ${unmet.join(', ')}` : STATE_LABEL[task.state]}
        {needsYou && ' · needs your approval'}
      </span>
      {cost !== null && cost > 0 && <span className="agg-cost">${cost.toFixed(2)}</span>}
    </div>
  );
}

/** The aggregate's plan (one row per task, click opens the child) and, once recorded, its cross-service summary. */
export default function AggregateStrip({ aggregate, onOpen, awaitingApproval = false }: {
  aggregate: AggregateView | null; onOpen: (id: string) => void;
  /** a `plan_children` prompt is open: the plan exists, it just is not stored yet */
  awaitingApproval?: boolean;
}) {
  const [summaryOpen, setSummaryOpen] = useState(true);
  if (!aggregate || (aggregate.tasks.length === 0 && !aggregate.summary)) {
    return (
      <div className="agg-strip agg-empty">
        {awaitingApproval
          ? 'A plan is waiting for your approval below — nothing starts until you approve it.'
          : 'No plan yet — the aggregate proposes one child task per service for your approval before anything starts.'}
      </div>
    );
  }
  const done = aggregate.tasks.filter((t) => t.state === 'done').length;
  return (
    <div className="agg-strip">
      <div className="agg-head">
        <span>Plan</span>
        <span className="agg-progress">{done}/{aggregate.tasks.length} done</span>
      </div>
      {aggregate.tasks.map((t) => <TaskRow key={t.key} task={t} all={aggregate.tasks} onOpen={onOpen} />)}
      {aggregate.summary && (
        <div className="agg-summary">
          <button className="agg-summary-head" onClick={() => setSummaryOpen((v) => !v)} aria-expanded={summaryOpen}>
            Cross-service summary <span className="agg-toggle">({summaryOpen ? 'hide' : 'show'})</span>
          </button>
          {summaryOpen && (
            <div className="t-text agg-summary-body">
              <ReactMarkdown remarkPlugins={[remarkGfm]}>{aggregate.summary}</ReactMarkdown>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
