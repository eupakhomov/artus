package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Phase 28 track X: one reviewer over a <em>set</em> of services' exact commits, for a coordinator (an aggregate or a 7.4
 * parent) — the integration review (stage {@code I}) and a publisher's contract review (stage {@code K:<task key>}).
 * It reuses everything of the single-session loop (rounds, reviewer lifecycle, {@code submit_review}, caps, hold/release,
 * restart safety, parking) and differs in three places only: the reviewer's code is a {@link SnapshotSet} of exports, the
 * findings carry a {@code service} (or {@code cross-service}) and go to the <em>coordinator</em>, which routes them, and the
 * end of a review is announced as {@link GroupReviewFinished} instead of opening a PR itself.
 *
 * <p>Not a Spring bean: {@link ReviewLoopService} owns it and shares its lock and state helpers.
 */
final class GroupReviews {

	private static final Logger log = LoggerFactory.getLogger(GroupReviews.class);

	static final String STAGE_INTEGRATION = "I";
	static final String CONTRACT_PREFIX = "K:";
	static final String CROSS_SERVICE = "cross-service";

	enum Start {
		/** A round was queued; its reviewer starts as soon as a session slot is free. */
		STARTED,
		/** A review of this coordinator is already running (or its findings are with the coordinator). */
		BUSY,
		/** Nothing to do: the review ended on the spot (cap reached / nothing new) and {@link GroupReviewFinished} follows. */
		FINISHED
	}

	private final ReviewLoopService loop;
	private final SessionRepository sessions;
	private final ReviewRoundRepository rounds;
	private final SessionService sessionService;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;
	private final SnapshotMaterializer materializer;
	private final ApplicationEventPublisher events;

	GroupReviews(ReviewLoopService loop, SessionRepository sessions, ReviewRoundRepository rounds, SessionService sessionService,
				 JournalPublisher journal, ObjectMapper mapper, SnapshotMaterializer materializer, ApplicationEventPublisher events) {
		this.loop = loop;
		this.sessions = sessions;
		this.rounds = rounds;
		this.sessionService = sessionService;
		this.journal = journal;
		this.mapper = mapper;
		this.materializer = materializer;
		this.events = events;
	}

	static String contractStage(String taskKey) {
		return CONTRACT_PREFIX + taskKey;
	}

	/** Stage {@code A} is the single-session self-review, {@code B}/{@code C} the PR bot and CI; everything else is a group review. */
	static boolean isGroupStage(String stage) {
		return STAGE_INTEGRATION.equals(stage) || (stage != null && stage.startsWith(CONTRACT_PREFIX));
	}

	static String label(String stage) {
		return STAGE_INTEGRATION.equals(stage) ? "Integration" : "Contract (task \"" + stage.substring(CONTRACT_PREFIX.length()) + "\")";
	}

	// ------------------------------------------------------------------ starting

	Start start(UUID coordinatorId, String stage, SnapshotSet set, String notes) {
		if (set.changes().isEmpty()) {
			throw new IllegalArgumentException("there is nothing to review: the snapshot set has no changed service");
		}
		synchronized (loop.lock(coordinatorId)) {
			SessionEntity c = sessions.get(coordinatorId);
			if (!ReviewConfig.selfEnabled(c.reviewConfig())) {
				throw new IllegalStateException("cross-service review is not enabled for this session (Review → Self-review)");
			}
			String state = c.reviewState();
			if (state != null && !ReviewLoopService.IDLE.equals(state) && !ReviewLoopService.SELF_FIXING.equals(state)
					&& !ReviewLoopService.DONE.equals(state)) {
				return Start.BUSY;
			}
			int max = ReviewLoopService.maxRounds(c);
			Optional<Round> previous = rounds.latest(coordinatorId, stage);
			String shas = shasOf(set);
			if (previous.isPresent()) {
				Round p = previous.get();
				if (ReviewRoundRepository.QUEUED.equals(p.state()) || ReviewRoundRepository.REVIEWING.equals(p.state())
						|| ReviewRoundRepository.HELD.equals(p.state())) {
					return Start.BUSY;
				}
				// a round that never produced a verdict (the reviewer failed, the user stopped it) is retried freely: it neither counts
				// toward the cap nor makes "the same commits" mean "declined everything"
				boolean reviewedBefore = p.verdict() != null;
				long reviewed = rounds.list(coordinatorId).stream().filter(r -> stage.equals(r.stage()) && r.verdict() != null).count();
				if (reviewedBefore && shas.equals(p.headSha())) {
					finish(c, stage, "nothing changed since round " + p.round() + " — the outstanding findings count as declined", false, p.findings());
					return Start.FINISHED;
				}
				if (reviewed >= max) {
					finish(c, stage, "round cap reached (" + max + ")", false, p.findings());
					return Start.FINISHED;
				}
			}
			int number = previous.map(r -> r.round() + 1).orElse(1);
			Round round = rounds.insert(coordinatorId, stage, number, shas, mapper.valueToTree(set.entries()), ReviewLoopService.clip(notes, ReviewLoopService.MAX_SUMMARY));
			loop.setState(c, ReviewLoopService.SELF_QUEUED, number, max);
			journal.record(coordinatorId, "review_requested", mapper.createObjectNode().put("stage", stage).put("round", number)
					.put("sha", shas).put("services", set.changes().stream().map(SnapshotSet.Entry::service).collect(Collectors.joining(", "))));
			loop.async(() -> loop.advance(coordinatorId));
			parkGroup(c);
			log.info("group review {} round {} queued for {} ({} service(s))", stage, number, coordinatorId, set.changes().size());
			return Start.STARTED;
		}
	}

