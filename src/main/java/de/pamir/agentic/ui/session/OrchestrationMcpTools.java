package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Multi-service fan-out (docs/plan/phase-7-ux-and-orchestration.md 7.4): a session that's not
 * itself a child can decompose a cross-service task into one child session per affected
 * service and synthesize their reports. Same in-process MCP server as memory (decision 12a,
 * phase-5.3-memory-reflection.md) — spawn is human-gated by the normal tool-permission prompt
 * because {@code allowedTools} only pre-approves the three read-only memory tools by name, not
 * this whole server (see {@code SessionService.create}). Depth 1 only: enforced here, not by
 * hiding tools per session (the server's tool list is static/application-wide).
 */
@Component
public class OrchestrationMcpTools {


	public record ChildInfo(String id, String name, String servicePath, String state, BigDecimal costToDate,
							 boolean reported) {
	}

	private final SettingsService settings;
	private final SessionRepository sessions;
	private final SessionService sessionService;
	private final GitWorktreeService worktrees;
	private final EventJournal journal;
	private final JournalPublisher journalPublisher;
	private final ObjectMapper mapper;
	/** Phase 27 track B; null in unit tests built without it (every parent is then an ordinary 7.4 parent). */
	private final AggregateService aggregates;
	/** Null in unit tests: the default cap applies. */
	private final OrchestrationSettingsService limits;

	public OrchestrationMcpTools(SettingsService settings, SessionRepository sessions, SessionService sessionService,
								  GitWorktreeService worktrees, EventJournal journal, JournalPublisher journalPublisher,
								  ObjectMapper mapper) {
		this(settings, sessions, sessionService, worktrees, journal, journalPublisher, mapper, null, null);
	}

	public OrchestrationMcpTools(SettingsService settings, SessionRepository sessions, SessionService sessionService,
								  GitWorktreeService worktrees, EventJournal journal, JournalPublisher journalPublisher,
								  ObjectMapper mapper, AggregateService aggregates) {
		this(settings, sessions, sessionService, worktrees, journal, journalPublisher, mapper, aggregates, null);
	}

	@org.springframework.beans.factory.annotation.Autowired
	public OrchestrationMcpTools(SettingsService settings, SessionRepository sessions, SessionService sessionService,
								  GitWorktreeService worktrees, EventJournal journal, JournalPublisher journalPublisher,
								  ObjectMapper mapper, AggregateService aggregates, OrchestrationSettingsService limits) {
		this.limits = limits;
		this.aggregates = aggregates;
		this.settings = settings;
		this.sessions = sessions;
		this.sessionService = sessionService;
		this.worktrees = worktrees;
		this.journal = journal;
		this.journalPublisher = journalPublisher;
		this.mapper = mapper;
	}

	@McpTool(name = "list_services",
			annotations = @McpTool.McpAnnotations(title = "List services", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false),
			description = "List the sibling services (git repos or monorepo packages) under this session's "
					+ "ecosystem folder — candidates for spawn_child_session. Errors if no ecosystem folder is "
					+ "configured for this session.")
	public List<GitWorktreeService.ServiceInfo> listServices(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt")
			String sessionId) {
		SessionEntity session = sessionOf(sessionId);
		if (session.ecosystemPath() == null || session.ecosystemPath().isBlank()) {
			throw new IllegalStateException("no ecosystem folder is configured for this session");
		}
		return worktrees.findServices(Path.of(session.ecosystemPath()), monorepoGlobs(),
				settings.current().monorepoDetectionEnabled());
	}

	@McpTool(name = "spawn_child_session",
			annotations = @McpTool.McpAnnotations(title = "Spawn child session", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
			description = "Spawn a child session on another service (from list_services) to work on part of a "
					+ "cross-service task, in its own worktree/branch — a monorepo package gets its own worktree "
					+ "of the same repo, on a new branch. The child reports back via report_result, which wakes "
					+ "this session with the result. Refused if this session is itself a child (depth 1 only), "
					+ "at the session limit, or above the per-parent child cap.")
	public Map<String, String> spawnChildSession(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt")
			String sessionId,
			@McpToolParam(required = true, description = "Absolute path to the service, from list_services")
			String servicePath,
			@McpToolParam(required = true, description = "New branch name to create for the child on that repo")
			String branch,
			@McpToolParam(required = true, description = "The task for the child session to carry out")
			String prompt,
			@McpToolParam(required = false, description = "Model override (e.g. sonnet/opus/haiku) — defaults to this session's own model")
			String model) {
		SessionEntity parent = sessionOf(sessionId);
		if (parent.isAggregate()) {
			throw new IllegalStateException("aggregate sessions plan their children with plan_children (one approval, "
					+ "dependencies, handovers) — spawn_child_session is for ordinary development sessions");
		}
		if (parent.parentSessionId() != null) {
			throw new IllegalStateException("child sessions cannot spawn their own children (depth 1 only)");
		}
		if (parent.reviewOf() != null) {
			throw new IllegalStateException("a review-loop reviewer only reads and reports with submit_review — it cannot spawn sessions");
		}
		if (parent.triage()) {
			throw new IllegalStateException("a triage router only reads and reports with submit_triage — it cannot spawn sessions");
		}
		int maxChildren = limits == null ? OrchestrationSettingsService.DEFAULT_MAX_CHILDREN : limits.maxChildren();
		if (sessions.countChildren(parent.id()) >= maxChildren) {
			throw new IllegalStateException(
					"this session already has the maximum of " + maxChildren + " children (Settings → Orchestration)");
		}
		Path service = Path.of(servicePath).toAbsolutePath().normalize();
		Path repoRoot = worktrees.repoRootOf(service)
				.orElseThrow(() -> new IllegalArgumentException("not a known service under this session's ecosystem: " + servicePath));
		Path ecosystemRoot = parent.ecosystemPath() == null || parent.ecosystemPath().isBlank()
				? null : Path.of(parent.ecosystemPath());
		if (!worktrees.isKnownService(ecosystemRoot, monorepoGlobs(), settings.current().monorepoDetectionEnabled(), repoRoot, service)) {
			throw new IllegalArgumentException("not a known service under this session's ecosystem: " + servicePath);
		}
		String baseBranch = worktrees.defaultBranch(repoRoot);
		String childPrompt = prompt + "\n\nYou are a child session of \"" + parent.name() + "\" working on this "
				+ "service as part of a larger cross-service task. When your task is done, call report_result "
				+ "(with your own sessionId, given in your system prompt) with a concise summary of what you did.";
		ObjectNode overrides = mapper.createObjectNode();
		overrides.put("provider", parent.provider());
		if (parent.dockerEnabled()) {
			// H6: the prompt was written inside a container — the child it starts must be sandboxed too. A child that
			// cannot run in Docker is refused (400 → tool error), never started on the host instead.
			overrides.put("dockerEnabled", true);
			if (parent.dockerImage() != null) {
				overrides.put("dockerImage", parent.dockerImage());
			}
		}
		if (model != null && !model.isBlank()) {
			overrides.put("model", model);
		}
		if (parent.ecosystemPath() != null) {
			overrides.put("ecosystemPath", parent.ecosystemPath());
		}
		overrides.put("kickoffPrompt", childPrompt);
		// phase 28 track X4: the parent's group review covers the child's code; the child only answers its own PR's bot / CI findings
		ObjectNode childReview = de.pamir.agentic.ui.review.ReviewConfig.childLoopBlock(parent.reviewConfig(), false);
		if (childReview != null) {
			overrides.set("review", childReview);
		}
		String childName = service.getFileName() + ": " + branch;
		SessionEntity child = sessionService.create(new SessionService.CreateOptions(childName, branch, baseBranch,
				repoRoot.toString(), null, overrides, null, false).withParent(parent.id()).withServicePath(servicePath));
		// phase 25: the parent's transcript says a child exists and where, not just the model's prose
		record(parent.id(), "child_spawned", mapper.createObjectNode()
				.put("childId", child.id().toString())
				.put("childName", child.name())
				.put("service", service.getFileName().toString()));
		return Map.of("childId", child.id().toString(), "name", child.name());
	}

	@McpTool(name = "check_children",
			annotations = @McpTool.McpAnnotations(title = "Check child sessions", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false),
			description = "List every child ever spawned from this session, with state/cost/whether it has "
					+ "already called report_result — for recovery if a child stalls instead of reporting.")
	public List<ChildInfo> checkChildren(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt")
			String sessionId) {
		SessionEntity parent = sessionOf(sessionId);
		return sessions.findByParent(parent.id()).stream()
				.map(c -> new ChildInfo(c.id().toString(), c.name(), c.servicePath(), c.state().name(),
						journal.costToDate(c.id()), journal.hasEventType(c.id(), "child_reported")))
				.toList();
	}

	@McpTool(name = "report_result",
			annotations = @McpTool.McpAnnotations(title = "Report result to parent", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
			description = "Child sessions only: send a summary of completed work back to the parent session "
					+ "that spawned you. Wakes the parent (even if parked) with your report; you stay open "
					+ "afterward for human review.")
	public String reportResult(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt")
			String sessionId,
			@McpToolParam(required = true, description = "Concise summary of what you did and the outcome")
			String summary,
			@McpToolParam(required = false, description = "done (default) | blocked | failed. Children of an aggregate: "
					+ "\"done\" is refused while you have uncommitted changes — commit first")
			String status,
			@McpToolParam(required = false, description = "Names of artifacts you produced for other services, if any")
			List<String> artifacts,
			@McpToolParam(required = false, description = "Public API/contract changes other services must know about")
			String contractChanges,
			@McpToolParam(required = false, description = "Open issues, follow-ups, risks")
			String openIssues,
			@McpToolParam(required = false, description = "What you ran to verify and the result")
			String testStatus) {
		SessionEntity child = sessionOf(sessionId);
		if (child.parentSessionId() == null) {
			throw new IllegalStateException("this session has no parent — report_result is for child sessions only");
		}
		SessionEntity parent = sessions.get(child.parentSessionId());
		String state = status == null || status.isBlank() ? "done" : status.strip().toLowerCase();
		if (!AggregateService.STATUSES.contains(state)) {
			throw new IllegalArgumentException("status must be one of " + AggregateService.STATUSES);
		}
		boolean aggregateChild = aggregates != null && parent.isAggregate();
		if (aggregateChild) {
			// S1: a task that is already done, publishing or dropped is settled — refused before anything is journaled
			String problem = aggregates.reportProblem(child.id());
			if (problem != null) {
				throw new IllegalStateException(problem);
			}
		}
		if (aggregateChild && "done".equals(state)) {
			// a handover must describe a branch state that exists: uncommitted work would be invisible to everyone else
			List<String> dirty = worktrees.dirtyFiles(Path.of(child.worktreePath()));
			if (!dirty.isEmpty()) {
				throw new IllegalStateException("you have uncommitted changes — commit them on your branch, then report "
						+ "again. Uncommitted: " + String.join(", ", dirty.size() > 15 ? dirty.subList(0, 15) : dirty)
						+ (dirty.size() > 15 ? " … (+" + (dirty.size() - 15) + " more)" : ""));
			}
		}
		String service = Path.of(child.servicePath()).getFileName().toString();
		ObjectNode payload = mapper.createObjectNode()
				.put("childId", child.id().toString())
				.put("childName", child.name())
				.put("service", service)
				.put("summary", summary)
				.put("status", state);
		record(child.id(), "child_reported", payload);
		record(parent.id(), "child_reported", payload);
		if (aggregateChild && aggregates.onChildReported(child.id(),
				new AggregateService.Handover(state, summary, artifacts, contractChanges, openIssues, testStatus))) {
			// the scheduler decides what happens next (start dependents / wake the aggregate on a problem or when all
			// tasks are done) — a routine "done" does not interrupt the aggregate's own turn
			return "reported to aggregate \"" + parent.name() + "\"";
		}
		// phase 25: the report starts a turn on the parent — one that hid itself when it parked
		// would otherwise digest the child's result where nobody sees it
		sessionService.unhide(parent.id());
		sessionService.sendUserMessage(parent.id(), "[child report — " + child.name() + " / " + service + "]: " + summary);
		return "reported to parent \"" + parent.name() + "\"";
	}

	/** The pre-phase-27 call shape (summary only); not an MCP tool itself — the annotated overload above is. */
	public String reportResult(String sessionId, String summary) {
		return reportResult(sessionId, summary, null, null, null, null, null);
	}

	/** Journal + fan out, both sessions see this live. */
	private void record(UUID id, String type, ObjectNode payload) {
		journalPublisher.record(id, type, payload);
	}

	private List<String> monorepoGlobs() {
		return Arrays.stream(settings.current().monorepoServiceGlobs().split(","))
				.map(String::strip).filter(g -> !g.isEmpty()).toList();
	}

	private SessionEntity sessionOf(String sessionId) {
		UUID id;
		try {
			id = UUID.fromString(sessionId);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("sessionId is not a valid session id: " + sessionId);
		}
		try {
			return sessions.get(id);
		} catch (NoSuchElementException e) {
			throw new NoSuchElementException("no session found for sessionId: " + sessionId);
		}
	}
}
