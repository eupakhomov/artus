package de.pamir.agentic.ui.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The reviewer sessions of review loops (phase 28 proposal 11): what one is created with, which one a later round reuses, closing them,
 * and the counters behind chasing a silent or crashed one. Shared by the self-review ({@link ReviewLoopService}) and the cross-service
 * reviews ({@link GroupReviews}).
 */
final class Reviewers {

	private static final Logger log = LoggerFactory.getLogger(Reviewers.class);

	/**
	 * What a reviewer may run without a prompt (Claude's allowedTools syntax): reading code and history, nothing that writes.
	 * Prefix rules also accept flags, so the git forms are paired with {@link #DENIED_TOOLS}; {@code rg} ({@code --pre}
	 * runs a program) and {@code git status}/{@code blame} (fsmonitor, textconv) are left out — the Grep tool covers searching.
	 *
	 * <p>This is a convenience for an unattended session, <b>not a sandbox</b>: git still honours what the repository's own config
	 * sets up ({@code diff.external}, textconv drivers, filters). That config is the developer's — mounted read-only in Docker, and on
	 * the host written by a session that can already run anything — so a reviewer gains no reach its developer does not have. The
	 * isolation boundary is Docker; the reviewer's posture is "never bypass" (see {@link #overrides}).
	 */
	static final List<String> READ_ONLY_TOOLS = List.of("Read", "Glob", "Grep",
			"Bash(git diff:*)", "Bash(git log:*)", "Bash(git show:*)", "Bash(git ls-files:*)", "Bash(git rev-parse:*)",
			"Bash(git merge-base:*)", "Bash(git cat-file:*)",
			"Bash(ls:*)", "Bash(cat:*)", "Bash(head:*)", "Bash(tail:*)", "Bash(wc:*)", "Bash(grep:*)");
	/**
	 * Denied even though the prefix above matches (deny wins): flags that write a file or run a configured program. Checked live
	 * with the claude CLI — {@code git diff --output=x} wrote the file under the allow rule alone and was blocked with this one.
	 */
	static final List<String> DENIED_TOOLS = List.of("Bash(git * --output*)", "Bash(git * --ext-diff*)",
			"Bash(git * --textconv*)", "Bash(git * --filters*)", "Bash(git * --no-index*)", "Bash(git * -O*)");
	/** A snapshot-set reviewer has no repository: files, the precomputed diffs and nothing that runs git. */
	static final List<String> SNAPSHOT_TOOLS = List.of("Read", "Glob", "Grep",
			"Bash(ls:*)", "Bash(cat:*)", "Bash(head:*)", "Bash(tail:*)", "Bash(wc:*)", "Bash(grep:*)");
	static final String BYPASS = "bypassPermissions";

	private final SessionRepository sessions;
	private final SessionService sessionService;
	private final ProviderCatalog catalog;
	private final ObjectMapper mapper;
	private final LoopState loopState;

	/** Reviewers being closed (the close runs off the loop lock): never reused meanwhile. */
	private final Set<UUID> retiring = ConcurrentHashMap.newKeySet();
	/** reviewer id → times it went idle in a round without reporting. */
	private final Map<UUID, Integer> settles = new ConcurrentHashMap<>();
	/** reviewer id → resume attempts after a crash that was not a backend restart. */
	private final Map<UUID, Integer> resumes = new ConcurrentHashMap<>();

	Reviewers(SessionRepository sessions, SessionService sessionService, ProviderCatalog catalog, ObjectMapper mapper, LoopState loopState) {
		this.sessions = sessions;
		this.sessionService = sessionService;
		this.catalog = catalog;
		this.mapper = mapper;
		this.loopState = loopState;
	}

