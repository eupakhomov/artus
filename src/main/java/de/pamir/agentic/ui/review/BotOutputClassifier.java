package de.pamir.agentic.ui.review;

import java.util.List;

/**
 * Reads what a PR bot wrote when its output does not match the profile's strict signals (a PR review, the clean pattern). Bots that
 * are language models phrase things differently from run to run — "no open findings", "no issues found", a status line, a notice that
 * a review limit is reached — so the meaning is read by a model instead of matched by wording. Structural facts (who wrote it, when)
 * stay deterministic in {@link BotReviewDetector}.
 */
public interface BotOutputClassifier {

	enum State {
		/** The bot reviewed this commit and is done; no findings = it found nothing. */
		FINISHED,
		/** The bot is working, or only acknowledged the request. */
		IN_PROGRESS,
		/** The bot did not review this commit because a review limit was reached (it may say how to ask for one more). */
		LIMIT_REACHED,
		/** The bot declined to start another review because this commit already has one (finished or still running); asking again changes nothing — wait for its result. */
		ALREADY_REVIEWED
	}

	record Verdict(State state, List<BotReviewDetector.Finding> findings) {
	}

	/**
	 * @param output everything the bot wrote after the round started (already rendered, size-capped)
	 * @throws RuntimeException when the output could not be classified; the caller falls back to the profile's strategy
	 */
	Verdict classify(String botName, String headSha, String output);
}
