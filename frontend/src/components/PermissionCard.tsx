import { useState } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import type { TranscriptItem } from '../store/store';
import AskUserQuestionCard from './AskUserQuestionCard';
import { isAggregatePlan } from '../permissions';

export type PermissionResponse =
  | { behavior: 'allow'; updatedInput?: Record<string, unknown> }
  | { behavior: 'deny'; message?: string };

type PermissionItem = Extract<TranscriptItem, { kind: 'permission' }>;

const text = (v: unknown) => (typeof v === 'string' ? v : '');

function PlanTable({ tasks }: { tasks: Record<string, unknown>[] }) {
  return (
    <table className="plan-table">
      <thead><tr><th>Task</th><th>Service</th><th>Branch</th><th>After</th><th>Model</th><th>Publishes</th><th>Prompt</th></tr></thead>
      <tbody>
        {tasks.map((t, i) => {
          const deps = Array.isArray(t['dependsOn']) ? (t['dependsOn'] as unknown[]).map(String) : [];
          const prompt = text(t['prompt']);
          return (
            <tr key={`${text(t['key'])}-${i}`}>
              <td><b>{text(t['key'])}</b></td>
              <td title={text(t['servicePath'])}>{text(t['servicePath']).split('/').filter(Boolean).pop()}</td>
              <td>{text(t['branch'])}</td>
              <td>{deps.length > 0 ? deps.join(', ') : 'starts now'}</td>
              <td>{text(t['model']) || 'default'}</td>
              <td title="after its child is done: push, open a PR, wait for your merge and CI, then ask you for the version — only then do the tasks that depend on it start">
                {t['publishes'] === true ? 'yes — waits for merge + version' : 'no'}
              </td>
              <td className="prompt" title={prompt}>{prompt.length > 140 ? `${prompt.slice(0, 140)}…` : prompt}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

export default function PermissionCard({
  item,
  onRespond,
}: {
  item: PermissionItem;
  onRespond: (response: PermissionResponse) => void;
}) {
  const [editing, setEditing] = useState(false);
  const [edited, setEdited] = useState('');
  const isPlan = item.plan !== null;
  const resolved = item.decision !== null;

  if (item.toolName === 'AskUserQuestion') {
    return <AskUserQuestionCard item={item} onRespond={onRespond} />;
  }

  if (isPlan) {
    return (
      <div className={`perm-card plan-card${resolved ? ' resolved' : ''}`}>
        <div className="head">
          {resolved ? (item.decision === 'allow' ? 'Plan approved' : 'Kept planning') : 'Plan ready for review'}
        </div>
        <div className="plan-body t-text">
          <ReactMarkdown remarkPlugins={[remarkGfm]}>{item.plan!}</ReactMarkdown>
        </div>
        {!resolved && (
          <div className="actions">
            <button className="primary" onClick={() => onRespond({ behavior: 'allow' })}>Approve &amp; execute</button>
            <button onClick={() => onRespond({ behavior: 'deny', message: 'Keep planning; do not execute yet.' })}>
              Keep planning
            </button>
          </div>
        )}
      </div>
    );
  }

  // phase 27 track B: an aggregate's plan, shown as a table (the JSON stays one Edit click away)
  const planTasks = isAggregatePlan(item.toolName) && Array.isArray(item.input['tasks'])
    ? (item.input['tasks'] as Record<string, unknown>[]) : null;

  const bashCommand = item.toolName === 'Bash' && typeof item.input['command'] === 'string'
    ? (item.input['command'] as string)
    : null;

  const startEdit = () => {
    setEdited(bashCommand ?? JSON.stringify(item.input, null, 2));
    setEditing(true);
  };

  const approveEdited = () => {
    const updatedInput = bashCommand !== null
      ? { ...item.input, command: edited }
      : (JSON.parse(edited) as Record<string, unknown>);
    onRespond({ behavior: 'allow', updatedInput });
    setEditing(false);
  };

  return (
    <div className={`perm-card${resolved ? ' resolved' : ''}`}>
      <div className="head">
        {planTasks
          ? (resolved ? `Plan — ${item.decision === 'allow' ? 'approved' : 'denied'}` : `Approve this plan: ${planTasks.length} child session${planTasks.length === 1 ? '' : 's'}`)
          : resolved
            ? `${item.toolName} — ${item.decision === 'allow' ? 'approved' : 'denied'}`
            : `Permission required: ${item.toolName}`}
      </div>
      {planTasks && !editing && (
        <>
          <PlanTable tasks={planTasks} />
          {!resolved && (
            <div className="t-text" style={{ color: 'var(--muted)', fontSize: 'calc(12px * var(--font-scale))' }}>
              Approving starts every task without a dependency right away, as its own session on a new branch; the rest start when their
              dependencies report done. Edit changes the plan before it is stored.
            </div>
          )}
        </>
      )}
      {editing ? (
        <textarea
          style={{ width: '100%', minHeight: 70, fontFamily: 'monospace' }}
          value={edited}
          onChange={(e) => setEdited(e.target.value)}
        />
      ) : planTasks ? null : (
        <pre>{bashCommand ?? JSON.stringify(item.input, null, 2)}</pre>
      )}
      {!resolved && (
        <div className="actions">
          {editing ? (
            <>
              <button className="primary" onClick={approveEdited}>Approve edited</button>
              <button onClick={() => setEditing(false)}>Cancel edit</button>
            </>
          ) : (
            <>
              <button className="primary" onClick={() => onRespond({ behavior: 'allow' })}>{planTasks ? 'Approve plan & start' : 'Approve'}</button>
              <button onClick={startEdit}>Edit</button>
              <button className="danger" onClick={() => onRespond({ behavior: 'deny' })}>Deny</button>
            </>
          )}
        </div>
      )}
    </div>
  );
}
