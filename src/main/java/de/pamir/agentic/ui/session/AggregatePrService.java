package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Cross-linked pull requests for an aggregate (docs/plan/phase-27-docker-and-aggregate-sessions.md decision 8): one PR per
 * finished child that has commits, then every PR body gets a "Related pull requests" section with the merge order. Re-runnable:
 * a child that already has a PR keeps it (only its body is refreshed), and one child's failure never stops the others. Uses the
 * host's ambient {@code gh}/git auth through {@link GitOpsService} — the token never enters a container.
 */
@Service
public class AggregatePrService {

	private static final Logger log = LoggerFactory.getLogger(AggregatePrService.class);
	private static final int MAX_TEXT = 3000;

	/** {@code status}: {@code opened}, {@code existing}, {@code skipped} or {@code failed}. */
	public record PrResult(String key, String status, String url, String reason) {
	}

	private final AggregateTaskRepository tasks;
	private final SessionRepository sessions;
	private final GitOpsService gitOps;
	/** Phase 28 track X: starts a child's PR-bot / CI loop once its PR exists. Null in unit tests built without it. */
	private ReviewLoopService review;

	@org.springframework.beans.factory.annotation.Autowired
	void setReview(ReviewLoopService review) {
		this.review = review;
	}

	/** Drafts a child's PR title from its whole branch. Null in unit tests built without it. */
	private GitAssistService assist;

	@org.springframework.beans.factory.annotation.Autowired
	void setAssist(GitAssistService assist) {
		this.assist = assist;
	}

	public AggregatePrService(AggregateTaskRepository tasks, SessionRepository sessions, GitOpsService gitOps) {
		this.tasks = tasks;
		this.sessions = sessions;
		this.gitOps = gitOps;
	}

	public List<PrResult> openPrs(UUID aggregateId, String title) {
		return openPrs(aggregateId, title, null);
	}

	/**
	 * @param outstanding the last integration round's findings that were not re-reviewed (a capped review): each PR description lists the
	 *                    ones about its own service and the cross-service ones, labelled as not re-reviewed
	 */
	public List<PrResult> openPrs(UUID aggregateId, String title, JsonNode outstanding) {
		SessionEntity aggregate = sessions.get(aggregateId);
		if (!aggregate.isAggregate()) {
			throw new IllegalStateException("this session is not an aggregate session");
		}
		if (title == null || title.isBlank()) {
			throw new IllegalArgumentException("a title is required");
		}
		List<AggregateTask> all = tasks.findByAggregate(aggregateId);
		List<PrResult> results = new ArrayList<>();
		Map<String, String> urls = new LinkedHashMap<>();   // task key -> PR url, in merge order below
		for (AggregateTask task : inMergeOrder(all)) {
			results.add(openOne(aggregate, task, title, urls, outstanding));
		}
		if (urls.size() >= 2) {
			refreshBodies(aggregate, all, urls, results, outstanding);
		}
		return inTaskOrder(results, all);
	}

	/** Publish chain (decision 5a): the PR of one {@code publishes} task, titled after the aggregate. Same rules as {@link #openPrs}. */
	public PrResult openForTask(SessionEntity aggregate, AggregateTask task) {
		return openOne(aggregate, task, aggregate.name(), new LinkedHashMap<>(), null);
	}

	private PrResult openOne(SessionEntity aggregate, AggregateTask task, String title, Map<String, String> urls, JsonNode outstanding) {
		if (!AggregateTask.DONE.equals(task.state()) && !task.inPublishChain()) {
			return new PrResult(task.key(), "skipped", null, "the task is " + task.state() + ", not done");
		}
		SessionEntity child = task.childId() == null ? null : sessions.find(task.childId()).orElse(null);
		if (child == null || child.state() == SessionState.CLOSED) {
			return new PrResult(task.key(), "skipped", null, "its child session is closed (the worktree is gone)");
		}
		Path worktree = Path.of(child.worktreePath());
		if (child.prUrl() != null && !child.prUrl().isBlank()) {
			urls.put(task.key(), child.prUrl());
			return pushNewCommits(aggregate, task, child, worktree);
		}
		try {
			if (gitOps.status(worktree, child.baseBranch()).aheadOfBase() <= 0) {
				return new PrResult(task.key(), "skipped", null, "no commits on the branch beyond " + child.baseBranch());
			}
			String url = gitOps.createPullRequest(worktree, child.branch(), prTitle(aggregate, title, draftTitle(child), gitOps.logVsBase(worktree, child.baseBranch(), 1)),
					body(aggregate, task, null, null, outstanding));
			sessions.attachPr(child.id(), url, gitOps.headSha(worktree)); // the CI poller tracks it from here on
			startChildLoop(child);
			urls.put(task.key(), url);
			return new PrResult(task.key(), "opened", url, null);
		} catch (RuntimeException e) {
			log.warn("aggregate {}: PR for {} failed: {}", aggregate.id(), task.key(), e.getMessage());
			return new PrResult(task.key(), "failed", null, e.getMessage());
		}
	}

