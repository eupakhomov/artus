package de.pamir.agentic.ui.review;

import de.pamir.agentic.ui.review.BotReviewDetector.Detection;
import de.pamir.agentic.ui.review.BotReviewDetector.Status;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BotReviewDetectorTest {

	private static final Instant START = Instant.parse("2026-12-05T10:00:00Z");
	private final BotProfile profile = new BotProfile("b", List.of("Moss-Code-Review-Agent[bot]"), "on_open", "comment", "/review", "review", null, 90, 30, null);

	private static Instant t(int seconds) {
		return START.plusSeconds(seconds);
	}

	private static BotActivity.Review review(long id, String login, String state, String body, int at) {
		return new BotActivity.Review(id, login, state, body, t(at));
	}

	private static BotActivity.InlineComment inline(long id, String login, int created, int updated, String body) {
		return new BotActivity.InlineComment(id, login, "A.java", 4, body, t(created), t(updated));
	}

	private static BotActivity act(List<BotActivity.Review> r, List<BotActivity.InlineComment> i, List<BotActivity.IssueComment> c) {
		return new BotActivity(r, i, c);
	}

	@Test
	void nothingYetIsWaitingThenTimeout() {
		assertThat(BotReviewDetector.detect(profile, START, t(60), BotActivity.empty(), false).status()).isEqualTo(Status.WAITING);
		assertThat(BotReviewDetector.detect(profile, START, t(31 * 60), BotActivity.empty(), false).status()).isEqualTo(Status.TIMEOUT);
	}

	@Test
	void onlyTheProfilesLoginsAndOnlyActivityAfterTheStartCount() {
		BotActivity a = act(List.of(review(1, "someone-else", "COMMENTED", "hi", 30), review(2, "moss-code-review-agent[bot]", "COMMENTED", "old", -60)),
				List.of(inline(3, "human", 20, 20, "nit")), List.of());
		assertThat(BotReviewDetector.detect(profile, START, t(600), a, false).status()).isEqualTo(Status.WAITING);
	}

	@Test
	void theQuietPeriodWaitsForInlineCommentsAfterTheReview() {
		BotActivity a = act(List.of(review(1, "moss-code-review-agent[bot]", "COMMENTED", "", 100)), List.of(inline(2, "moss-code-review-agent[bot]", 101, 101, "null deref")), List.of());
		assertThat(BotReviewDetector.detect(profile, START, t(150), a, false).status()).isEqualTo(Status.QUIET);
		Detection d = BotReviewDetector.detect(profile, START, t(200), a, false);
		assertThat(d.status()).isEqualTo(Status.READY);
		assertThat(d.findings()).extracting(BotReviewDetector.Finding::id).containsExactly("gh-2");
		assertThat(d.findings().get(0).path()).isEqualTo("A.java");
		assertThat(d.findings().get(0).line()).isEqualTo(4);
	}

	@Test
	void anEditedCommentRestartsTheQuietPeriod() {
		BotActivity a = act(List.of(review(1, "moss-code-review-agent[bot]", "COMMENTED", "", 100)), List.of(inline(2, "moss-code-review-agent[bot]", 101, 280, "updated text")), List.of());
		assertThat(BotReviewDetector.detect(profile, START, t(300), a, false).status()).isEqualTo(Status.QUIET); // 280 + 90 > 300
		assertThat(BotReviewDetector.detect(profile, START, t(371), a, false).status()).isEqualTo(Status.READY);
	}

	@Test
	void anOlderInlineThreadEditedInThisRoundIsActivityButNotAFinding() {
		BotActivity a = act(List.of(review(1, "moss-code-review-agent[bot]", "COMMENTED", "", 100)),
				List.of(inline(2, "moss-code-review-agent[bot]", -600, 120, "resolved: addressed in abc"), inline(3, "moss-code-review-agent[bot]", 110, 110, "new bug")),
				List.of());
		assertThat(BotReviewDetector.detect(profile, START, t(200), a, false).status()).isEqualTo(Status.QUIET); // the edit restarted it
		Detection d = BotReviewDetector.detect(profile, START, t(300), a, false);
		assertThat(d.findings()).extracting(BotReviewDetector.Finding::id).containsExactly("gh-3");
	}

	@Test
	void anApprovingReviewWithoutCommentsIsCleanAndAnApprovalBodyIsNoFinding() {
		BotActivity approved = act(List.of(review(1, "moss-code-review-agent[bot]", "APPROVED", "LGTM!", 100)), List.of(), List.of());
		Detection d = BotReviewDetector.detect(profile, START, t(500), approved, false);
		assertThat(d.status()).isEqualTo(Status.CLEAN);
		assertThat(d.findings()).isEmpty();
	}

	@Test
	void aReviewBodyWithoutInlineCommentsIsAFindingUnlessApproved() {
		BotActivity a = act(List.of(review(1, "moss-code-review-agent[bot]", "COMMENTED", "Consider adding tests", 100)), List.of(), List.of());
		Detection d = BotReviewDetector.detect(profile, START, t(500), a, false);
		assertThat(d.status()).isEqualTo(Status.READY);
		assertThat(d.findings()).extracting(BotReviewDetector.Finding::id).containsExactly("review-1");
	}

	@Test
	void aNoFindingsIssueCommentMatchedByTheCleanPatternEndsTheRound() {
		BotProfile withPattern = new BotProfile("b", List.of("bot"), "on_open", "none", null, "review", null, 10, 30, "no (issues|problems) found");
		BotActivity a = act(List.of(), List.of(), List.of(new BotActivity.IssueComment(9, "bot", "Reviewed: No issues found.", t(50), t(50))));
		assertThat(BotReviewDetector.detect(withPattern, START, t(100), a, false).status()).isEqualTo(Status.CLEAN);

		// without the pattern an issue comment is not the strict done signal for doneSignal=review: while it is fresh Artus waits,
		// once the bot is quiet the text is handed to the classifier instead of being matched by wording
		BotActivity working = act(List.of(), List.of(), List.of(new BotActivity.IssueComment(9, "moss-code-review-agent[bot]", "working on it", t(50), t(50))));
		assertThat(BotReviewDetector.detect(profile, START, t(100), working, false).status()).isEqualTo(Status.QUIET);
		Detection quiet = BotReviewDetector.detect(profile, START, t(500), working, false);
		assertThat(quiet.status()).isEqualTo(Status.UNCERTAIN);
		assertThat(quiet.texts()).contains("[pull request comment]").contains("working on it");
		assertThat(quiet.timedOut()).isFalse();
		assertThat(BotReviewDetector.detect(profile, START, t(31 * 60), working, false).timedOut()).isTrue();
	}

	@Test
	void aBotThatOnlyEditsItsStickySummaryWithFindingsNotPostedInlineIsUncertainWithTheStrategysGuessAsFallback() {
		// #6563: three findings only in the summary's "not posted inline" block, no PR review, no inline comment
		BotActivity a = new BotActivity(List.of(), List.of(), List.of(new BotActivity.IssueComment(1, "moss-code-review-agent[bot]",
				"Review limit: 1 of 1 full reviews reached.\n\n## moss-review: minor issues\n\n<details open>\n<summary><b>3 findings (not posted inline)</b></summary>\n\nlow: stale assertion\n\n</details>",
				t(30), t(30))));
		Detection d = BotReviewDetector.detect(BotProfile.mossReview(), START, t(200), a, false);
		assertThat(d.status()).isEqualTo(Status.UNCERTAIN);
		assertThat(d.findings()).hasSize(1);
		assertThat(d.findings().get(0).body()).contains("stale assertion");
	}

	@Test
	void anyPhrasingOfNothingFoundIsUncertainNotWaitingForever() {
		BotActivity a = act(List.of(), List.of(), List.of(new BotActivity.IssueComment(1, "moss-code-review-agent[bot]", "moss-review: no issues found", t(30), t(30))));
		assertThat(BotReviewDetector.detect(BotProfile.mossReview(), START, t(200), a, false).status()).isEqualTo(Status.UNCERTAIN);
	}

	@Test
	void aCheckRunProfileIsDoneOnlyWhenTheNamedCheckCompleted() {
		BotProfile checks = new BotProfile("c", List.of("bot"), "on_push", "on_push", null, "check_run", "ai-review", 10, 30, null);
		BotActivity a = act(List.of(), List.of(new BotActivity.InlineComment(1, "bot", "B", 2, "x", t(50), t(50))), List.of());
		assertThat(BotReviewDetector.detect(checks, START, t(200), a, false).status()).isEqualTo(Status.WAITING);
		assertThat(BotReviewDetector.detect(checks, START, t(200), a, true).status()).isEqualTo(Status.READY);
	}

	@Test
	void anAnswerBeyondTheTimeoutStillTimesOutWhileItIsStillTrickling() {
		BotActivity a = act(List.of(review(1, "moss-code-review-agent[bot]", "COMMENTED", "", 100)), List.of(inline(2, "moss-code-review-agent[bot]", 1790, 1790, "late")), List.of());
		assertThat(BotReviewDetector.detect(profile, START, t(1830), a, false).status()).isEqualTo(Status.TIMEOUT);
	}

	// ---- the real bot: getmoss/customer-activity#6383 (spike R0, 2026-12-05)

	private static Instant at(String iso) {
		return Instant.parse(iso);
	}

	/** The shape of the bot's sticky summary comment (trimmed): open findings (already inline), summary-only findings, digest, help. */
	private static final String SUMMARY = "Review limit: 2 of 1 full reviews.\n\n## moss-review: minor issues\n\n"
			+ "<details open>\n<summary><b>1 open finding</b></summary>\n\n- Medium · link to the inline discussion\n\n</details>\n\n"
			+ "<details open>\n<summary><b>1 finding (not posted inline)</b></summary>\n\nLow · bug · `McpViewBankTransactionsIntTest.java:394` · summary_only\n\n"
			+ "The `saveExternalTransaction` insert leaves its final placeholder unbound.\n\n</details>\n\n"
			+ "<details>\n<summary><b>Digest</b></summary>\n\nPR #6383 exposes external bank transactions.\n\n</details>\n\n"
			+ "<details>\n<summary><b>Commands</b> · <code>/review</code></summary>\n\nWrite the command as the first line.\n\n</details>";

	/** Everything the Moss review bot had put on that PR, with its real ids, authors and timestamps. */
	private BotActivity pr6383() {
		String bot = "moss-code-review-agent[bot]";
		return new BotActivity(
				List.of(new BotActivity.Review(6197322639L, bot, "COMMENTED", "<!-- moss-review:run 83b7 -->\nmoss-review: 1 inline comment on `7e7cc80`. The summary is in the conversation.", at("2026-12-04T21:47:31Z")),
						new BotActivity.Review(6197540625L, bot, "COMMENTED", "<!-- moss-review:run c206 -->\nmoss-review: 1 inline comment on `b38c982`. The summary is in the conversation.", at("2026-12-04T22:08:11Z"))),
				List.of(new BotActivity.InlineComment(4806370062L, bot, "src/main/resources/db/migration/V20226_12_06__x.sql", null, "<!-- moss-review:finding 43ba -->\n\nHigh security: masking bypass", at("2026-12-04T21:47:31Z"), at("2026-12-04T21:47:32Z")),
						new BotActivity.InlineComment(4806562666L, bot, "src/test/java/McpViewBankTransactionsIntTest.java", 257, "<!-- moss-review:finding 64e0 -->\n\nMedium test_gap: reversal test uses another open item", at("2026-12-04T22:08:11Z"), at("2026-12-04T22:08:11Z"))),
				List.of(new BotActivity.IssueComment(7424935523L, "linear-code[bot]", "<!-- linear-linkback -->", at("2026-12-04T21:38:02Z"), at("2026-12-04T21:38:04Z")),
						new BotActivity.IssueComment(7424982669L, bot, SUMMARY, at("2026-12-04T21:40:03Z"), at("2026-12-04T22:08:12Z")),
						new BotActivity.IssueComment(7425332467L, bot, "This PR has had 1 full AI reviews, the limit for this repository. Comment `/review` to run one more full review.", at("2026-12-04T21:56:37Z"), at("2026-12-04T21:56:37Z")),
						new BotActivity.IssueComment(7425452134L, "eupakhomov", "/review", at("2026-12-04T22:02:32Z"), at("2026-12-04T22:02:32Z"))));
	}

	@Test
	void theRealMossBotSecondRoundYieldsItsInlineFindingAndTheOneNotPostedInlineAndNoOtherNoise() {
		BotProfile moss = BotProfile.mossReview();
		// the round the user's "/review" comment started
		Detection d = BotReviewDetector.detect(moss, at("2026-12-04T22:02:32Z"), at("2026-12-04T22:10:00Z"), pr6383(), false);

		assertThat(d.status()).isEqualTo(Status.READY);
		assertThat(d.findings()).extracting(BotReviewDetector.Finding::id).containsExactly("gh-4806562666", "summary-7424982669-1");
		assertThat(d.findings().get(0).path()).endsWith("McpViewBankTransactionsIntTest.java");
		assertThat(d.findings().get(0).line()).isEqualTo(257);
		assertThat(d.findings().get(1).body()).contains("saveExternalTransaction").doesNotContain("Digest").doesNotContain("Write the command");
	}

	@Test
	void theCatchEverythingStrategyWouldDrownTheDeveloperInSummariesAndMarkers() {
		BotProfile everything = new BotProfile("all", List.of("moss-code-review-agent[bot]"), "on_open", "comment", "/review", "review", null, 60, 30, null);
		Detection d = BotReviewDetector.detect(everything, at("2026-12-04T21:00:00Z"), at("2026-12-04T22:10:00Z"), pr6383(), false);
		assertThat(d.findings().stream().anyMatch(f -> f.body().contains("Write the command"))).isTrue(); // the whole sticky comment, help text and all
		assertThat(BotReviewDetector.detect(BotProfile.mossReview(), at("2026-12-04T21:00:00Z"), at("2026-12-04T22:10:00Z"), pr6383(), false)
				.findings()).hasSize(3); // 2 inline + the one summary-only block
	}

	@Test
	void aFindingThatOnlyLivesInTheSummaryStillMakesTheRoundReady() {
		// the bot could not link it to a line: no inline comment at all, just the "(not posted inline)" block
		BotActivity a = new BotActivity(List.of(new BotActivity.Review(1, "moss-code-review-agent[bot]", "COMMENTED", "<!-- moss-review:run x -->", at("2026-12-04T22:08:11Z"))),
				List.of(), List.of(new BotActivity.IssueComment(5, "moss-code-review-agent[bot]", SUMMARY, at("2026-12-04T21:40:03Z"), at("2026-12-04T22:08:12Z"))));
		Detection d = BotReviewDetector.detect(BotProfile.mossReview(), at("2026-12-04T22:02:32Z"), at("2026-12-04T22:10:00Z"), a, false);
		assertThat(d.status()).isEqualTo(Status.READY);
		assertThat(d.findings()).extracting(BotReviewDetector.Finding::id).containsExactly("summary-5-1");
	}

	@Test
	void summaryBlocksIgnoreMarkupInTheTitleAndNonMatchingBlocks() {
		String body = "<details><summary><b>2 findings</b> (Not Posted Inline)</summary>one\n\ntwo</details><details><summary>Digest</summary>x</details>";
		assertThat(BotReviewDetector.summaryBlocks(body, "not posted inline")).containsExactly("one\n\ntwo");
		assertThat(BotReviewDetector.summaryBlocks("no details here", "x")).isEmpty();
	}

	@Test
	void theBotsReviewWithNoInlineCommentsIsCleanForTheMossProfile() {
		BotActivity onlyReview = new BotActivity(List.of(new BotActivity.Review(1, "moss-code-review-agent[bot]", "COMMENTED",
				"<!-- moss-review:run x -->\nmoss-review: 0 inline comments.", at("2026-12-04T22:08:11Z"))), List.of(), List.of());
		assertThat(BotReviewDetector.detect(BotProfile.mossReview(), at("2026-12-04T22:02:32Z"), at("2026-12-04T22:10:00Z"), onlyReview, false).status())
				.isEqualTo(Status.CLEAN);
	}

	// ---- strategies and templates

	private static FindingsStrategy.Output out(BotActivity a) {
		return new FindingsStrategy.Output(a.reviews(), a.inline(), a.issue());
	}

	@Test
	void everyStrategyReadsTheSameRealOutputItsOwnWay() {
		FindingsStrategy.Output real = out(pr6383());
		assertThat(FindingsStrategies.get("inline").extract(real, java.util.Map.of())).extracting(BotReviewDetector.Finding::id)
				.containsExactly("gh-4806370062", "gh-4806562666");
		assertThat(FindingsStrategies.get("sections").extract(real, java.util.Map.of("titlePattern", "not posted inline")))
				.extracting(BotReviewDetector.Finding::id).containsExactly("summary-7424982669-1");
		assertThat(FindingsStrategies.get("inline+sections").extract(real, java.util.Map.of("titlePattern", "not posted inline")))
				.hasSize(3);
		// "all" with the marker-only review bodies and the notices ignored
		var all = FindingsStrategies.get("all").extract(real, java.util.Map.of("ignoreBodyPattern", "moss-review:run|Review limit|This PR has had"));
		assertThat(all).extracting(BotReviewDetector.Finding::id).doesNotContain("review-6197322639", "review-6197540625", "comment-7424982669", "comment-7425332467");
	}

	@Test
	void aProfileNamesItsStrategyAndTheParametersAreValidated() {
		BotProfile base = new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 5, null);
		assertThat(base.validated().findingsStrategy()).isEqualTo("all"); // default for an unknown bot
		assertThat(new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 5, null, "inline", null).validated().findingsParams()).isEmpty();

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 5, null,
				"nonesuch", null).validated()).hasMessageContaining("unknown findings strategy");
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 5, null,
				"inline+sections", java.util.Map.of()).validated()).hasMessageContaining("titlePattern");
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 5, null,
				"sections", java.util.Map.of("titlePattern", "([")).validated()).hasMessageContaining("regex");
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 5, null,
				"inline", java.util.Map.of("bogus", "x")).validated()).hasMessageContaining("no parameter");
	}

	@Test
	void everyTemplateIsAValidProfileAndTheFirstIsTheCheckedOne() {
		var templates = BotTemplate.all();
		assertThat(templates).isNotEmpty();
		templates.forEach(t -> assertThat(t.profile().validated().name()).isNotBlank());
		assertThat(templates.get(0).profile().findingsStrategy()).isEqualTo("inline+sections");
		assertThat(FindingsStrategies.all()).extracting(FindingsStrategy::id).containsExactly("all", "inline", "inline+sections", "sections");
	}

	@Test
	void aMossRoundWithNothingToReportPostsNoReviewJustTheSummaryAndStillEndsTheRound() {
		// seen live on #6383 round 3: no PR review, no inline comment — the sticky summary was edited to "no open findings"
		BotActivity a = new BotActivity(List.of(), List.of(), List.of(new BotActivity.IssueComment(7424982669L, "moss-code-review-agent[bot]",
				"Review limit: 3 of 1 full reviews (2 on request).\n\n## \uD83D\uDFE2 moss-review: no open findings <sub>\u00B7 would not approve automatically</sub>\n\n**0 open findings.**",
				at("2026-12-04T21:40:03Z"), at("2026-12-05T19:26:59Z"))));
		BotProfile moss = BotProfile.mossReview();
		Instant start = at("2026-12-05T19:20:19Z");

		assertThat(BotReviewDetector.detect(moss, start, at("2026-12-05T19:27:30Z"), a, false).status()).isEqualTo(Status.QUIET);
		Detection d = BotReviewDetector.detect(moss, start, at("2026-12-05T19:30:00Z"), a, false);
		assertThat(d.status()).isEqualTo(Status.CLEAN);
		assertThat(d.findings()).isEmpty();
		// the same sticky comment edited BEFORE this round started is stale news: still waiting
		assertThat(BotReviewDetector.detect(moss, at("2026-12-05T19:28:00Z"), at("2026-12-05T19:30:00Z"), a, false).status()).isEqualTo(Status.WAITING);
	}
}
