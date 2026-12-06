package de.pamir.agentic.ui.review;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Pure decision logic of phase 28 proposal 17: given what a PR carries, has the bot's round finished, and what did it say?
 * Only the profile's logins count; only activity after the round started counts; a comment <em>edited</em> after the start
 * counts as activity (bots that maintain one summary comment) and restarts the quiet period. An inline comment is a finding of
 * this round only when it was <em>written</em> in it — a bot editing an older thread (marking it resolved, say) is not new news.
 */
public final class BotReviewDetector {

	public enum Status {
		/** Nothing (or not the done signal) yet. */
		WAITING,
		/** The bot answered, but inline comments may still be arriving. */
		QUIET,
		/** The round is over and has findings. */
		READY,
		/** The round is over and the bot found nothing. */
		CLEAN,
		/** Nothing within the profile's timeout. */
		TIMEOUT
	}

	public record Finding(String id, String path, Integer line, String body) {
	}

	public record Detection(Status status, List<Finding> findings) {
	}

	private BotReviewDetector() {
	}

	/**
	 * @param checkRunDone for {@code doneSignal: check_run}: the named check completed on the round's commit
	 */
	public static Detection detect(BotProfile profile, Instant startedAt, Instant now, BotActivity activity, boolean checkRunDone) {
		List<String> logins = profile.logins().stream().map(l -> l.toLowerCase(Locale.ROOT)).toList();
		Pattern clean = profile.cleanPattern() == null ? null : Pattern.compile(profile.cleanPattern(), Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

		List<BotActivity.Review> reviews = activity.reviews().stream()
				.filter(r -> mine(logins, r.login()) && r.at() != null && r.at().isAfter(startedAt)).toList();
		List<BotActivity.InlineComment> inline = activity.inline().stream()
				.filter(c -> mine(logins, c.login()) && latest(c.created(), c.updated()).isAfter(startedAt)).toList();
		List<BotActivity.InlineComment> newInline = inline.stream().filter(c -> c.created() != null && c.created().isAfter(startedAt)).toList();
		List<BotActivity.IssueComment> issue = activity.issue().stream()
				.filter(c -> mine(logins, c.login()) && latest(c.created(), c.updated()).isAfter(startedAt)).toList();

		Instant last = null;
		for (var r : reviews) {
			last = max(last, r.at());
		}
		for (var c : inline) {
			last = max(last, latest(c.created(), c.updated()));
		}
		for (var c : issue) {
			last = max(last, latest(c.created(), c.updated()));
		}
		boolean timedOut = now.isAfter(startedAt.plus(Duration.ofMinutes(profile.timeoutMinutes())));
		List<BotActivity.IssueComment> cleanIssue = clean == null ? List.of()
				: issue.stream().filter(c -> clean.matcher(c.body() == null ? "" : c.body()).find()).toList();
		boolean done = "check_run".equals(profile.doneSignal()) ? checkRunDone : (!reviews.isEmpty() || !cleanIssue.isEmpty());
		if (last == null || !done) {
			return new Detection(timedOut ? Status.TIMEOUT : Status.WAITING, List.of());
		}
		if (now.isBefore(last.plusSeconds(profile.quietSeconds()))) {
			return new Detection(timedOut ? Status.TIMEOUT : Status.QUIET, List.of());
		}
		List<BotActivity.IssueComment> findingComments = issue.stream().filter(c -> !cleanIssue.contains(c)).toList();
		List<Finding> findings = FindingsStrategies.get(profile.findingsStrategy())
				.extract(new FindingsStrategy.Output(reviews, newInline, findingComments), profile.findingsParams());
		return new Detection(findings.isEmpty() ? Status.CLEAN : Status.READY, List.copyOf(findings));
	}

	private static final Pattern DETAILS = Pattern.compile("<details[^>]*>\\s*<summary[^>]*>(.*?)</summary>(.*?)</details>", Pattern.DOTALL);

	/** Bodies of the {@code <details>} blocks whose summary text matches {@code titlePattern}; markup in the title is ignored. */
	static List<String> summaryBlocks(String body, String titlePattern) {
		Pattern wanted = Pattern.compile(titlePattern, Pattern.CASE_INSENSITIVE);
		List<String> out = new ArrayList<>();
		var m = DETAILS.matcher(body);
		while (m.find()) {
			String title = m.group(1).replaceAll("<[^>]+>", "");
			String text = m.group(2).strip();
			if (wanted.matcher(title).find() && !text.isEmpty()) {
				out.add(text);
			}
		}
		return out;
	}

	private static boolean mine(List<String> logins, String login) {
		return login != null && logins.contains(login.toLowerCase(Locale.ROOT));
	}

	private static Instant latest(Instant created, Instant updated) {
		return updated != null && (created == null || updated.isAfter(created)) ? updated : (created == null ? Instant.EPOCH : created);
	}

	private static Instant max(Instant a, Instant b) {
		return a == null || (b != null && b.isAfter(a)) ? b : a;
	}
}
