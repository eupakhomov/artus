package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.review.ReviewConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 28 track X, step X4: a 7.4 parent (a development session that spawned children with {@code spawn_child_session}) becomes a
 * lightweight coordinator. {@code request_review} is refused until every open child has reported since the parent's last message to it
 * and has a clean worktree; the review then covers the parent's and every child's exact commits (one reviewer over exported snapshots,
 * stage {@code I}); the findings go to the parent, which fixes its own and forwards the rest with {@code message_child}; at the end Artus
 * opens the children's pull requests (and the parent's, through the ordinary loop), cross-linked, and starts each child's PR-bot / CI loop.
 */
@Service
public class ParentReviewService {

	private static final Logger log = LoggerFactory.getLogger(ParentReviewService.class);
	static final String PARENT_MESSAGE = "parent_message";
	private static final int MAX_LIST = 15;

	private final SessionRepository sessions;
	private final GitWorktreeService worktrees;
	private final GitOpsService gitOps;
	private final GroupSnapshots snapshots;
	private final ReviewLoopService loop;
	private final SessionService sessionService;
	private final EventJournal journalStore;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;

	/** Drafts a child's PR title from its whole branch. Null in unit tests built without it. */
	private GitAssistService assist;

	@org.springframework.beans.factory.annotation.Autowired
	void setAssist(GitAssistService assist) {
		this.assist = assist;
	}

	private String draftTitle(SessionEntity child) {
		if (assist == null) {
			return null;
		}
		try {
			return assist.suggestPr(child.id(), SystemTurnLane.BACKGROUND).title();
		} catch (RuntimeException e) {
			return null; // falls back to the child's newest commit
		}
	}

	public ParentReviewService(SessionRepository sessions, GitWorktreeService worktrees, GitOpsService gitOps, GroupSnapshots snapshots,
							   ReviewLoopService loop, SessionService sessionService, EventJournal journalStore, JournalPublisher journal,
							   ObjectMapper mapper) {
		this.sessions = sessions;
		this.worktrees = worktrees;
		this.gitOps = gitOps;
		this.snapshots = snapshots;
		this.loop = loop;
		this.sessionService = sessionService;
		this.journalStore = journalStore;
		this.journal = journal;
		this.mapper = mapper;
	}

	// ------------------------------------------------------------------ request_review for a parent

	/** Whether {@code request_review} of this session is a group review: a standalone, self-reviewing session with open children. */
	boolean applies(SessionEntity dev) {
		if (dev.isAggregate() || dev.parentSessionId() != null || dev.reviewOf() != null || !ReviewConfig.selfEnabled(dev.reviewConfig())) {
			return false;
		}
		String state = dev.reviewState();
		return (state == null || ReviewLoopService.SELF_FIXING.equals(state) || ReviewLoopService.IDLE.equals(state)) && !openChildren(dev).isEmpty();
	}

	/** Called under the loop lock by {@link ReviewLoopService#requestReview}. */
	String request(SessionEntity dev, String notes) {
		List<SessionEntity> children = openChildren(dev);
		List<String> missing = gate(dev, children);
		if (!missing.isEmpty()) {
			throw new IllegalStateException("not yet: the review covers you and your children together, and " + String.join("; ", missing)
					+ ". Tell the child what is needed with message_child (children report with report_result once their work is committed), "
					+ "then call request_review again.");
		}
		SnapshotSet set = snapshots.forParent(dev, children);
		if (set.changes().isEmpty()) {
			throw new IllegalStateException("there is nothing to review: neither you nor your children have commits beyond the base branch");
		}
		GroupReviews.Start result = loop.startGroupReview(dev.id(), GroupReviews.STAGE_INTEGRATION, set, notes);
		return switch (result) {
			case STARTED -> "Review requested over " + set.changes().size() + " service(s): your own change and " + children.size()
					+ " child session(s). END YOUR TURN NOW — the findings arrive as a new message (or nothing arrives if the reviewer approves). "
					+ "Do not keep working meanwhile.";
			case BUSY -> throw new IllegalStateException("a review is already in progress — end your turn and wait for its result");
			case FINISHED -> "The review is finished (the round cap was reached or nothing new was committed). Artus opens the pull requests next. "
					+ "End your turn — nothing more is needed.";
		};
	}

	/** What stops a review right now, one line per problem (empty = go). Package-private for tests. */
	List<String> gate(SessionEntity parent, List<SessionEntity> children) {
		List<String> problems = new ArrayList<>();
		List<String> own = worktrees.dirtyFiles(Path.of(parent.worktreePath()));
		if (!own.isEmpty()) {
			problems.add("you have uncommitted changes (" + clip(own) + ")");
		}
		for (SessionEntity child : children) {
			String why = childProblem(child);
			if (why != null) {
				problems.add("child \"" + child.name() + "\" " + why);
			}
		}
		return problems;
	}