	/**
	 * Decision X11: while a group review is queued or running, the coordinator and its idle children give their session slots back at
	 * once (a parked session wakes without needing a slot) — otherwise the group's own sessions can starve their reviewer.
	 */
	private void parkGroup(SessionEntity c) {
		loop.parkWhenIdle(c.id());
		for (SessionEntity child : sessions.findByParent(c.id())) {
			loop.async(() -> sessionService.parkIfIdle(child.id()));
		}
	}

	private static String shasOf(SnapshotSet set) {
		return set.changes().stream().map(e -> e.service() + "@" + e.sha()).collect(Collectors.joining(","));
	}

	SnapshotSet setOf(Round round) {
		List<SnapshotSet.Entry> entries = new ArrayList<>();
		if (round.snapshots() != null) {
			for (JsonNode n : round.snapshots()) {
				entries.add(mapper.treeToValue(n, SnapshotSet.Entry.class));
			}
		}
		return new SnapshotSet(entries);
	}

	// ------------------------------------------------------------------ the reviewer

	/** Starts (or re-feeds) the reviewer of a queued group round. Caller holds the loop lock. */
	void startReviewer(SessionEntity c, Round round) {
		SnapshotSet set = setOf(round);
		Round previous = round.round() > 1 ? rounds.find(c.id(), round.stage(), round.round() - 1).orElse(null) : null;
		SessionEntity reviewer = loop.reusableReviewer(c);
		try {
			if (reviewer != null) {
				materializer.materialize(set, Path.of(reviewer.worktreePath())); // the changed services replaced by the new commits
				sessionService.deliverOrHold(reviewer.id(), followUpPrompt(c, round, previous, set));
			} else {
				reviewer = create(c, round, set);
			}
		} catch (IllegalStateException e) {
			if (e.getMessage() != null && e.getMessage().contains("max concurrent sessions")) {
				parkGroup(c); // the group's own idle sessions must not hold the slot its reviewer is waiting for
				return; // no free slot yet: stays queued, the tick retries
			}
			loop.failRound(c, round, "the reviewer could not be started: " + e.getMessage());
			return;
		} catch (RuntimeException e) {
			loop.failRound(c, round, "the reviewer could not be started: " + e.getMessage());
			return;
		}
		rounds.markReviewing(round.id(), reviewer.id());
		loop.setState(c, ReviewLoopService.SELF_REVIEWING, round.round(), ReviewLoopService.maxRounds(c));
		loop.forgetReviewerSettles(reviewer.id());
		loop.parkWhenIdle(c.id());
	}

	private SessionEntity create(SessionEntity c, Round round, SnapshotSet set) {
		ObjectNode overrides = loop.reviewerOverrides(c, true, firstPrompt(c, round, set));
		JsonNode self = c.reviewConfig().path("self");
		UUID templateId = self.hasNonNull("templateId") ? UUID.fromString(self.get("templateId").asText()) : null;
		SessionService.CreateOptions options = new SessionService.CreateOptions("review: " + c.name(), "snapshots", "-",
				SessionEntity.SNAPSHOT_SET_REPO, templateId, overrides, null, false)
				.withSessionType("review").withSnapshotSet(c.id(), set);
		return sessionService.create(options);
	}

