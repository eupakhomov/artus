package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.ChangesService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * The aggregate session's tools (docs/plan/phase-27-docker-and-aggregate-sessions.md track B), on the same in-process
 * MCP server as memory/orchestration. {@code plan_children} is NOT pre-approved — the permission prompt is the
 * human gate for the whole plan; the read/message tools stay inside the aggregate's own tree and are pre-approved
 * (see {@code SessionConfigFactory}). Every tool takes the caller's {@code sessionId}; for a Docker child the MCP token
 * is bound to it ({@link de.pamir.agentic.ui.config.McpScopeFilter}).
 */
@Component
public class AggregateMcpTools {

	/**
	 * One task of the plan, as the model writes it. Spring AI's schema generator marks every record component required
	 * unless told otherwise — {@code dependsOn}, {@code publishes} and {@code model} are optional.
	 */
	public record PlanTaskInput(String key, String servicePath, String branch, String prompt,
								@JsonProperty(required = false) List<String> dependsOn,
								@JsonProperty(required = false) Boolean publishes,
								@JsonProperty(required = false) String model,
								@JsonProperty(required = false) String supersedes) {
	}

	public record TaskView(String key, String servicePath, String branch, String state, List<String> dependsOn,
						   String childId, String summary, boolean publishes, String prUrl, String droppedBy) {
	}

	private static final int DEFAULT_DIFF_CHARS = 60_000;
	private static final int MAX_DIFF_CHARS = 200_000;

	private final AggregateService aggregates;
	private final AggregatePrService prs;
	private final SessionRepository sessions;
	private final SessionService sessionService;
	private final ChangesService changes;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;

	public AggregateMcpTools(AggregateService aggregates, AggregatePrService prs, SessionRepository sessions,
							 SessionService sessionService, ChangesService changes, JournalPublisher journal, ObjectMapper mapper) {
		this.aggregates = aggregates;
		this.prs = prs;
		this.sessions = sessions;
		this.sessionService = sessionService;
		this.changes = changes;
		this.journal = journal;
		this.mapper = mapper;
	}

	private ParentReviewService parentReviews;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setParentReviews(ParentReviewService parentReviews) {
		this.parentReviews = parentReviews;
	}

