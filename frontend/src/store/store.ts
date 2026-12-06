import { create } from 'zustand';
import type {
  Capabilities, ContextBreakdown, Envelope, PermissionMode, PrCheckStatus, QueuedMessage, ReviewFinding, SessionState, SessionType,
} from '../protocol';
import type { WsStatus } from '../api/ws';
import { CRASH_BACKEND_RESTART } from '../protocol';
import { stageName } from '../reviewModel';

/** what SessionHousekeeping's startup sweep journals — recognises a restart in journals that predate `cause` */
const LEGACY_RESTART_MESSAGE = 'backend restarted while session was live';

// ---------------------------------------------------------------------------
// Transcript view model: WS events reduce into a flat item list per session.
// ---------------------------------------------------------------------------

export type TranscriptItem =
  | { kind: 'user'; text: string; /** journal seq — the identity a memory mark points at (phase 21) */ seq?: number }
  | { kind: 'thinking'; text: string; estimatedTokens: number; done: boolean }
  | { kind: 'text'; text: string; done: boolean; /** set once the finalizing assistant_message is journaled */ seq?: number }
  | {
      kind: 'tool'; toolUseId: string; name: string; input: unknown; output?: string; isError?: boolean; truncated?: boolean;
      /** a Task call's own subagent activity (thinking/text/tool calls), nested one level — see reduce()'s parentToolUseId routing */
      items?: TranscriptItem[];
      /** the provider task this call started (phase 25): a subagent keeps running after a backgrounded call's own result */
      task?: TaskInfo;
    }
  | { kind: 'permission'; requestId: string; toolName: string; input: Record<string, unknown>; plan: string | null; decision: 'allow' | 'deny' | null }
  | { kind: 'turn_footer'; stopReason: string; costUsd: number; durationMs: number; model: string | null }
  | { kind: 'note'; level: 'info' | 'warn' | 'error'; text: string }
  | { kind: 'context_compacted'; preTokens: number; postTokens: number; trigger: 'manual' | 'auto' }
  /** phase 28: one review round's result (a loop reviewer's, or the PR bot's), journaled as `review_completed` */
  | { kind: 'review'; stage: string; round: number; verdict: string | null; summary: string; findings: ReviewFinding[]; reviewerId: string | null };

export type BlockMark = 'important' | 'excluded';

/** A provider-side task (subagent, backgrounded command) as the task_* events describe it (phase 25). */
export interface TaskInfo {
  taskId: string;
  status: 'running' | 'completed' | 'failed' | 'stopped';
  description: string;
  subagentType: string | null;
  backgrounded: boolean;
  lastTool: string | null;
  toolUses: number;
  durationMs: number;
  /** ts of task_started, so a running task's duration can tick between progress events */
  startedAt: string | null;
  summary: string | null;
}

/** What the running turn is doing right now — the widget's sticky activity line (phase 25). */
export type Activity =
  | { kind: 'tool'; name: string; input: unknown; /** set when a subagent made the call */ subagent: string | null }
  | { kind: 'thinking' }
  | { kind: 'writing' };

/** The turn in flight, cleared by turn_complete (phase 25). */
export interface LiveTurn {
  /** ts of the turn's system_init, or its user_message when the init is missing */
  startedAt: string;
  activity: Activity | null;
  toolCount: number;
  /** priced turn_usage — an estimate until turn_complete brings the real cost */
  estimatedCostUsd: number | null;
}

export interface SessionView {
  state: SessionState;
  /** ts of the latest state_changed (phase 16 sidebar's "time in state"); replayed envelopes keep their original ts */
  stateSince: string | null;
  /** CRASHED only: a benign cause (`backend_restart`), from the journal — see protocol.ts isInterrupted */
  crashReason: string | null;
  permissionMode: PermissionMode;
  capabilities: Capabilities | null;
  model: string | null;
  name: string | null;
  costBudgetUsd: number | null;
  transcript: TranscriptItem[];
  /** memory-curation marks by target journal seq, folded from block_marked events (phase 21) */
  marks: Record<number, BlockMark>;
  /** the latest `diagram_generated` (phase 22): the widget's Visualize button knows a diagram exists; staleness comes from the status endpoint */
  diagram: { seq: number; fingerprint: string; diagramType: string } | null;
  queued: QueuedMessage[];
  costToDate: number;
  wsStatus: WsStatus;
  pendingPermission: { requestId: string; toolName: string; input: Record<string, unknown>; plan: string | null } | null;
  // seeded once from the REST entity fetch (SessionWidget) — 7.2's Exposé cards read these
  // straight from the store so they need no connection of their own
  repoPath: string | null;
  /** The service identity — what the chip shows (phase 11); equals repoPath for a polyrepo session */
  servicePath: string | null;
  branch: string | null;
  /** 'development' (default) or 'review' — the Exposé card's review chip (phase 15) */
  sessionType: SessionType | null;
  // --- context usage (phase 12 track C) ---
  contextTokens: number | null;
  contextWindow: number | null;
  autoCompactAt: number | null;
  /** what the context is made of (Claude sidecars only); null until a snapshot carries one */
  contextBreakdown: ContextBreakdown | null;
  /** false once the warn threshold has been crossed and the suggestion card has fired for it;
   * re-armed by a context_compacted. Distinct from ctxSuggestionVisible so a dismiss doesn't
   * re-show on the next context_usage while still above threshold — see evaluateContextWarn. */
  ctxWarnArmed: boolean;
  ctxSuggestionVisible: boolean;
  /** phase 13: the session's graphify graph-build state (journaled `code_intel_status`); null until the first event */
  codeIntelStatus: CodeIntelStatus | null;
  // --- phase 16: seeded from the REST entity, so the sidebar needs no fetch of its own ---
  prUrl: string | null;
  /** kept current by pr_status_changed; the widget's PR chip and the sidebar both read it */
  prCheckStatus: PrCheckStatus | null;
  parentSessionId: string | null;
  liveTurn: LiveTurn | null;
  /** the provider's live background tasks (replace semantics, from `background_tasks`) */
  backgroundTasks: { taskId: string; kind: string; description: string }[];
  /** phase 27 track B: an aggregate's plan and summary, folded from `aggregate_*` events; null for every other session */
  aggregate: AggregateView | null;
  /** phase 28: set on a loop's reviewer session — the developer it reviews (the sidebar nests it under that session) */
  reviewOf: string | null;
  /** phase 28: the review loop on a developer session — seeded from the entity, kept current by `review_loop_changed` */
  review: ReviewLoopSummary | null;
}

