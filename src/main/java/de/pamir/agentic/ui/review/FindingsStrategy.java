package de.pamir.agentic.ui.review;

import java.util.List;
import java.util.Map;

/**
 * How to read one PR bot's output: which of what it wrote are findings. Bots differ — one posts a finding per inline
 * comment, another a single sticky summary, another both with the un-anchorable findings only in the summary. A profile
 * names a strategy and gives it parameters; a bot with a new layout is a new strategy (or just new parameters), not a change
 * to the detector (docs/plan/phase-28 proposal 9).
 *
 * <p>Input is already filtered to the profile's logins and to activity after the round started, and the comments that the
 * profile's {@code cleanPattern} recognises as "no findings" are already removed.
 */
public interface FindingsStrategy {

	/** What the bot wrote in this round. */
	record Output(List<BotActivity.Review> reviews, List<BotActivity.InlineComment> inline, List<BotActivity.IssueComment> issue) {
	}

	/** One parameter a strategy takes, for the Settings editor. */
	record Param(String name, String description, boolean required) {
	}

	String id();

	String label();

	String description();

	List<Param> params();

	/** Throws {@link IllegalArgumentException} (→ 400) when {@code params} is unusable for this strategy. */
	default void validate(Map<String, String> params) {
		for (Param p : params()) {
			if (p.required() && (params.get(p.name()) == null || params.get(p.name()).isBlank())) {
				throw new IllegalArgumentException("findings strategy '" + id() + "' needs the parameter '" + p.name() + "'");
			}
		}
	}

	List<BotReviewDetector.Finding> extract(Output output, Map<String, String> params);
}
