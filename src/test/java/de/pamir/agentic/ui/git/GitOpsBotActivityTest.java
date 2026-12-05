package de.pamir.agentic.ui.git;

import de.pamir.agentic.ui.review.BotActivity;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** Fixtures in the shape of {@code gh api --paginate --slurp}: an array of pages. */
class GitOpsBotActivityTest {

	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void parsesSlurpedPagesOfReviewsInlineCommentsAndIssueComments() {
		BotActivity a = GitOpsService.parseActivity(
				mapper.readTree("[[{\"id\":1,\"user\":{\"login\":\"bot\"},\"state\":\"COMMENTED\",\"body\":\"summary\",\"submitted_at\":\"2026-12-05T10:01:00Z\"}],"
						+ "[{\"id\":2,\"user\":{\"login\":\"bot\"},\"state\":\"APPROVED\",\"body\":\"\",\"submitted_at\":\"2026-12-05T10:05:00Z\"}]]"),
				mapper.readTree("[[{\"id\":10,\"user\":{\"login\":\"bot\"},\"path\":\"A.java\",\"line\":null,\"original_line\":12,\"body\":\"npe\","
						+ "\"created_at\":\"2026-12-05T10:01:10Z\",\"updated_at\":\"2026-12-05T10:02:00Z\"}]]"),
				mapper.readTree("[[{\"id\":20,\"user\":{\"login\":\"human\"},\"body\":\"hi\",\"created_at\":\"2026-12-05T10:00:30Z\",\"updated_at\":\"2026-12-05T10:00:30Z\"}]]"));

		assertThat(a.reviews()).hasSize(2);
		assertThat(a.reviews().get(0).login()).isEqualTo("bot");
		assertThat(a.reviews().get(1).state()).isEqualTo("APPROVED");
		assertThat(a.inline().get(0).line()).isEqualTo(12); // an outdated comment falls back to original_line
		assertThat(a.inline().get(0).updated()).isAfter(a.inline().get(0).created());
		assertThat(a.issue().get(0).login()).isEqualTo("human");
	}

	@Test
	void aPlainArrayAndEmptyInputAreAccepted() {
		BotActivity plain = GitOpsService.parseActivity(mapper.readTree("[{\"id\":1,\"user\":{\"login\":\"b\"},\"state\":\"COMMENTED\",\"body\":\"x\",\"submitted_at\":\"2026-12-05T10:01:00Z\"}]"),
				mapper.readTree("[]"), mapper.readTree("[[]]"));
		assertThat(plain.reviews()).hasSize(1);
		assertThat(plain.inline()).isEmpty();
		assertThat(plain.issue()).isEmpty();
	}
}
