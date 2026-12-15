package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Track R step R3 (docs/plan/phase-28 proposal 19a): after the self-review stage Artus pushes the session's branch and
 * opens the pull request as the user — the stored {@code review} config is the approval. Guard rails: only the session's
 * own branch, never forced; title and body are built here (the existing {@link GitAssistService} draft + the review
 * section); every piece of agent- or reviewer-written text is {@code @mention}-defanged and capped; nothing is merged.
 */
@Service
public class ReviewPrService {

	private static final Logger log = LoggerFactory.getLogger(ReviewPrService.class);
	static final int MAX_FINDING_TEXT = 500;
	static final int MAX_SECTION = 6000;

	/** {@code opened} = a PR was created now; false = it existed and only new commits (if any) were pushed. */
	public record Outcome(String url, boolean opened) {
	}

	private final SessionRepository sessions;
	private final GitOpsService gitOps;
	private final GitAssistService assist;
	private final ReviewRoundRepository rounds;

	private ObjectProvider<ParentReviewService> parents;

	@Autowired
	void setParents(ObjectProvider<ParentReviewService> parents) {
		this.parents = parents;
	}

	public ReviewPrService(SessionRepository sessions, GitOpsService gitOps, GitAssistService assist, ReviewRoundRepository rounds) {
		this.sessions = sessions;
		this.gitOps = gitOps;
		this.assist = assist;
		this.rounds = rounds;
	}

	public Outcome openOrPush(SessionEntity dev) {
		Path worktree = Path.of(dev.worktreePath());
		if (dev.prUrl() != null && !dev.prUrl().isBlank()) {
			String head = gitOps.headSha(worktree);
			if (!Objects.equals(head, dev.prHeadSha())) {
				gitOps.push(worktree, dev.branch());
				sessions.attachPr(dev.id(), dev.prUrl(), head); // new head: the CI status goes back to PENDING
			}
			return new Outcome(dev.prUrl(), false);
		}
		// a PR for this branch may exist already (opened earlier by the agent, the Git panel or by hand): adopt it, push what is new
		Optional<GitOpsService.PrInfo> existing = Optional.empty();
		try {
			existing = gitOps.resolvePr(worktree, dev.branch());
		} catch (RuntimeException e) {
			log.debug("session {}: could not look up an existing PR: {}", dev.id(), e.getMessage());
		}
		if (existing.isPresent()) {
			gitOps.push(worktree, dev.branch());
			sessions.attachPr(dev.id(), existing.get().url(), gitOps.headSha(worktree));
			return new Outcome(existing.get().url(), false);
		}
		if (gitOps.status(worktree, dev.baseBranch()).aheadOfBase() <= 0) {
			throw new IllegalStateException("there are no commits on the branch beyond " + dev.baseBranch() + " — nothing to open a pull request for");
		}
		String title;
		String body;
		try {
			GitAssistService.PrSuggestion draft = assist.suggestPr(dev.id(), SystemTurnLane.BACKGROUND);
			title = draft.title();
			body = draft.body();
		} catch (RuntimeException e) {
			log.warn("session {}: PR draft failed, using the commit list: {}", dev.id(), e.getMessage());
			List<GitOpsService.LogEntry> commits = gitOps.logVsBase(worktree, dev.baseBranch(), 20);
			title = commits.isEmpty() ? dev.branch() : commits.get(0).subject();
			StringBuilder fallback = new StringBuilder("Commits:\n");
			commits.forEach(c -> fallback.append("- ").append(c.subject()).append('\n'));
			body = fallback.toString();
		}
		ParentReviewService parentReview = parents == null ? null : parents.getIfAvailable();
		String checklist = de.pamir.agentic.ui.auto.Dod.prChecklist(dev.dod());
		String full = AggregatePrService.defang(body) + (checklist.isEmpty() ? "" : "\n\n" + AggregatePrService.defang(checklist)) + reviewSection(rounds.list(dev.id())) + (parentReview == null ? "" : parentReview.relatedSection(dev));
		String url = gitOps.createPullRequest(worktree, dev.branch(), AggregatePrService.defang(title).replace('\n', ' '), full);
		sessions.attachPr(dev.id(), url, gitOps.headSha(worktree)); // the CI poller tracks it from here on
		return new Outcome(url, true);
	}

	/**
	 * What the PR description says about the self-review (decision 12a). A last review that asked for changes is titled
	 * "Last review — not re-reviewed": nobody looked at the fixes, so it lists that round's findings with the developer's
	 * own answer — never a claim that they are resolved.
	 */
	static String reviewSection(List<Round> all) {
		// only the current loop: an earlier, archived loop's rounds were about older commits
		List<Round> reviewed = all.stream().filter(r -> r.verdict() != null && !ReviewRoundRepository.archived(r.stage())).toList();
		if (reviewed.isEmpty()) {
			return "";
		}
		Round last = reviewed.get(reviewed.size() - 1);
		StringBuilder sb = new StringBuilder("\n\n---\n### Self-review\n");
		sb.append(reviewed.size()).append(reviewed.size() == 1 ? " round" : " rounds").append(" by a reviewer session on the committed work; final verdict: **")
				.append("approve".equals(last.verdict()) ? "approved" : "changes requested").append("**.\n");
		boolean unreviewed = "changes_requested".equals(last.verdict());
		boolean hasFindings = last.findings() != null && !last.findings().isEmpty();
		if (unreviewed || hasFindings) {
			sb.append(unreviewed ? "\n#### Last review — not re-reviewed\nThe fixes for these findings were not looked at again.\n"
					: "\n#### Remaining remarks (optional)\n");
			if (last.summary() != null && !last.summary().isBlank()) {
				sb.append("\nReviewer summary: ").append(clip(last.summary())).append('\n');
			}
			if (hasFindings) {
				sb.append('\n');
				for (JsonNode f : last.findings()) {
					sb.append("- **").append(f.path("id").asText()).append("** (").append(f.path("severity").asText()).append(") `")
							.append(f.path("path").asText()).append(f.hasNonNull("line") ? ":" + f.path("line").asInt() : "").append("` — ")
							.append(clip(f.path("body").asText())).append('\n');
				}
			}
			sb.append("\nDeveloper's answer: ").append(last.answer() == null || last.answer().isBlank()
					? "_none recorded_" : clip(last.answer())).append('\n');
		}
		String out = sb.toString();
		return out.length() <= MAX_SECTION ? out : out.substring(0, MAX_SECTION) + "…\n";
	}

	private static String clip(String text) {
		String oneLine = text.strip().replace("\r", "");
		return AggregatePrService.defang(oneLine.length() <= MAX_FINDING_TEXT ? oneLine : oneLine.substring(0, MAX_FINDING_TEXT) + "…");
	}
}