	/**
	 * The PR exists, but the child may have committed since — a CI fix, most often. A Docker child has no git credentials
	 * (its container never sees the user's auth), so the backend pushes for it, then re-arms the CI poller on the new head
	 * (handover H1). A no-op push ("Everything up-to-date") is harmless when the child pushed by itself.
	 */
	/** The PR exists: its PR-bot / CI loop (the child's review block) starts. A failure here never fails the PR. */
	private void startChildLoop(SessionEntity child) {
		if (review == null) {
			return;
		}
		try {
			review.startStageB(child.id());
		} catch (RuntimeException e) {
			log.warn("child {}: could not start its PR-bot loop: {}", child.id(), e.getMessage());
		}
	}

	private PrResult pushNewCommits(SessionEntity aggregate, AggregateTask task, SessionEntity child, Path worktree) {
		try {
			String head = gitOps.headSha(worktree);
			if (java.util.Objects.equals(head, child.prHeadSha())) {
				return new PrResult(task.key(), "existing", child.prUrl(), null);
			}
			gitOps.push(worktree, child.branch());
			sessions.attachPr(child.id(), child.prUrl(), head); // new head: CI status back to PENDING
			return new PrResult(task.key(), "existing", child.prUrl(), "pushed the new commits to the existing pull request");
		} catch (RuntimeException e) {
			log.warn("aggregate {}: pushing {}'s new commits failed: {}", aggregate.id(), task.key(), e.getMessage());
			return new PrResult(task.key(), "failed", child.prUrl(), "the pull request exists, but pushing the new commits failed: " + e.getMessage());
		}
	}

	/** Second pass: every PR body lists all the PRs and the order to merge them in. */
	private void refreshBodies(SessionEntity aggregate, List<AggregateTask> all, Map<String, String> urls, List<PrResult> results, JsonNode outstanding) {
		List<AggregateTask> ordered = inMergeOrder(all).stream().filter(t -> urls.containsKey(t.key())).toList();
		for (AggregateTask task : ordered) {
			SessionEntity child = sessions.find(task.childId()).orElse(null);
			if (child == null) {
				continue;
			}
			try {
				gitOps.editPullRequestBody(Path.of(child.worktreePath()), urls.get(task.key()), body(aggregate, task, ordered, urls, outstanding));
			} catch (RuntimeException e) {
				log.warn("aggregate {}: could not update the body of {}: {}", aggregate.id(), urls.get(task.key()), e.getMessage());
				results.replaceAll(r -> r.key().equals(task.key())
						? new PrResult(r.key(), r.status(), r.url(), "the PR exists, but linking it to the others failed: " + e.getMessage())
						: r);
			}
		}
	}

	/** Dependencies first (stable for independent tasks) — the order the PRs should be merged in. */
	static List<AggregateTask> inMergeOrder(List<AggregateTask> all) {
		List<AggregateTask> out = new ArrayList<>();
		java.util.Set<String> placed = new java.util.HashSet<>();
		List<AggregateTask> rest = new ArrayList<>(all);
		while (!rest.isEmpty()) {
			boolean progressed = false;
			for (var it = rest.iterator(); it.hasNext(); ) {
				AggregateTask t = it.next();
				if (placed.containsAll(t.dependsOn())) {
					out.add(t);
					placed.add(t.key());
					it.remove();
					progressed = true;
				}
			}
			if (!progressed) { // cannot happen for a validated plan; never loop forever on a damaged one
				out.addAll(rest);
				break;
			}
		}
		return out;
	}

	private static List<PrResult> inTaskOrder(List<PrResult> results, List<AggregateTask> all) {
		List<PrResult> out = new ArrayList<>();
		for (AggregateTask t : all) {
			results.stream().filter(r -> r.key().equals(t.key())).findFirst().ifPresent(out::add);
		}
		return out;
	}

	/** The PR description: the child's own report (defanged), then the cross-links. */
	static String body(SessionEntity aggregate, AggregateTask task, List<AggregateTask> ordered, Map<String, String> urls) {
		return body(aggregate, task, ordered, urls, null);
	}

