package de.pamir.agentic.ui.review;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * How one PR review bot behaves (docs/plan/phase-28 proposal 9): who counts as the bot, what makes it start a round,
 * what makes it run again, and how Artus knows a round is over. A different bot is a new profile, not new code.
 */
public record BotProfile(
		String name,
		/** Logins whose reviews/comments count as the bot's. */
		List<String> logins,
		/** {@code on_open} | {@code on_push} | {@code comment}: what starts round 1. */
		String firstRound,
		/** {@code on_push} | {@code comment} | {@code none} (one round only): what starts a later round. */
		String rerun,
		/** Posted by Artus (as the user) when a trigger is {@code comment}; a fixed string, never agent text. */
		String triggerComment,
		/** {@code review} (a PR review by a login) | {@code check_run} (a named check completes). */
		String doneSignal,
		String checkRunName,
		/** Wait this long after the first bot activity for inline comments to land. */
		Integer quietSeconds,
		Integer timeoutMinutes,
		/** Optional regex: an issue comment matching it is the bot's "no findings" answer. */
		String cleanPattern,
		/**
		 * How this bot's output is read into findings: a {@link FindingsStrategies} id (default {@code all}) and its parameters
		 * ({@code titlePattern}, {@code ignoreBodyPattern}).
		 */
		String findingsStrategy,
		Map<String, String> findingsParams
) {

	/** A profile that counts everything the bot writes as findings. */
	public BotProfile(String name, List<String> logins, String firstRound, String rerun, String triggerComment, String doneSignal,
					  String checkRunName, Integer quietSeconds, Integer timeoutMinutes, String cleanPattern) {
		this(name, logins, firstRound, rerun, triggerComment, doneSignal, checkRunName, quietSeconds, timeoutMinutes, cleanPattern, null, null);
	}

	public static final List<String> FIRST_ROUND = List.of("on_open", "on_push", "comment");
	public static final List<String> RERUN = List.of("on_push", "comment", "none");
	public static final List<String> DONE_SIGNAL = List.of("review", "check_run");
	static final int MAX_COMMENT = 200;

	/**
	 * The user's own bot (spike R0, 2026-12-05, getmoss/customer-activity#6383): reviews by itself when the PR is opened, runs
	 * again on a {@code /review} comment, and answers with a PR review whose body is only a marker line, one inline comment per
	 * finding, and one sticky summary comment it edits in place. The summary repeats the inline findings and adds the ones it
	 * could not anchor to a line in a "(not posted inline)" block — so the findings are the inline comments plus that block.
	 * It caps itself at one automatic + one on-request review per PR. A round with nothing to report posts <em>no</em> PR review
	 * (found live, #6383, 2026-12-05): it only edits the sticky summary to "moss-review: no open findings" — hence the {@code cleanPattern}.
	 */
	public static BotProfile mossReview() {
		return new BotProfile("moss-review", List.of("moss-code-review-agent[bot]"), "on_open", "comment", "/review", "review",
				null, 60, 30, "moss-review: no open findings", FindingsStrategies.INLINE_AND_SECTIONS, Map.of("titlePattern", "not posted inline"));
	}

	/** Normalizes and throws {@link IllegalArgumentException} (→ 400) on anything invalid. */
	public BotProfile validated() {
		String n = name == null ? "" : name.strip();
		if (n.isEmpty() || n.length() > 60) {
			throw new IllegalArgumentException("a bot profile needs a name (1-60 characters)");
		}
		List<String> who = logins == null ? List.of() : logins.stream().map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
		if (who.isEmpty()) {
			throw new IllegalArgumentException("bot profile '" + n + "' needs at least one login");
		}
		String first = firstRound == null || firstRound.isBlank() ? "on_open" : firstRound.strip();
		String again = rerun == null || rerun.isBlank() ? "comment" : rerun.strip();
		String done = doneSignal == null || doneSignal.isBlank() ? "review" : doneSignal.strip();
		if (!FIRST_ROUND.contains(first)) {
			throw new IllegalArgumentException("bot profile '" + n + "': firstRound must be one of " + FIRST_ROUND);
		}
		if (!RERUN.contains(again)) {
			throw new IllegalArgumentException("bot profile '" + n + "': rerun must be one of " + RERUN);
		}
		if (!DONE_SIGNAL.contains(done)) {
			throw new IllegalArgumentException("bot profile '" + n + "': doneSignal must be one of " + DONE_SIGNAL);
		}
		String comment = triggerComment == null ? "" : triggerComment.strip();
		if (("comment".equals(first) || "comment".equals(again)) && comment.isEmpty()) {
			throw new IllegalArgumentException("bot profile '" + n + "': triggerComment is required when a trigger is 'comment'");
		}
		if (comment.length() > MAX_COMMENT || comment.contains("\n")) {
			throw new IllegalArgumentException("bot profile '" + n + "': triggerComment must be one line of at most " + MAX_COMMENT + " characters");
		}
		String check = checkRunName == null ? "" : checkRunName.strip();
		if ("check_run".equals(done) && check.isEmpty()) {
			throw new IllegalArgumentException("bot profile '" + n + "': checkRunName is required for doneSignal 'check_run'");
		}
		int quiet = quietSeconds == null ? 90 : quietSeconds;
		int timeout = timeoutMinutes == null ? 30 : timeoutMinutes;
		if (quiet < 0 || quiet > 3600) {
			throw new IllegalArgumentException("bot profile '" + n + "': quietSeconds must be 0-3600");
		}
		if (timeout < 1 || timeout > 240) {
			throw new IllegalArgumentException("bot profile '" + n + "': timeoutMinutes must be 1-240");
		}
		String clean = cleanPattern == null || cleanPattern.isBlank() ? null : cleanPattern.strip();
		if (clean != null) {
			try {
				Pattern.compile(clean);
			} catch (PatternSyntaxException e) {
				throw new IllegalArgumentException("bot profile '" + n + "': cleanPattern is not a valid regex: " + e.getDescription());
			}
		}
		FindingsStrategy strategy = FindingsStrategies.get(findingsStrategy);
		Map<String, String> params = new LinkedHashMap<>();
		if (findingsParams != null) {
			findingsParams.forEach((k, v) -> {
				if (v != null && !v.isBlank()) {
					params.put(k.strip(), v.strip());
				}
			});
		}
		try {
			strategy.validate(params);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("bot profile '" + n + "': " + e.getMessage());
		}
		return new BotProfile(n, who, first, again, comment.isEmpty() ? null : comment, done,
				check.isEmpty() ? null : check, quiet, timeout, clean, strategy.id(), Map.copyOf(params));
	}
}