	@McpTool(name = "plan_children",
			annotations = @McpTool.McpAnnotations(title = "Plan child tasks", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
			description = "Aggregate sessions only: submit the complete plan — one task per service (servicePath from "
					+ "list_services), each with a unique key, a new branch, a self-contained prompt and dependsOn (keys of "
					+ "tasks that must be DONE first; their handovers are given to the dependent). Waits for the user's "
					+ "approval. Approved tasks whose dependencies are done start automatically as child sessions; the rest "
					+ "start as their dependencies finish. Call it again to amend: tasks that have not started can be "
					+ "changed or left out, started ones stay — except a failed or blocked task, which can leave the plan: "
					+ "name it in `drop`, or give its replacement (a new key) `supersedes`. Tasks depending on it must be "
					+ "pointed at the replacement in the same call. The whole amendment again waits for the user's approval.")
	public List<TaskView> planChildren(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt") String sessionId,
			@McpToolParam(required = true, description = "The complete list of tasks. Set publishes=true on a task whose service PUBLISHES an "
					+ "artifact (library, client) that other tasks consume: after its child is done the user merges its pull request, CI publishes, "
					+ "the user names the version — only then do the tasks depending on it start") List<PlanTaskInput> tasks,
			@McpToolParam(required = false, description = "Keys of FAILED or BLOCKED tasks to take out of the plan (they stop "
					+ "counting for \"every task is done\"; their child sessions stay open for the user to close)") List<String> drop) {
		UUID id = aggregateId(sessionId);
		List<AggregateService.PlanTask> proposed = new ArrayList<>();
		for (PlanTaskInput t : tasks == null ? List.<PlanTaskInput>of() : tasks) {
			proposed.add(new AggregateService.PlanTask(t.key(), t.servicePath(), t.branch(), t.prompt(), t.dependsOn(),
					Boolean.TRUE.equals(t.publishes()), t.model(), t.supersedes()));
		}
		return aggregates.plan(id, proposed, drop == null ? List.of() : drop).stream().map(AggregateMcpTools::view).toList();
	}

	/** The pre-S4 call shape (no drop list); not an MCP tool itself. */
	public List<TaskView> planChildren(String sessionId, List<PlanTaskInput> tasks) {
		return planChildren(sessionId, tasks, null);
	}

	@McpTool(name = "plan_status",
			annotations = @McpTool.McpAnnotations(title = "Plan status", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false),
			description = "Aggregate sessions only: every task of the plan with its state (waiting, running, done, blocked, "
					+ "failed, dropped, or a publish-chain state), its child session and the summary it reported — for recovery "
					+ "after a restart or a long wait.")
	public List<TaskView> planStatus(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt") String sessionId) {
		return aggregates.tasksOf(aggregateId(sessionId)).stream().map(AggregateMcpTools::view).toList();
	}

	@McpTool(name = "message_child",
			annotations = @McpTool.McpAnnotations(title = "Message a child session", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
			description = "Aggregate sessions only: send a message to the child session of a task (waking it if parked) — "
					+ "e.g. to unblock it or to ask for a change. It answers by working and, when done, calling report_result again. "
					+ "Messaging a done task (or one whose pull request is still open) reopens it: it is running again until the "
					+ "child reports, and dependents that have not started wait for that report. A merged or published task cannot "
					+ "be reopened — add a new task with plan_children instead. A session that spawned children with spawn_child_session "
					+ "may use it too: taskKey is then the child's session id (or its name / service folder), and the child is asked to "
					+ "fix, commit and report_result again.")
	public String messageChild(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt") String sessionId,
			@McpToolParam(required = true, description = "The task key from the plan (a parent that used spawn_child_session: the child's session id, name or service folder)") String taskKey,
			@McpToolParam(required = true, description = "What the child should do or know") String message) {
		SessionEntity caller = sessions.get(UUID.fromString(sessionId));
		if (!caller.isAggregate()) {
			if (parentReviews == null) {
				throw new IllegalStateException("this tool is for aggregate sessions only");
			}
			return parentReviews.messageChild(caller, taskKey, message);
		}
		AggregateTask task = aggregates.task(aggregateId(sessionId), taskKey);
		if (task.childId() == null) {
			throw new IllegalStateException("task '" + taskKey + "' has no child session yet (state: " + task.state() + ")");
		}
		String reopened = aggregates.reopenForMessage(task.aggregateId(), taskKey);
		String text = "[message from the aggregate]: " + message;
		if (reopened != null) {
			text += "\n\n[Artus] Your task \"" + taskKey + "\" is reopened for this. When you are done, COMMIT the change and call "
					+ "report_result again (status done, or blocked/failed).";
		}
		sessionService.sendUserMessage(task.childId(), text);
		return "sent to " + sessions.get(task.childId()).name() + (reopened == null ? "" : "; " + reopened);
	}

	@McpTool(name = "read_child_changes",
			annotations = @McpTool.McpAnnotations(title = "Read a child's changes", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false),
			description = "Aggregate sessions only: the changed files and a capped unified diff of a child's branch against "
					+ "its base — verify a handover against what was actually changed before summarizing it.")
	public Map<String, Object> readChildChanges(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt") String sessionId,
			@McpToolParam(required = true, description = "The task key from the plan") String taskKey,
			@McpToolParam(required = false, description = "Max diff characters (default 60000, cap 200000)") Integer maxChars) {
		AggregateTask task = aggregates.task(aggregateId(sessionId), taskKey);
		if (task.childId() == null) {
			throw new IllegalStateException("task '" + taskKey + "' has no child session yet (state: " + task.state() + ")");
		}
		SessionEntity child = sessions.get(task.childId());
		Path worktree = Path.of(child.worktreePath());
		int cap = maxChars == null ? DEFAULT_DIFF_CHARS : Math.max(1_000, Math.min(maxChars, MAX_DIFF_CHARS));
		ChangesService.ChangeList list = changes.list(worktree, child.baseBranch());
		ChangesService.DiffSnapshot diff = changes.unifiedDiff(worktree, child.baseBranch(), cap);
		return Map.of("task", taskKey, "branch", child.branch(), "baseBranch", child.baseBranch(),
				"files", list.files().stream().map(f -> Map.of("path", f.path(), "status", f.status())).toList(),
				"diff", diff.text(), "diffOmittedFiles", diff.omitted());
	}

	@McpTool(name = "record_summary",
			annotations = @McpTool.McpAnnotations(title = "Record the cross-service summary", readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = false),
			description = "Aggregate sessions only: store the final cross-service summary (what changed per service, contract "
					+ "changes, merge/release order, open issues) — shown on the aggregate's summary card. The latest call wins.")
	public String recordSummary(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt") String sessionId,
			@McpToolParam(required = true, description = "The summary, Markdown") String summary) {
		UUID id = aggregateId(sessionId);
		ObjectNode payload = mapper.createObjectNode().put("summary", summary);
		payload.set("tasks", mapper.valueToTree(aggregates.tasksOf(id).stream().map(AggregateMcpTools::view).toList()));
		journal.record(id, "aggregate_summary", payload);
		return "recorded";
	}

	@McpTool(name = "open_child_prs",
			annotations = @McpTool.McpAnnotations(title = "Open cross-linked pull requests", readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = true),
			description = "Aggregate sessions only: push every DONE child's branch and open one pull request each (those with commits "
					+ "and no PR yet), then edit every PR's description to list all the PRs and the order to merge them in. Pushes to the "
					+ "remote and posts to GitHub as the user, so it waits for the user's approval. Safe to run again: existing PRs are "
					+ "kept (their descriptions are refreshed) and one child's failure does not stop the others. Returns one result per task.")
	public List<AggregatePrService.PrResult> openChildPrs(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt") String sessionId,
			@McpToolParam(required = true, description = "The shared title of the change; each PR is titled \"<title> (<service>)\"") String title) {
		return prs.openPrs(aggregateId(sessionId), title);
	}

	private static TaskView view(AggregateTask t) {
		return new TaskView(t.key(), t.servicePath(), t.branch(), t.state(), t.dependsOn(),
				t.childId() == null ? null : t.childId().toString(),
				t.handover() == null ? null : t.handover().path("summary").asText(null),
				t.publishes(), t.handover() == null ? null : t.handover().path("prUrl").asText(null),
				t.handover() == null ? null : t.handover().path("droppedBy").asText(null));
	}

	/** The caller must be an aggregate session. */
	private UUID aggregateId(String sessionId) {
		UUID id;
		try {
			id = UUID.fromString(sessionId);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("sessionId is not a valid session id: " + sessionId);
		}
		SessionEntity s;
		try {
			s = sessions.get(id);
		} catch (NoSuchElementException e) {
			throw new NoSuchElementException("no session found for sessionId: " + sessionId);
		}
		if (!s.isAggregate()) {
			throw new IllegalStateException("this tool is for aggregate sessions only");
		}
		return id;
	}
}