export interface ReviewLoopSummary {
  /** null until a loop has started */
  state: string | null;
  round: number;
  maxRounds: number;
  /** a `review` block is configured (the loop may not have started yet) */
  configured: boolean;
  /** the reviewer session is blocked on an approval prompt (or crashed): the loop looks stuck until someone opens it */
  reviewerBlocked: boolean;
}

export type AggregateTaskState = 'waiting' | 'running' | 'done' | 'blocked' | 'failed'
  // publish chain (a `publishes` task): the child is done, its artifact is not out yet
  | 'in_review' | 'pushing' | 'awaiting_merge' | 'publishing' | 'awaiting_version'
  // a failed/blocked task the aggregate took out of the plan (phase 27 S4) — kept for the record
  | 'dropped';

export interface AggregateTaskView {
  key: string;
  servicePath: string;
  branch: string;
  state: AggregateTaskState;
  dependsOn: string[];
  model: string | null;
  childId: string | null;
  childName: string | null;
  /** the child's reported summary (or why it was blocked) */
  summary: string | null;
  /** phase 27 publish chain: this task's service publishes an artifact other tasks consume */
  publishes: boolean;
  /** names a version has to be given for (the artifacts the child listed, else a single `version`) */
  artifacts: string[];
  /** versions the user has typed in so far, by artifact name */
  versions: Record<string, string>;
  prUrl: string | null;
  /** the user has to act: merge the PR, or name the published version */
  needsYou: boolean;
  /** a dropped task (S4): the key of the task that replaced it, or null for a plain drop */
  droppedBy: string | null;
}

export interface AggregateView {
  tasks: AggregateTaskView[];
  /** the aggregate's own `record_summary` (latest wins) */
  summary: string | null;
}

/** An `aggregate_plan` task as journaled (state is always `waiting`/`running` there, never a result). */
function taskFromPlan(raw: Record<string, unknown>): AggregateTaskView {
  return {
    key: String(raw['key'] ?? ''),
    servicePath: String(raw['servicePath'] ?? ''),
    branch: String(raw['branch'] ?? ''),
    state: (raw['state'] as AggregateTaskState) ?? 'waiting',
    dependsOn: Array.isArray(raw['dependsOn']) ? (raw['dependsOn'] as unknown[]).map(String) : [],
    model: typeof raw['model'] === 'string' ? raw['model'] as string : null,
    childId: typeof raw['childId'] === 'string' ? raw['childId'] as string : null,
    childName: null,
    summary: null,
    publishes: raw['publishes'] === true,
    artifacts: [],
    versions: {},
    prUrl: null,
    needsYou: false,
    droppedBy: typeof raw['droppedBy'] === 'string' ? raw['droppedBy'] as string : null,
  };
}

export interface CodeIntelStatus {
  tool: string;
  status: 'BUILDING' | 'READY' | 'FAILED';
  nodes: number | null;
  edges: number | null;
  message: string | null;
  /** event timestamp — the chip's "built X ago" */
  at: string;
}

const emptyView = (): SessionView => ({
  state: 'CREATING',
  stateSince: null,
  crashReason: null,
  permissionMode: 'default',
  capabilities: null,
  model: null,
  name: null,
  costBudgetUsd: null,
  transcript: [],
  marks: {},
  diagram: null,
  queued: [],
  costToDate: 0,
  wsStatus: 'connecting',
  pendingPermission: null,
  repoPath: null,
  servicePath: null,
  branch: null,
  sessionType: null,
  contextTokens: null,
  contextWindow: null,
  autoCompactAt: null,
  contextBreakdown: null,
  ctxWarnArmed: true,
  ctxSuggestionVisible: false,
  codeIntelStatus: null,
  prUrl: null,
  prCheckStatus: null,
  parentSessionId: null,
  liveTurn: null,
  backgroundTasks: [],
  aggregate: null,
  reviewOf: null,
  review: null,
});