	private String childProblem(SessionEntity child) {
		if (child.state() != SessionState.IDLE && child.state() != SessionState.PARKED) {
			return "is still working (" + child.state().name().toLowerCase() + ")";
		}
		long since = journalStore.lastEventOfType(child.id(), PARENT_MESSAGE).map(e -> e.seq()).orElse(0L);
		if (!journalStore.hasEventsAfter(child.id(), since, List.of("child_reported"))) {
			return since == 0 ? "has not reported yet (report_result)" : "has not reported since your last message to it";
		}
		List<String> dirty = worktrees.dirtyFiles(Path.of(child.worktreePath()));
		if (!dirty.isEmpty()) {
			return "has uncommitted changes (" + clip(dirty) + ")";
		}
		return null;
	}

	private static String clip(List<String> files) {
		return String.join(", ", files.size() > MAX_LIST ? files.subList(0, MAX_LIST) : files) + (files.size() > MAX_LIST ? " … (+" + (files.size() - MAX_LIST) + " more)" : "");
	}

	List<SessionEntity> openChildren(SessionEntity parent) {
		return sessions.findByParent(parent.id()).stream()
				.filter(c -> c.reviewOf() == null && c.state() != SessionState.CLOSED && c.state() != SessionState.CLOSING).toList();
	}

	// ------------------------------------------------------------------ message_child for a parent

	/** {@code message_child} for a 7.4 parent: {@code childRef} is the child's session id, or its (unique) name or service folder. */
	public String messageChild(SessionEntity parent, String childRef, String message) {
		if (parent.isAggregate() || parent.parentSessionId() != null) {
			throw new IllegalStateException("only a session that spawned children can message them");
		}
		SessionEntity child = resolveChild(parent, childRef);
		journal.record(child.id(), PARENT_MESSAGE, mapper.createObjectNode().put("parentId", parent.id().toString()));
		sessionService.deliverOrHold(child.id(), "[message from parent \"" + parent.name() + "\"]: " + message
				+ "\n\n[Artus] When you are done, COMMIT the change and call report_result again.");
		return "sent to " + child.name() + " — it reports back with report_result";
	}

	private SessionEntity resolveChild(SessionEntity parent, String ref) {
		List<SessionEntity> children = openChildren(parent);
		if (ref == null || ref.isBlank()) {
			throw new IllegalArgumentException("say which child: its session id, name or service folder (check_children lists them)");
		}
		String key = ref.strip();
		List<SessionEntity> hits = children.stream().filter(c -> c.id().toString().equals(key)).toList();
		if (hits.isEmpty()) {
			hits = children.stream().filter(c -> c.name().equals(key)).toList();
		}
		if (hits.isEmpty()) {
			hits = children.stream().filter(c -> c.servicePath() != null && Path.of(c.servicePath()).getFileName().toString().equals(key)).toList();
		}
		if (hits.size() != 1) {
			throw new IllegalArgumentException(hits.isEmpty() ? "no open child matches '" + key + "' (check_children lists them)"
					: "'" + key + "' matches " + hits.size() + " children — use the session id");
		}
		return hits.get(0);
	}

	// ------------------------------------------------------------------ after the review: pull requests

	@EventListener
	public void onGroupReviewFinished(GroupReviewFinished event) {
		SessionEntity parent = sessions.find(event.coordinatorId()).orElse(null);
		if (parent == null || parent.isAggregate() || parent.parentSessionId() != null || parent.state() == SessionState.CLOSED
				|| parent.state() == SessionState.CLOSING) {
			return;
		}
		if (!GroupReviews.STAGE_INTEGRATION.equals(event.stage())) {
			return;
		}
		boolean auto = !"manual".equals(parent.reviewConfig() == null ? "auto" : parent.reviewConfig().path("openPr").asText("auto"));
		List<String> lines = new ArrayList<>();
		if (auto) {
			Map<String, String> opened = openChildPrs(parent, event.approved() ? null : event.outstanding(), lines);
			if (!opened.isEmpty()) {
				journal.record(parent.id(), "review_note", mapper.createObjectNode().put("message",
						"Artus opened the children's pull requests: " + String.join("; ", lines)));
			}
		}
		loop.proceedAfterGroupReview(parent.id(), "the cross-service review ended: " + event.reason());
	}

