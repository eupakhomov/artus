package de.pamir.agentic.ui.review;

import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;

import java.util.ArrayList;
import java.util.List;

/**
 * What a loop in {@code bot_waiting} is actually waiting on, in a few words — "bot done (found nothing) · CI running". The state
 * alone ("waiting for bot/CI") hides that one half is finished, which reads like a stuck loop when the agent says it is done.
 */
public final class ReviewWait {

	private ReviewWait() {
	}

	/**
	 * @param botRounds    the stage-B (bot) rounds, oldest first
	 * @param botEnabled   whether the loop has a PR bot at all
	 * @param ciTracked    whether CI is part of the loop ({@code review.ci.fix} and the PR-check poller on)
	 * @param prCheckStatus the PR's last known CI status ({@code PENDING}, {@code SUCCESS}, {@code FAILURE}, …) or null
	 */
	public static String describe(List<Round> botRounds, boolean botEnabled, boolean ciTracked, String prCheckStatus) {
		List<String> parts = new ArrayList<>();
		if (botEnabled) {
			Round waiting = botRounds.stream().filter(r -> ReviewRoundRepository.WAITING.equals(r.state())).findFirst().orElse(null);
			if (waiting != null) {
				parts.add("bot: waiting for round " + waiting.round());
			} else if (botRounds.isEmpty()) {
				parts.add("bot: not started");
			} else {
				Round last = botRounds.getLast();
				boolean clean = last.findings() == null || last.findings().isEmpty();
				parts.add("bot: done" + (clean ? " (found nothing)" : ""));
			}
		}
		if (ciTracked) {
			String s = prCheckStatus == null ? "" : prCheckStatus;
			parts.add(switch (s) {
				case "SUCCESS" -> "CI: passed";
				case "FAILURE" -> "CI: failing";
				default -> "CI: running";
			});
		}
		return parts.isEmpty() ? null : String.join(" · ", parts);
	}
}