	private String firstPrompt(SessionEntity c, Round round, SnapshotSet set) {
		StringBuilder sb = new StringBuilder();
		sb.append(label(round.stage())).append(" review of \"").append(c.name()).append("\": ").append(set.changes().size())
				.append(" service").append(set.changes().size() == 1 ? "" : "s").append(" changed together for one task. Round ")
				.append(round.round()).append(" of ").append(ReviewLoopService.maxRounds(c)).append(".\n\n");
		sb.append(SnapshotMaterializer.index(set)).append('\n');
		sb.append("Start with INDEX.md and the diffs in changes/, then open the exported code wherever the diff is not enough. The point of this review is what ")
				.append("a review of each service on its own cannot see: a contract one side changed and the other did not follow (names, units, ")
				.append("formats, error codes, versions, defaults), an assumption that no longer holds across the boundary, a rollout order that breaks ")
				.append("one of them. Findings about one service name it; findings about the seam between services use service `")
				.append(CROSS_SERVICE).append("`. `path` is relative to that service's folder.\n");
		sb.append("Report once with submit_review (sessionId: yours, see your system prompt): verdict, summary and findings ")
				.append("[{service, severity, path, line, body}], service being one of: ")
				.append(String.join(", ", set.findingServices())).append(".\n");
		sb.append(notesBlock(round));
		return sb.toString();
	}

	private String followUpPrompt(SessionEntity c, Round round, Round previous, SnapshotSet set) {
		StringBuilder sb = new StringBuilder("Round ").append(round.round()).append(" of ").append(ReviewLoopService.maxRounds(c))
				.append(". The changed services were exported again from their new commits (same layout; INDEX.md and changes/ are refreshed): ")
				.append(set.changes().stream().map(e -> e.service() + " at " + e.sha().substring(0, Math.min(10, e.sha().length()))).collect(Collectors.joining(", ")))
				.append(". Check what changed and whether your earlier findings were addressed, and look at the seams between the services again.");
		if (previous != null && previous.findings() != null && !previous.findings().isEmpty()) {
			sb.append("\nYour previous findings: ");
			previous.findings().forEach(f -> sb.append('[').append(f.path("id").asText()).append("] ").append(f.path("service").asText("?"))
					.append(' ').append(f.path("path").asText()).append("; "));
		}
		sb.append('\n').append(notesBlock(round)).append("\nReport with submit_review again.");
		return sb.toString();
	}

	private static String notesBlock(Round round) {
		return round.notes() == null || round.notes().isBlank() ? ""
				: "Context from the coordinator:\n" + Untrusted.wrap("coordinator-notes", "round " + round.round(), "the coordinator agent", round.notes());
	}

	/** Validates a finding's {@code service} against the round's snapshot set; null for a single-session round. */
	String checkedService(Round round, ReviewLoopService.FindingInput f) {
		if (!isGroupStage(round.stage())) {
			return null;
		}
		List<String> allowed = setOf(round).findingServices();
		String service = f.service() == null ? "" : f.service().strip();
		if (service.isEmpty() || !allowed.contains(service)) {
			throw new IllegalArgumentException("every finding of this review needs a `service`, one of: " + String.join(", ", allowed));
		}
		return service;
	}

	// ------------------------------------------------------------------ results

	/** What a submitted group round does. Caller holds the loop lock. */
	void settle(SessionEntity c, Round round) {
		if (!ReviewLoopService.SELF_REVIEWING.equals(c.reviewState())) {
			return; // stopped / closed while the reviewer worked: the result is journaled, nothing more to do
		}
		boolean approve = "approve".equals(round.verdict());
		if (approve && round.findings().isEmpty()) {
			finish(c, round.stage(), "approved in round " + round.round(), true, null);
			return;
		}
		if (c.reviewConfig().path("pauseBeforeFix").asBoolean(false)) {
			rounds.hold(round.id(), round.findings());
			loop.setState(c, ReviewLoopService.AWAITING_USER, round.round(), ReviewLoopService.maxRounds(c));
			journal.record(c.id(), "review_held", mapper.createObjectNode().put("stage", round.stage()).put("round", round.round()));
			return;
		}
		deliver(c, round, round.findings());
	}

