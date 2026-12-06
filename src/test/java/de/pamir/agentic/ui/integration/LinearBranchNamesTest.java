package de.pamir.agentic.ui.integration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LinearBranchNamesTest {

	private static final String URL = "https://linear.app/acme/issue/TKT-530/bank-feed-sync-stores-transactions-under-an-account-id-that-has-no";

	@Test
	void buildsBranchFromTemplate() {
		// sanitizeBranch caps at 60 chars, so a long slug is cut
		assertThat(LinearBranchNames.fromUrl(URL, "mustermann/{{ticket}}-{{description}}").orElseThrow())
				.startsWith("mustermann/TKT-530-bank-feed-sync-stores").hasSizeLessThanOrEqualTo(60);
	}

	@Test
	void shortSlugIsNotTruncated() {
		assertThat(LinearBranchNames.fromUrl("https://linear.app/x/issue/tkt-9/fix-it?foo=1", "me/{{ ticket }}-{{description}}"))
				.contains("me/TKT-9-fix-it");
	}

	@Test
	void emptyWithoutTemplateOrLinearIssueUrl() {
		assertThat(LinearBranchNames.fromUrl(URL, "")).isEmpty();
		assertThat(LinearBranchNames.fromUrl("TKT-530", "x/{{ticket}}")).isEmpty();
		assertThat(LinearBranchNames.fromUrl("https://example.com/issue/TKT-1/a", "x/{{ticket}}")).isEmpty();
	}

	@Test
	void missingSlugLeavesJustTheTicket() {
		assertThat(LinearBranchNames.fromUrl("https://linear.app/x/issue/TKT-1", "u/{{ticket}}-{{description}}")).contains("u/TKT-1");
	}
}
