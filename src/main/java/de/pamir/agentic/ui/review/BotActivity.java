package de.pamir.agentic.ui.review;

import java.time.Instant;
import java.util.List;

/** What a PR carries from reviewers/bots: PR reviews, inline review comments and plain PR (issue) comments. */
public record BotActivity(List<Review> reviews, List<InlineComment> inline, List<IssueComment> issue) {

	public record Review(long id, String login, String state, String body, Instant at) {
	}

	public record InlineComment(long id, String login, String path, Integer line, String body, Instant created, Instant updated) {
	}

	public record IssueComment(long id, String login, String body, Instant created, Instant updated) {
	}

	public static BotActivity empty() {
		return new BotActivity(List.of(), List.of(), List.of());
	}
}
