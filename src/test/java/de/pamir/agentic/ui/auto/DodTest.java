package de.pamir.agentic.ui.auto;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class DodTest {

	private final ObjectMapper mapper = new JsonMapper();

	@Test
	void theSameItemsReadRightForTheDeveloperTheReviewerAndThePullRequest() {
		var dod = mapper.readTree("[{\"item\":\"count is posted\",\"check\":\"a comment\"},{\"item\":\"no code changed\",\"check\":\"\"}]");

		assertThat(Dod.kickoffBlock(dod)).startsWith("## Definition of done").contains("- [ ] count is posted — check: a comment")
				.contains("- [ ] no code changed\n").contains("save_comment");
		assertThat(Dod.reviewBlock(dod)).contains("`major` finding").contains("- [ ] count is posted — check: a comment");
		assertThat(Dod.prChecklist(dod)).startsWith("### Definition of done").contains("- [ ] no code changed");
	}

	@Test
	void nothingIsRenderedWithoutADod() {
		for (var none : new tools.jackson.databind.JsonNode[] {null, mapper.nullNode(), mapper.createArrayNode(), mapper.createObjectNode()}) {
			assertThat(Dod.kickoffBlock(none)).isEmpty();
			assertThat(Dod.reviewBlock(none)).isEmpty();
			assertThat(Dod.prChecklist(none)).isEmpty();
			assertThat(Dod.present(none)).isFalse();
		}
	}
}