	/** One PR per open child with commits and none yet; an existing PR just gets its new commits pushed. A failure never stops the others. */
	Map<String, String> openChildPrs(SessionEntity parent, JsonNode outstanding, List<String> report) {
		Map<String, String> urls = new LinkedHashMap<>();
		for (SessionEntity child : openChildren(parent)) {
			String service = serviceOf(child);
			Path worktree = Path.of(child.worktreePath());
			try {
				if (child.prUrl() != null && !child.prUrl().isBlank()) {
					String head = gitOps.headSha(worktree);
					if (!java.util.Objects.equals(head, child.prHeadSha())) {
						gitOps.push(worktree, child.branch());
						sessions.attachPr(child.id(), child.prUrl(), head);
					}
					urls.put(service, child.prUrl());
					report.add(service + ": existing " + child.prUrl());
					continue;
				}
				if (gitOps.status(worktree, child.baseBranch()).aheadOfBase() <= 0) {
					report.add(service + ": skipped (no commits beyond " + child.baseBranch() + ")");
					continue;
				}
				String url = gitOps.createPullRequest(worktree, child.branch(), AggregatePrService.prTitle(parent, parent.name(), draftTitle(child), gitOps.logVsBase(worktree, child.baseBranch(), 1)),
						childBody(parent, child, service, outstanding, null, null));
				sessions.attachPr(child.id(), url, gitOps.headSha(worktree));
				startChildLoop(child);
				urls.put(service, url);
				report.add(service + ": opened " + url);
			} catch (RuntimeException e) {
				log.warn("parent {}: PR for child {} failed: {}", parent.id(), child.id(), e.getMessage());
				report.add(service + ": failed (" + e.getMessage() + ")");
			}
		}
		return urls;
	}

	private void startChildLoop(SessionEntity child) {
		try {
			loop.startStageB(child.id());
		} catch (RuntimeException e) {
			log.warn("child {}: could not start its PR-bot loop: {}", child.id(), e.getMessage());
		}
	}

	/** The parent's PR body gets this appended (see {@code ReviewPrService}): the children's pull requests. Empty when there are none. */
	String relatedSection(SessionEntity parent) {
		List<String> lines = new ArrayList<>();
		for (SessionEntity child : openChildren(parent)) {
			if (child.prUrl() != null && !child.prUrl().isBlank()) {
				lines.add("- " + serviceOf(child) + " — " + child.prUrl());
			}
		}
		return lines.isEmpty() ? "" : "\n\n### Related pull requests (children of this change)\n" + String.join("\n", lines) + "\n";
	}

	/** The parent's PR exists now: every child's PR description gets the full cross-link list. Failures are logged, never thrown. */
	void linkChildren(SessionEntity parent) {
		SessionEntity fresh = sessions.find(parent.id()).orElse(null);
		if (fresh == null || fresh.prUrl() == null || fresh.prUrl().isBlank()) {
			return;
		}
		Map<String, String> urls = new LinkedHashMap<>();
		List<SessionEntity> withPr = openChildren(fresh).stream().filter(c -> c.prUrl() != null && !c.prUrl().isBlank()).toList();
		withPr.forEach(c -> urls.put(serviceOf(c), c.prUrl()));
		if (urls.isEmpty()) {
			return;
		}
		for (SessionEntity child : withPr) {
			try {
				gitOps.editPullRequestBody(Path.of(child.worktreePath()), child.prUrl(), childBody(fresh, child, serviceOf(child), null, urls, fresh.prUrl()));
			} catch (RuntimeException e) {
				log.warn("parent {}: could not link {}: {}", fresh.id(), child.prUrl(), e.getMessage());
			}
		}
	}

	private String childBody(SessionEntity parent, SessionEntity child, String service, JsonNode outstanding, Map<String, String> urls, String parentUrl) {
		StringBuilder sb = new StringBuilder();
		String summary = journalStore.lastEventOfType(child.id(), "child_reported").map(e -> e.payload().path("summary").asText("")).orElse("");
		sb.append(summary.isBlank() ? "Changes on " + child.branch() + ".\n" : AggregatePrService.defang(summary) + "\n");
		sb.append(AggregatePrService.reviewSection(child.servicePath() == null ? child.repoPath() : child.servicePath(), outstanding));
		sb.append("\n---\nPart of the cross-service change **").append(AggregatePrService.defang(parent.name())).append("** (an Artus session with child sessions).\n");
		if (urls != null && parentUrl != null) {
			sb.append("\n### Related pull requests\n- ").append(AggregatePrService.defang(parent.name()).replaceAll("\\s+", " ")).append(" (parent) — ").append(parentUrl).append('\n');
			urls.forEach((svc, url) -> sb.append("- ").append(svc).append(" — ").append(url).append(svc.equals(service) ? "  ← this PR" : "").append('\n'));
		}
		return sb.toString();
	}

	private static String serviceOf(SessionEntity s) {
		Path name = Path.of(s.servicePath() == null ? s.repoPath() : s.servicePath()).getFileName();
		return name == null ? s.name() : name.toString();
	}
}