function last<T>(arr: T[]): T | undefined {
  return arr[arr.length - 1];
}

/**
 * The four event types below all append to or patch "the current list of transcript
 * items" — which is either the top-level transcript, or (when the event carries a
 * parentToolUseId) a Task call's nested subagent activity. Shared here so both scopes
 * get identical behavior; mutates and returns `arr`.
 */
function applyBranchEvent(arr: TranscriptItem[], type: string, p: Record<string, unknown>, seq?: number): TranscriptItem[] {
  switch (type) {
    case 'stream_delta': {
      const deltaType = p['deltaType'] as 'text' | 'thinking';
      const text = p['text'] as string;
      const tail = last(arr);
      if (deltaType === 'thinking') {
        if (tail?.kind === 'thinking' && !tail.done) arr[arr.length - 1] = { ...tail, text: tail.text + text };
        else arr.push({ kind: 'thinking', text, estimatedTokens: 0, done: false });
      } else {
        if (tail?.kind === 'text' && !tail.done) arr[arr.length - 1] = { ...tail, text: tail.text + text };
        else {
          markThinkingDone(arr);
          arr.push({ kind: 'text', text, done: false });
        }
      }
      return arr;
    }
    case 'assistant_message': {
      // close the streamed text block; recover content when deltas were coalesced away
      const tail = last(arr);
      if (tail?.kind === 'text' && !tail.done) arr[arr.length - 1] = { ...tail, done: true, seq };
      else {
        const blocks = (p['content'] as { type: string; text?: string; thinking?: string }[] | undefined) ?? [];
        const thinkingText = blocks.filter((b) => b.type === 'thinking' && b.thinking).map((b) => b.thinking).join('');
        if (thinkingText) arr.push({ kind: 'thinking', text: thinkingText, estimatedTokens: 0, done: true });
        const text = blocks.filter((b) => b.type === 'text' && b.text).map((b) => b.text).join('');
        if (text) arr.push({ kind: 'text', text, done: true, seq });
      }
      markThinkingDone(arr);
      return arr;
    }
    case 'tool_started':
      arr.push({ kind: 'tool', toolUseId: p['toolUseId'] as string, name: p['name'] as string, input: p['input'] });
      return arr;
    case 'tool_result': {
      const id = p['toolUseId'] as string;
      for (let i = arr.length - 1; i >= 0; i--) {
        const item = arr[i]!;
        if (item.kind === 'tool' && item.toolUseId === id) {
          arr[i] = { ...item, output: p['output'] as string, isError: p['isError'] as boolean, truncated: p['truncated'] as boolean };
          break;
        }
      }
      return arr;
    }
    default:
      return arr;
  }
}

/** Index of the top-level 'tool' item with this toolUseId, or -1 — used to route a
 * subagent event (parentToolUseId set) into that Task call's nested items. */
function findTopLevelToolIndex(arr: TranscriptItem[], toolUseId: string): number {
  for (let i = arr.length - 1; i >= 0; i--) {
    const item = arr[i]!;
    if (item.kind === 'tool' && item.toolUseId === toolUseId) return i;
  }
  return -1;
}

/** The Task-call item that started a task, located by its toolUseId (top level only). */
function patchTask(t: TranscriptItem[], toolUseId: string | undefined, patch: (task: TaskInfo | undefined) => TaskInfo | undefined): TaskInfo | undefined {
  if (!toolUseId) return undefined;
  const idx = findTopLevelToolIndex(t, toolUseId);
  if (idx === -1) return undefined;
  const item = t[idx] as Extract<TranscriptItem, { kind: 'tool' }>;
  const task = patch(item.task);
  if (task) t[idx] = { ...item, task };
  return task;
}

function taskSubagent(t: TranscriptItem[], parentToolUseId: string | undefined): string | null {
  if (!parentToolUseId) return null;
  const idx = findTopLevelToolIndex(t, parentToolUseId);
  const item = idx === -1 ? undefined : (t[idx] as Extract<TranscriptItem, { kind: 'tool' }>);
  const input = item?.input as Record<string, unknown> | undefined;
  return item?.task?.subagentType ?? (typeof input?.['subagent_type'] === 'string' ? input['subagent_type'] : 'subagent');
}

function newLiveTurn(ts: string | undefined): LiveTurn {
  return { startedAt: ts ?? new Date().toISOString(), activity: null, toolCount: 0, estimatedCostUsd: null };
}

/**
 * Folds a turn-progress event into the live turn, opening one if a turn is in flight but none
 * was opened yet. Nothing while idle: a backgrounded subagent keeps working (and reporting
 * tools and usage) after its turn ended, which is not a turn of its own — the provider opens
 * that with a system_init when the subagent finishes.
 */