	/**
	 * What a reviewer of {@code subject} is created with (provider/model/effort/permission from {@code review.self}, the subject's
	 * ecosystem/Docker/env, no Slack/reflection/code intelligence, an unattended read-only toolset).
	 *
	 * @param snapshotSet true for a reviewer over exported snapshots: no repository, so no git in its allow-list at all
	 */
	ObjectNode overrides(SessionEntity subject, boolean snapshotSet, String kickoffPrompt) {
		JsonNode self = subject.reviewConfig().path("self");
		String provider = self.hasNonNull("provider") ? self.get("provider").asText() : subject.provider();
		ObjectNode overrides = mapper.createObjectNode().put("provider", provider);
		if (self.hasNonNull("model")) {
			overrides.put("model", self.get("model").asText());
		}
		if (self.hasNonNull("effort")) {
			overrides.put("effort", self.get("effort").asText());
		}
		String mode = self.hasNonNull("permissionMode") ? self.get("permissionMode").asText() : subject.permissionMode();
		// a reviewer reads text another agent or a bot wrote — the classic prompt-injection target — so it never skips approvals,
		// whatever the developer runs with: the read-only allow-list is its whole unattended toolset
		boolean usable = catalog.get(provider).permissionModes().contains(mode) && !BYPASS.equals(mode);
		overrides.put("permissionMode", usable ? mode : "default");
		if (subject.ecosystemPath() != null) {
			overrides.put("ecosystemPath", subject.ecosystemPath());
		} else {
			overrides.putNull("ecosystemPath");
		}
		if (!subject.contextDirs().isEmpty()) {
			overrides.set("contextDirs", mapper.valueToTree(subject.contextDirs()));
		}
		if (subject.envVars() != null && !subject.envVars().isNull()) {
			overrides.set("envVars", subject.envVars());
		}
		boolean docker = subject.dockerEnabled();
		String image = subject.dockerImage();
		if (subject.isAggregate() && subject.childConfig() != null) {
			// an aggregate itself runs on the host; its Docker choice lives in childConfig and is what its reviewer follows
			docker = subject.childConfig().path("dockerEnabled").asBoolean(false);
			image = subject.childConfig().hasNonNull("dockerImage") ? subject.childConfig().get("dockerImage").asText() : null;
		}
		overrides.put("dockerEnabled", docker);
		if (docker && image != null) {
			overrides.put("dockerImage", image);
		}
		if (catalog.get(provider).supports("allowedTools")) {
			// found in the first live run: a reviewer in acceptEdits asked for approval of `cat`/`git diff`, and nobody is there
			// to answer in an unattended loop. Pre-approve the read-only inspection set (anything else still prompts).
			overrides.set("allowedTools", mapper.valueToTree(snapshotSet ? SNAPSHOT_TOOLS : READ_ONLY_TOOLS));
			// an explicit list replaces the default block list, so the defaults (web, notebook) are repeated here
			List<String> denied = new ArrayList<>(SessionConfigFactory.DEFAULT_DISALLOWED_TOOLS);
			if (!snapshotSet) {
				denied.addAll(DENIED_TOOLS);
			}
			overrides.set("disallowedTools", mapper.valueToTree(denied));
		}
		overrides.put("slackEnabled", false); // the reviewer posts nothing of its own (decision 21)
		overrides.put("reflectionEnabled", false);
		overrides.put("codeIntelEnabled", false);
		overrides.put("kickoffPrompt", kickoffPrompt);
		return overrides;
	}

	/** The loop's reviewer a later round can reuse (it keeps its context), or null: closed, closing, failed or crashed ones never are. */
	SessionEntity reusable(SessionEntity subject) {
		List<SessionEntity> all = sessions.findReviewersOf(subject.id());
		for (int i = all.size() - 1; i >= 0; i--) {
			SessionEntity r = all.get(i);
			SessionState s = r.state();
			if (!retiring.contains(r.id()) && s != SessionState.CLOSED && s != SessionState.CLOSING && s != SessionState.FAILED
					&& s != SessionState.CRASHED) {
				return r;
			}
		}
		return null;
	}

	/**
	 * Closes the loop's reviewers. The close itself runs off the loop lock, so each one is marked retiring first: until it is gone, the
	 * next review (another contract review, a restarted loop) must not pick it up and have its round failed by the close.
	 */
	void closeAll(UUID subjectId) {
		for (SessionEntity reviewer : sessions.findReviewersOf(subjectId)) {
			if (reviewer.state() == SessionState.CLOSED || reviewer.state() == SessionState.CLOSING) {
				continue;
			}
			retiring.add(reviewer.id());
			loopState.async(() -> {
				try {
					sessionService.close(reviewer.id(), "discard", null);
				} catch (RuntimeException e) {
					log.warn("review loop {}: could not close reviewer {}: {}", subjectId, reviewer.id(), e.getMessage());
				}
			});
		}
	}

	/** The reviewer went idle without reporting; returns how many times in this round. */
	int settledSilently(UUID reviewerId) {
		return settles.merge(reviewerId, 1, Integer::sum);
	}

	/** The reviewer reported, or was given a new round: its silence count starts over. */
	void resetSilence(UUID reviewerId) {
		settles.remove(reviewerId);
	}

	/** One more resume after a crash that was not a backend restart; returns how many so far. */
	int resumedAfterCrash(UUID reviewerId) {
		return resumes.merge(reviewerId, 1, Integer::sum);
	}

	/** A session closed: if it was a reviewer, nothing is remembered about it any more. */
	void closed(UUID sessionId) {
		retiring.remove(sessionId);
		settles.remove(sessionId);
		resumes.remove(sessionId);
	}
}