	static String body(SessionEntity aggregate, AggregateTask task, List<AggregateTask> ordered, Map<String, String> urls, JsonNode outstanding) {
		StringBuilder sb = new StringBuilder();
		JsonNode h = task.handover();
		sb.append(field(h, "summary", null));
		sb.append(field(h, "contractChanges", "Contract changes"));
		sb.append(field(h, "openIssues", "Open issues"));
		sb.append(field(h, "testStatus", "Tests"));
		String checklist = de.pamir.agentic.ui.auto.Dod.prChecklist(aggregate.dod()); // phase 29: the ticket's definition of done
		if (!checklist.isEmpty()) {
			sb.append("\n").append(defang(checklist));
		}
		sb.append(reviewSection(task, outstanding != null && !outstanding.isEmpty() ? outstanding : task.handover() == null ? null : task.handover().get("reviewOutstanding")));
		sb.append("\n---\nPart of the cross-service change **").append(defang(aggregate.name())).append("** (an Artus aggregate session).\n");
		if (ordered != null && urls != null) {
			sb.append("\n### Related pull requests — merge in this order\n");
			int n = 1;
			for (AggregateTask t : ordered) {
				String service = Path.of(t.servicePath()).getFileName().toString();
				sb.append(n++).append(". ").append(service).append(" — ").append(urls.get(t.key()))
						.append(t.key().equals(task.key()) ? "  ← this PR" : "").append('\n');
			}
		}
		return sb.toString();
	}

	/**
	 * Findings of a cross-service review that nobody re-reviewed (the round cap was reached): the ones about this service and the
	 * cross-service ones, as the reviewer wrote them (defanged) — never a claim that they are resolved.
	 */
	static String reviewSection(AggregateTask task, JsonNode outstanding) {
		return reviewSection(task.servicePath(), outstanding);
	}

	static String reviewSection(String servicePath, JsonNode outstanding) {
		if (outstanding == null || !outstanding.isArray() || outstanding.isEmpty()) {
			return "";
		}
		String service = java.nio.file.Path.of(servicePath).getFileName().toString();
		StringBuilder sb = new StringBuilder();
		for (JsonNode f : outstanding) {
			String s = f.path("service").asText("cross-service");
			if (!(s.equals(service) || s.startsWith(service + "(") || s.equals("cross-service"))) {
				continue;
			}
			sb.append("- **").append(f.path("id").asText()).append("** (").append(f.path("severity").asText()).append(", ").append(defang(s)).append(')');
			if (f.hasNonNull("path") && !f.path("path").asText().isBlank()) {
				sb.append(" `").append(f.path("path").asText()).append(f.hasNonNull("line") ? ":" + f.path("line").asInt() : "").append('`');
			}
			sb.append(" — ").append(defang(f.path("body").asText().replaceAll("\\s+", " "))).append('\n');
		}
		return sb.length() == 0 ? "" : "\n### Cross-service review — not re-reviewed\nThe fixes for these findings were not looked at again.\n" + sb;
	}

	private static String field(JsonNode handover, String name, String heading) {
		if (handover == null || !handover.hasNonNull(name) || handover.get(name).asText().isBlank()) {
			return "";
		}
		String text = defang(handover.get(name).asText());
		return heading == null ? text + "\n" : "\n**" + heading + ":** " + text + "\n";
	}

	/**
	 * Child-written text ends up in a pull request created with the user's GitHub account: an {@code @mention} in it would
	 * notify someone as the user. A zero-width space breaks the mention without changing how it reads.
	 */
	/** Capped and {@code @mention}-defanged ({@link Untrusted#defangMentions}) — for text Artus writes into a PR as the user. */
	/**
	 * A child's PR title. The PR already says which repository it is in, so no service suffix. When the coordinator's title is just its
	 * own name (the automatic case: the session is named after the ticket) the title describes this child's change instead — its newest
	 * commit's subject, "TICKET: " prefixed unless it already is. A title the aggregate chose itself (open_child_prs) is kept as given.
	 */
	static String prTitle(SessionEntity coordinator, String requested, String drafted, List<GitOpsService.LogEntry> newestFirst) {
		boolean automatic = requested == null || requested.isBlank() || requested.equals(coordinator.name());
		String subject = drafted != null && !drafted.isBlank() ? drafted.strip()
				: newestFirst.isEmpty() ? "" : newestFirst.get(0).subject().strip();
		if (!automatic || subject.isBlank()) {
			return defang(requested == null ? coordinator.name() : requested).replace('\n', ' ');
		}
		String ticket = coordinator.ticketRef();
		return defang(ticket == null || ticket.isBlank() ? subject : GitAssistService.withTicketPrefix(subject, ticket)).replace('\n', ' ');
	}

	/** The model's title for this child's PR (all its commits and its diff), or null when it cannot be drafted — never fails the PR. */
	private String draftTitle(SessionEntity child) {
		if (assist == null) {
			return null;
		}
		try {
			return assist.suggestPr(child.id(), SystemTurnLane.BACKGROUND).title();
		} catch (RuntimeException e) {
			log.debug("child {}: no drafted PR title, using its newest commit: {}", child.id(), e.getMessage());
			return null;
		}
	}

	static String defang(String text) {
		String capped = text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) + "…" : text;
		return Untrusted.defangMentions(capped);
	}
}