function touchLiveTurn(v: SessionView, ts: string | undefined, patch: Partial<LiveTurn>): void {
  if (!v.liveTurn && v.state !== 'RUNNING' && v.state !== 'WAITING_INPUT') return;
  v.liveTurn = { ...(v.liveTurn ?? newLiveTurn(ts)), ...patch };
}

/** The sidecar process is gone: a task it still ran will never report back, so it stopped. */
function stopRunningTasks(t: TranscriptItem[]): void {
  for (let i = 0; i < t.length; i++) {
    const item = t[i]!;
    if (item.kind === 'tool' && item.task?.status === 'running') t[i] = { ...item, task: { ...item.task, status: 'stopped' } };
  }
}

/** Applies one journal event to a session view (mutates a fresh copy). */
function reduce(view: SessionView, e: Envelope): SessionView {
  const v: SessionView = { ...view, transcript: [...view.transcript] };
  const t = v.transcript;
  const p = e.payload;

  switch (e.type) {
    case 'state_changed':
      v.state = p['state'] as SessionState;
      v.stateSince = e.ts ?? new Date().toISOString();
      // the reason rides on the CRASHED event; older journals only carry it on the error just before
      v.crashReason = v.state === 'CRASHED' ? (p['reason'] as string | undefined) ?? v.crashReason : null;
      if (v.state === 'IDLE' || v.state === 'CRASHED') v.pendingPermission = null;
      if (v.state !== 'RUNNING' && v.state !== 'WAITING_INPUT') v.liveTurn = null;
      // the sidecar process is gone, and its background tasks with it
      if (v.state === 'PARKED' || v.state === 'CRASHED' || v.state === 'CLOSED' || v.state === 'FAILED') {
        v.backgroundTasks = [];
        stopRunningTasks(t);
      }
      break;
    case 'ready':
      v.capabilities = p['capabilities'] as Capabilities;
      break;
    case 'system_init':
      v.model = (p['model'] as string) ?? v.model;
      // opens every turn — including one the provider starts by itself after a background task,
      // which arrives while still IDLE (RUNNING follows); so it always starts a fresh live turn
      v.liveTurn = newLiveTurn(e.ts);
      break;
    case 'user_message':
      t.push({ kind: 'user', text: p['text'] as string, seq: e.seq });
      break;
    case 'block_marked': {
      const marks = { ...v.marks };
      const target = p['targetSeq'] as number;
      const mark = p['mark'];
      if (mark === 'important' || mark === 'excluded') marks[target] = mark;
      else delete marks[target];
      v.marks = marks;
      break;
    }
    case 'diagram_generated':
      v.diagram = { seq: e.seq, fingerprint: p['fingerprint'] as string, diagramType: p['diagramType'] as string };
      break;
    case 'stream_delta':
    case 'assistant_message':
    case 'tool_started':
    case 'tool_result': {
      // A subagent's own thinking/text/tool calls (Task tool) carry parentToolUseId —
      // route those into the owning Task call's nested `items` instead of top level.
      // Falls back to flat top-level if the parent isn't found (defensive: never drop
      // an event over a lookup miss).
      const parentToolUseId = p['parentToolUseId'] as string | undefined;
      const parentIdx = parentToolUseId ? findTopLevelToolIndex(t, parentToolUseId) : -1;
      if (parentIdx !== -1) {
        const parent = t[parentIdx] as Extract<TranscriptItem, { kind: 'tool' }>;
        const items = applyBranchEvent(parent.items ? [...parent.items] : [], e.type, p, e.seq);
        t[parentIdx] = { ...parent, items };
      } else {
        applyBranchEvent(t, e.type, p, e.seq);
      }
      if (e.type === 'tool_started') {
        touchLiveTurn(v, e.ts, {
          activity: { kind: 'tool', name: p['name'] as string, input: p['input'], subagent: taskSubagent(t, parentToolUseId) },
          toolCount: (v.liveTurn?.toolCount ?? 0) + 1,
        });
      } else if (e.type === 'tool_result') {
        if (v.liveTurn?.activity?.kind === 'tool') touchLiveTurn(v, e.ts, { activity: { kind: 'thinking' } });
      } else if (e.type === 'stream_delta' && !parentToolUseId) {
        const kind = p['deltaType'] === 'thinking' ? 'thinking' : 'writing';
        if (v.liveTurn?.activity?.kind !== kind) touchLiveTurn(v, e.ts, { activity: { kind } });
      }
      break;
    }
    case 'turn_usage':
      if (typeof p['estimatedCostUsd'] === 'number') touchLiveTurn(v, e.ts, { estimatedCostUsd: p['estimatedCostUsd'] });
      break;
    case 'task_started': {
      const backgrounded = p['backgrounded'] === true;
      patchTask(t, p['toolUseId'] as string | undefined, () => ({
        taskId: p['taskId'] as string,
        status: 'running',
        description: (p['description'] as string) ?? '',
        subagentType: (p['subagentType'] as string | undefined) ?? null,
        backgrounded,
        lastTool: null,
        toolUses: 0,
        durationMs: 0,
        startedAt: e.ts ?? null,
        summary: null,
      }));
      break;
    }
    case 'task_progress':
      patchTask(t, p['toolUseId'] as string | undefined, (task) => task && {
        ...task,
        lastTool: (p['lastTool'] as string | undefined) ?? task.lastTool,
        toolUses: (p['toolUses'] as number) ?? task.toolUses,
        durationMs: (p['durationMs'] as number) ?? task.durationMs,
      });
      break;
    case 'task_done': {
      const status = p['status'] as TaskInfo['status'];
      const summary = (p['summary'] as string) ?? '';
      const toolUseId = p['toolUseId'] as string | undefined;
      let wasRunning = false;
      const task = patchTask(t, toolUseId, (prev) => {
        wasRunning = prev?.status === 'running';
        return prev && { ...prev, status, summary };
      });
      // a background task's result makes the provider start a turn on its own — say why it woke up.
      // Not for a task we can't place under a top-level call: a subagent's own long-running
      // foreground commands are tasks too; nor for one already marked stopped when its sidecar
      // died (a resumed CLI reports those once more).
      if ((task && task.backgrounded && wasRunning) || (!task && !toolUseId)) {
        t.push({
          kind: 'note', level: status === 'completed' ? 'info' : 'warn',
          text: `background task ${status}${task?.description ? `: ${task.description}` : summary ? `: ${summary}` : ''}`,
        });
      }
      break;
    }
    case 'child_spawned':
      t.push({ kind: 'note', level: 'info', text: `spawned child session ${p['childName']} (${p['service']})` });
      break;
    case 'child_reported':
      // journaled on both the child and its parent
      t.push({ kind: 'note', level: 'info', text: `${p['childName']} reported its result to the parent session` });
      break;
    case 'child_attention':
      t.push({
        kind: 'note', level: 'warn',
        text: p['state'] === 'WAITING_INPUT'
          ? `child session ${p['childName']} is waiting for approval — it will not report back until someone answers`
          : `child session ${p['childName']} crashed — it will not report back unless resumed`,
      });
      break;
    case 'background_tasks':
      v.backgroundTasks = (p['tasks'] as SessionView['backgroundTasks']) ?? [];
      break;
    case 'aggregate_plan': {
      // the whole plan as stored: replaces the task list, keeps what the tasks already reported
      const raw = Array.isArray(p['tasks']) ? (p['tasks'] as Record<string, unknown>[]) : [];
      const known = new Map((view.aggregate?.tasks ?? []).map((x) => [x.key, x]));
      v.aggregate = {
        summary: view.aggregate?.summary ?? null,
        tasks: raw.map((r) => {
          const fresh = taskFromPlan(r);
          const old = known.get(fresh.key);
          return old ? { ...fresh, childName: old.childName, summary: old.summary, artifacts: old.artifacts, versions: old.versions, prUrl: old.prUrl, needsYou: old.needsYou } : fresh;
        }),
      };
      t.push({ kind: 'note', level: 'info', text: `plan stored: ${raw.length} task(s) — ${raw.map((r) => String(r['key'])).join(', ')}` });
      break;
    }
    case 'aggregate_task_changed': {
      const key = String(p['key'] ?? '');
      const state = p['state'] as AggregateTaskState;
      const base = view.aggregate ?? { tasks: [], summary: null };
      const exists = base.tasks.some((x) => x.key === key);
      const patch = (x: AggregateTaskView): AggregateTaskView => ({
        ...x, state,
        childId: typeof p['childId'] === 'string' ? p['childId'] as string : x.childId,
        childName: typeof p['childName'] === 'string' ? p['childName'] as string : x.childName,
        summary: typeof p['summary'] === 'string' ? p['summary'] as string : x.summary,
        publishes: p['publishes'] === true ? true : x.publishes,
        artifacts: Array.isArray(p['artifacts']) ? (p['artifacts'] as unknown[]).map(String) : x.artifacts,
        versions: p['versions'] && typeof p['versions'] === 'object' ? p['versions'] as Record<string, string> : x.versions,
        prUrl: typeof p['prUrl'] === 'string' ? p['prUrl'] as string : x.prUrl,
        needsYou: p['needsYou'] === true,
      });
      v.aggregate = {
        ...base,
        tasks: exists ? base.tasks.map((x) => (x.key === key ? patch(x) : x))
          : [...base.tasks, patch({ key, servicePath: '', branch: '', state, dependsOn: [], model: null, childId: null, childName: null, summary: null,
            publishes: false, artifacts: [], versions: {}, prUrl: null, needsYou: false, droppedBy: null })],
      };
      t.push({
        kind: 'note', level: state === 'blocked' || state === 'failed' || p['needsYou'] === true ? 'warn' : 'info',
        text: `task ${key}: ${state}${typeof p['summary'] === 'string' && p['summary'] ? ` — ${String(p['summary']).slice(0, 160)}` : ''}`,
      });
      break;
    }
    case 'review_loop_changed': {
      const base = view.review ?? { state: null, round: 0, maxRounds: 2, configured: true, reviewerBlocked: false };
      v.review = {
        // a null state is a loop that was cleared to start over
        ...base, configured: true, reviewerBlocked: false, state: 'state' in p ? (p['state'] as string | null) : base.state,
        round: typeof p['round'] === 'number' ? p['round'] as number : base.round,
        maxRounds: typeof p['maxRounds'] === 'number' && (p['maxRounds'] as number) > 0 ? p['maxRounds'] as number : base.maxRounds,
      };
      break;
    }
    case 'review_config_updated':
      v.review = p['review'] ? { state: view.review?.state ?? null, round: 0, maxRounds: 2, configured: true, reviewerBlocked: false } : null;
      t.push({ kind: 'note', level: 'info', text: p['review'] ? 'review loop configured' : 'review loop switched off' });
      break;
    case 'review_note':
      t.push({ kind: 'note', level: 'info', text: String(p['message'] ?? '') });
      break;
    case 'review_group_finished':
      t.push({ kind: 'note', level: p['approved'] === true ? 'info' : 'warn', text: `${stageName(String(p['stage'] ?? ''))} review over: ${p['reason']}` });
      break;
    case 'review_attention':
      v.review = { ...(view.review ?? { state: null, round: 0, maxRounds: 2, configured: true }), reviewerBlocked: true };
      t.push({
        kind: 'note', level: 'warn',
        text: p['state'] === 'WAITING_INPUT'
          ? `the reviewer (${p['reviewerName']}) is waiting for an approval — open it (reviewer chip in its widget / sidebar) and answer, or the review will not finish`
          : `the reviewer (${p['reviewerName']}) crashed — the loop resumes it once, or Stop the loop`,
      });
      break;
    case 'review_requested':
      t.push({ kind: 'note', level: 'info', text: `review requested (round ${p['round']}, commit ${String(p['sha'] ?? '').slice(0, 8)})` });
      break;
    case 'review_completed':
      if (view.review?.reviewerBlocked) v.review = { ...view.review, reviewerBlocked: false };
      t.push({
        kind: 'review', stage: String(p['stage'] ?? 'A'), round: Number(p['round'] ?? 0),
        verdict: typeof p['verdict'] === 'string' ? p['verdict'] as string : null, summary: String(p['summary'] ?? ''),
        findings: Array.isArray(p['findings']) ? p['findings'] as ReviewFinding[] : [],
        reviewerId: typeof p['reviewerId'] === 'string' ? p['reviewerId'] as string : null,
      });
      break;
    case 'review_held':
      t.push({ kind: 'note', level: 'warn', text: `review round ${p['round']} is held — trim or edit the findings in the review panel, then send them to the agent` });
      break;
    case 'review_released':
      t.push({ kind: 'note', level: 'info', text: `review round ${p['round']} released to the agent (${p['delivered']} finding(s))` });
      break;
    case 'review_pr_opened':
      t.push({ kind: 'note', level: 'info', text: p['state'] ? `pull request ${String(p['state']).toLowerCase()}` : p['opened'] === false ? `review loop continues with the pull request ${p['url']}` : `pull request opened by the review loop: ${p['url']}` });
      break;
    case 'bot_review_triggered':
      t.push({ kind: 'note', level: 'info', text: `asked the PR bot for a review${p['comment'] ? ` ("${p['comment']}")` : ''}` });
      break;
    case 'ci_failure_delivered':
      t.push({ kind: 'note', level: 'warn', text: `failing CI sent to the agent (${String(p['sha'] ?? '').slice(0, 8)})` });
      break;
    case 'aggregate_summary':
      v.aggregate = { tasks: view.aggregate?.tasks ?? [], summary: typeof p['summary'] === 'string' ? p['summary'] as string : null };
      t.push({ kind: 'note', level: 'info', text: 'cross-service summary recorded' });
      break;
    case 'thinking_progress': {
      // No parentToolUseId is available for this event type (the underlying SDK message
      // carries none) — resolve the open thinking item positionally instead: if the last
      // top-level item is an in-flight Task call, its own preceding stream_delta(thinking)
      // already nested the open thinking item under `items`, so that's unambiguous.
      const estimatedTokens = p['estimatedTokens'] as number;
      const topTail = last(t);
      if (topTail?.kind === 'tool' && topTail.output === undefined && topTail.items) {
        const nestedTail = last(topTail.items);
        if (nestedTail?.kind === 'thinking' && !nestedTail.done) {
          const items = [...topTail.items];
          items[items.length - 1] = { ...nestedTail, estimatedTokens };
          t[t.length - 1] = { ...topTail, items };
        }
      } else if (topTail?.kind === 'thinking' && !topTail.done) {
        t[t.length - 1] = { ...topTail, estimatedTokens };
      }
      break;
    }
    case 'permission_request': {
      const input = p['input'] as Record<string, unknown>;
      const toolName = p['toolName'] as string;
      const plan = toolName === 'ExitPlanMode' && typeof input['plan'] === 'string' ? (input['plan'] as string) : null;
      const requestId = p['requestId'] as string;
      t.push({ kind: 'permission', requestId, toolName, input, plan, decision: null });
      v.pendingPermission = { requestId, toolName, input, plan };
      break;
    }
    case 'permission_response': {
      const id = p['requestId'] as string;
      const updatedInput = p['updatedInput'] as Record<string, unknown> | undefined;
      for (let i = t.length - 1; i >= 0; i--) {
        const item = t[i]!;
        if (item.kind === 'permission' && item.requestId === id) {
          t[i] = { ...item, decision: p['behavior'] as 'allow' | 'deny', input: updatedInput ?? item.input };
          break;
        }
      }
      if (v.pendingPermission?.requestId === id) v.pendingPermission = null;
      break;
    }
    case 'permission_mode_changed':
      v.permissionMode = p['mode'] as PermissionMode;
      break;
    case 'models_available':
      // a hidden model (Codex) is accepted by name but never offered in the picker
      if (v.capabilities) v.capabilities = { ...v.capabilities, models: (p['models'] as Capabilities['models']).filter((m) => !m.hidden) };
      break;
    case 'model_changed':
      v.model = p['model'] as string;
      break;
    case 'turn_complete': {
      markThinkingDone(t);
      const tail = last(t);
      if (tail?.kind === 'text' && !tail.done) t[t.length - 1] = { ...tail, done: true };
      const cost = (p['costUsd'] as number) ?? 0;
      // a resumed CLI opens an empty turn (no model call, $0) to settle tasks of the previous process
      if (!(p['numTurns'] === 0 && cost === 0)) t.push({
        kind: 'turn_footer',
        stopReason: p['stopReason'] as string,
        costUsd: cost,
        durationMs: p['durationMs'] as number,
        model: (p['model'] as string) ?? null,
      });
      v.costToDate = view.costToDate + cost;
      v.liveTurn = null;
      break;
    }
    case 'queue_updated':
      v.queued = (p['queued'] as QueuedMessage[]) ?? [];
      break;
    case 'warning':
      t.push({ kind: 'note', level: 'warn', text: p['message'] as string });
      break;
    case 'error': {
      // journals from before `cause` existed: the startup sweep's own message identifies it
      const cause = (p['cause'] as string | undefined)
        ?? (p['message'] === LEGACY_RESTART_MESSAGE ? CRASH_BACKEND_RESTART : null);
      if (p['fatal']) v.crashReason = cause;
      // a backend restart is an interruption to resume, not a failure — amber, not red
      t.push({ kind: 'note', level: p['fatal'] && !cause ? 'error' : 'warn', text: p['message'] as string });
      break;
    }
    case 'interrupt':
      t.push({ kind: 'note', level: 'info', text: 'interrupted by user' });
      break;
    case 'reflection_proposed':
      t.push({
        kind: 'note', level: 'info',
        text: p['kind'] === 'skill' || p['kind'] === 'remember'
          ? `${p['episode']} — pending approval`
          : `reflection proposed — pending approval: ${p['episode']}`,
      });
      break;
    case 'skill_extracted':
      t.push({ kind: 'note', level: 'info', text: `skill added to the library: ${p['name']}` });
      break;
    case 'reflection_complete': {
      const created = (p['created'] as string[]) ?? [];
      const updated = (p['updated'] as string[]) ?? [];
      const archived = (p['archived'] as string[]) ?? [];
      const parts = [
        created.length ? `${created.length} created` : null,
        updated.length ? `${updated.length} updated` : null,
        archived.length ? `${archived.length} archived` : null,
      ].filter(Boolean);
      const detail = parts.length ? ` (${parts.join(', ')})` : '';
      t.push({
        kind: 'note', level: 'info',
        text: p['episode'] ? `reflection applied${detail}: ${p['episode']}` : `memory saved${detail}`,
      });
      break;
    }
    case 'reflection_discarded':
      t.push({ kind: 'note', level: 'info', text: p['reason'] ? `reflection discarded (${p['reason']})` : 'reflection discarded' });
      break;
    case 'session_renamed':
      v.name = p['name'] as string;
      // phase 25: an automatic rename says so, instead of the name silently changing
      if (p['auto'] === true) {
        t.push({
          kind: 'note', level: 'info',
          text: `renamed to "${p['name']}"${p['from'] ? ` (was ${p['from']})` : ''} — titled automatically from the first message; switch off under Settings → Sessions`,
        });
      }
      break;
    case 'budget_updated':
      v.costBudgetUsd = p['costBudgetUsd'] == null ? null : Number(p['costBudgetUsd']);
      break;
    case 'budget_exhausted':
      t.push({
        kind: 'note', level: 'warn',
        text: `cost budget exhausted ($${p['costToDate']} of $${p['costBudgetUsd']}) — raise the budget to continue`,
      });
      break;
    case 'context_usage':
      v.contextTokens = p['tokens'] as number;
      v.contextWindow = p['window'] as number;
      v.autoCompactAt = p['autoCompactAt'] == null ? null : (p['autoCompactAt'] as number);
      v.contextBreakdown = p['breakdown'] == null ? null : (p['breakdown'] as ContextBreakdown);
      break;
    case 'code_intel_status': {
      const status = p['status'] as CodeIntelStatus['status'];
      const nodes = p['nodes'] == null ? null : (p['nodes'] as number);
      const edges = p['edges'] == null ? null : (p['edges'] as number);
      const message = p['message'] == null ? null : (p['message'] as string);
      v.codeIntelStatus = { tool: p['tool'] as string, status, nodes, edges, message, at: e.ts ?? new Date().toISOString() };
      // BUILDING is chip-only (a refresh after every turn would otherwise spam the transcript);
      // a result line lands once per outcome so it's visible after the fact
      if (status === 'READY') {
        const counts = nodes != null && edges != null ? ` — ${nodes} nodes / ${edges} edges` : '';
        t.push({ kind: 'note', level: 'info', text: `${p['tool']} graph ready${counts}` });
      } else if (status === 'FAILED') {
        t.push({ kind: 'note', level: 'warn', text: `${p['tool']} graph build failed: ${message ?? 'unknown error'}` });
      }
      break;
    }
    case 'pr_status_changed':
      v.prCheckStatus = (p['status'] as PrCheckStatus | undefined) ?? v.prCheckStatus;
      v.prUrl = (p['url'] as string | undefined) ?? v.prUrl;
      break;
    case 'context_compacted':
      t.push({
        kind: 'context_compacted',
        preTokens: p['preTokens'] as number,
        postTokens: p['postTokens'] as number,
        trigger: p['trigger'] as 'manual' | 'auto',
      });
      v.ctxWarnArmed = true;
      v.ctxSuggestionVisible = false;
      break;
    default:
      break; // exiting, command echoes, future types
  }
  return v;
}