	/** The findings reach the coordinator, grouped by service with the cross-service ones first. Caller holds the loop lock. */
	void deliver(SessionEntity c, Round round, JsonNode findings) {
		int max = ReviewLoopService.maxRounds(c);
		boolean approve = "approve".equals(round.verdict());
		boolean last = round.round() >= max;
		Map<String, List<JsonNode>> byService = new LinkedHashMap<>();
		byService.put(CROSS_SERVICE, new ArrayList<>());
		for (JsonNode f : findings) {
			byService.computeIfAbsent(f.path("service").asText(CROSS_SERVICE), k -> new ArrayList<>()).add(f);
		}
		StringBuilder body = new StringBuilder("verdict: ").append(round.verdict()).append("\nsummary: ").append(round.summary());
		byService.forEach((service, list) -> {
			if (list.isEmpty()) {
				return;
			}
			body.append("\n\n### ").append(service);
			for (JsonNode f : list) {
				body.append("\n- [").append(f.path("id").asText()).append("] ").append(f.path("severity").asText());
				if (f.hasNonNull("path") && !f.path("path").asText().isEmpty()) {
					body.append(' ').append(f.path("path").asText());
					if (f.hasNonNull("line")) {
						body.append(':').append(f.path("line").asInt());
					}
				}
				body.append(" — ").append(f.path("body").asText());
			}
		});
		String how = c.isAggregate()
				? "You coordinate the services: for each finding decide which side moves — or that none does, and say why when you next write to a child or "
						+ "the user. Tell the child that must change with message_child (it reopens a done task; it fixes, commits and reports again). A "
						+ "finding you know is wrong, you simply do not forward. "
				: "Fix the findings about your own change, forward the ones about a child's service with message_child, then call request_review again. ";
		String tail;
		if (approve) {
			tail = "The reviewer APPROVED; these remarks are optional and no further review round follows.";
		} else if (last) {
			tail = "This was the LAST review round: handle the findings as above — after the changes there is no further review, and what is left "
					+ "goes into the pull request descriptions as not re-reviewed.";
		} else if (c.isAggregate()) {
			tail = "The next review round starts by itself once every task you reopened has reported done again.";
		} else {
			tail = "";
		}
		String message = "[review] " + label(round.stage()) + " review, round " + round.round() + " of " + max + " by the reviewer:\n"
				+ Untrusted.wrap("review-findings", label(round.stage()) + " round " + round.round(), "the reviewer model", body.toString())
				+ "\n" + how + tail;
		loop.setState(c, ReviewLoopService.SELF_FIXING, round.round(), max);
		try {
			sessionService.unhide(c.id());
			sessionService.deliverOrHold(c.id(), message);
		} catch (RuntimeException e) {
			log.warn("session {}: could not deliver the {} review findings: {}", c.id(), round.stage(), e.getMessage());
		}
		if (approve) {
			finish(c, round.stage(), "approved with remarks in round " + round.round(), true, findings);
		}
	}

	/** The review is over: close the reviewer, go idle, tell whoever coordinates. Caller holds the loop lock. */
	void finish(SessionEntity c, String stage, String reason, boolean approved, JsonNode outstanding) {
		loop.closeReviewers(c.id());
		loop.setState(c, ReviewLoopService.IDLE, 0, ReviewLoopService.maxRounds(c));
		journal.record(c.id(), "review_group_finished", mapper.createObjectNode().put("stage", stage).put("approved", approved).put("reason", reason));
		GroupReviewFinished event = new GroupReviewFinished(c.id(), stage, approved, reason, outstanding);
		loop.async(() -> events.publishEvent(event)); // off this lock: the listener takes the coordinator's own
	}

	void roundFailed(SessionEntity c, Round round, String why) {
		rounds.finish(round.id(), ReviewRoundRepository.FAILED);
		journal.record(c.id(), "warning", mapper.createObjectNode().put("message", label(round.stage()) + " review round " + round.round() + " failed: " + why));
		try {
			sessionService.deliverOrHold(c.id(), "[review] The " + label(round.stage()).toLowerCase() + " review could not be completed: " + why
					+ ". Carrying on without it.");
		} catch (RuntimeException e) {
			log.warn("session {}: could not report the failed review round: {}", c.id(), e.getMessage());
		}
		finish(c, round.stage(), "failed: " + why, false, null);
	}
}
