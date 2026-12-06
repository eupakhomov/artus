package de.pamir.agentic.ui.review;

import java.util.List;

/** A starting point for a bot profile in Settings → Review ("New profile from template"). Not applied automatically. */
public record BotTemplate(String id, String label, String description, BotProfile profile) {

	/**
	 * Only layouts that were checked against a real PR are offered as specific templates; for any other bot start from the
	 * generic ones and tune the findings strategy (and logins) after looking at one of its pull requests.
	 */
	public static List<BotTemplate> all() {
		return List.of(
				new BotTemplate("moss-review", "Moss code review agent",
						"Reviews on open, re-runs on a /review comment; findings are inline comments plus a \"not posted inline\" section of its sticky summary. "
								+ "Checked against getmoss/customer-activity#6383.", BotProfile.mossReview()),
				new BotTemplate("generic-inline", "Generic: inline comments",
						"A bot that reviews on open and on every push and puts each finding in an inline comment. Set the login.",
						new BotProfile("my-bot", List.of("my-bot[bot]"), "on_open", "on_push", null, "review", null, 60, 30, null,
								FindingsStrategies.INLINE, java.util.Map.of())),
				new BotTemplate("generic-all", "Generic: everything it writes",
						"Unknown layout: every comment of the bot is a finding. Noisy, but nothing is missed; switch to a narrower strategy once you have seen its output.",
						new BotProfile("my-bot", List.of("my-bot[bot]"), "on_open", "on_push", null, "review", null, 60, 30, null,
								FindingsStrategies.ALL, java.util.Map.of())));
	}
}