function markThinkingDone(t: TranscriptItem[]): void {
  for (let i = t.length - 1; i >= 0; i--) {
    const item = t[i]!;
    if (item.kind === 'thinking' && !item.done) {
      t[i] = { ...item, done: true };
      return;
    }
    if (item.kind === 'user') return;
    // an in-flight Task call's own open thinking, one level deep (see reduce()'s
    // parentToolUseId routing — a nested tool item never itself carries `items`)
    if (item.kind === 'tool' && item.output === undefined && item.items) {
      markThinkingDone(item.items);
      return;
    }
  }
}

// ---------------------------------------------------------------------------
// Store
// ---------------------------------------------------------------------------

interface Store {
  views: Record<string, SessionView>;
  apply: (sessionId: string, e: Envelope) => void;
  setWsStatus: (sessionId: string, status: WsStatus) => void;
  seed: (sessionId: string, seedFn: (v: SessionView) => SessionView) => void;
  remove: (sessionId: string) => void;
  // 7.1 keyboard shortcuts: the widget hotkeys act on ("y"/"d", "g", Enter/"i", …)
  focusedId: string | null;
  setFocused: (sessionId: string | null) => void;
  /**
   * Called by the widget whenever contextTokens/contextWindow or the Settings warn
   * threshold change. A no-op unless usage is at/above thresholdPercent AND the session
   * hasn't already fired for this crossing (ctxWarnArmed) — so re-renders while sitting
   * above threshold, or a reading that dips back down, never re-trigger; only a
   * context_compacted (ctxWarnArmed = true) allows the next crossing to fire.
   */
  evaluateContextWarn: (sessionId: string, thresholdPercent: number) => void;
  dismissContextWarn: (sessionId: string) => void;
}

