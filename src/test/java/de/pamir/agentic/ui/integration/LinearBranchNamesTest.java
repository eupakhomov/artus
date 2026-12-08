package de.pamir.agentic.ui.integration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LinearBranchNamesTest {

	private static final String URL = "https://linear.app/acme/issue/TKT-530/bank-feed-sync-stores-transactions-under-an-account-id-that-has-no";

	@Test
	void buildsBranchFromTemplate() {
		assertThat(LinearBranchNames.fromUrl(URL, "mustermann/{{ticket}}-{{description}}").orElseThrow())
				.startsWith("mustermann/TKT-530-bank-feed-sync-stores").hasSizeLessThanOrEqualTo(LinearBranchNames.MAX_LENGTH);
	}

	@Test
	void longSlugIsCutAtAWordBoundaryAndKeepsThePrefix() {
		String url = "https://linear.app/getmoss/issue/ERP-475/public-mcp-fix-field-is-not-unique-in-record-error-on-queries-with";
		assertThat(LinearBranchNames.fromUrl(url, "eupakhomov/{{ticket}}-{{description}}"))
				.contains("eupakhomov/ERP-475-public-mcp-fix-field-is-not-unique-in-record-error-on") // 72 chars; "-queries" would make 80
				.hasValueSatisfying(b -> assertThat(b).hasSizeLessThanOrEqualTo(75));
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