/** Folds a journal's events into transcript items, as the live reducer would (read-only history view). */
export function transcriptFromEvents(events: Envelope[]): TranscriptItem[] {
  return events.reduce(reduce, emptyView()).transcript;
}

export const useStore = create<Store>((set) => ({
  views: {},
  apply: (sessionId, e) =>
    set((s) => ({ views: { ...s.views, [sessionId]: reduce(s.views[sessionId] ?? emptyView(), e) } })),
  setWsStatus: (sessionId, status) =>
    set((s) => ({ views: { ...s.views, [sessionId]: { ...(s.views[sessionId] ?? emptyView()), wsStatus: status } } })),
  seed: (sessionId, seedFn) =>
    set((s) => ({ views: { ...s.views, [sessionId]: seedFn(s.views[sessionId] ?? emptyView()) } })),
  remove: (sessionId) =>
    set((s) => {
      const views = { ...s.views };
      delete views[sessionId];
      return { views };
    }),
  focusedId: null,
  setFocused: (sessionId) => set({ focusedId: sessionId }),
  evaluateContextWarn: (sessionId, thresholdPercent) =>
    set((s) => {
      const v = s.views[sessionId];
      if (!v || v.contextTokens == null || v.contextWindow == null || v.contextWindow <= 0 || !v.ctxWarnArmed) {
        return s;
      }
      const percentage = (v.contextTokens / v.contextWindow) * 100;
      if (percentage < thresholdPercent) return s;
      return { views: { ...s.views, [sessionId]: { ...v, ctxWarnArmed: false, ctxSuggestionVisible: true } } };
    }),
  dismissContextWarn: (sessionId) =>
    set((s) => {
      const v = s.views[sessionId];
      if (!v) return s;
      return { views: { ...s.views, [sessionId]: { ...v, ctxSuggestionVisible: false } } };
    }),
}));
