package de.pamir.agentic.ui.slack;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class SlackToolSummaryTest {

	private final ObjectMapper mapper = new ObjectMapper();

	private JsonNode plan(String tasksJson) {
		return mapper.readTree("{\"sessionId\":\"abc\",\"tasks\":" + tasksJson + "}");
	}

	private JsonNode plan(String tasksJson, String dropJson) {
		return mapper.readTree("{\"sessionId\":\"abc\",\"tasks\":" + tasksJson + ",\"drop\":" + dropJson + "}");
	}

	@Test
	void anAggregatePlanShowsEveryTaskNotJustASessionId() {
		String text = SlackToolSummary.summarize("mcp__memory__plan_children", plan("["
				+ "{\"key\":\"lib\",\"servicePath\":\"/eco/orders-lib\",\"branch\":\"feat/currency\",\"prompt\":\"Add a currency field\"},"
				+ "{\"key\":\"app\",\"servicePath\":\"/eco/shop\",\"branch\":\"feat/use\",\"prompt\":\"Use it\",\"dependsOn\":[\"lib\"],\"model\":\"opus\"}]"), false);

		assertThat(text).contains("2 child sessions:", "lib \u2014 orders-lib @ feat/currency, starts now", "Add a currency field",
				"app \u2014 shop @ feat/use, after lib [opus]", "Use it");
		assertThat(text).doesNotContain("sessionId=");
	}

	@Test
	void aPublishingTaskIsMarkedInThePlanApproval() {
		String text = SlackToolSummary.summarize("plan_children", plan("[{\"key\":\"lib\",\"servicePath\":\"/eco/lib\",\"branch\":\"b\",\"prompt\":\"p\",\"publishes\":true}]"), false);
		assertThat(text).contains("publishes: waits for your merge and the version");
	}

	@Test
	void whatAnAmendmentTakesOutOfThePlanLeadsTheMessageSoTheCapCannotHideIt() {
		StringBuilder many = new StringBuilder("[{\"key\":\"lib2\",\"servicePath\":\"/eco/lib\",\"branch\":\"b2\",\"prompt\":\"retry\",\"supersedes\":\"lib\"}");
		for (int i = 0; i < 12; i++) {
			many.append(",{\"key\":\"t").append(i).append("\",\"servicePath\":\"/eco/s").append(i).append("\",\"branch\":\"b\",\"prompt\":\"")
					.append("x".repeat(200)).append("\"}");
		}
		String text = SlackToolSummary.summarize("plan_children", plan(many + "]", "[\"web\"]"), false);
		assertThat(text).startsWith("Leaves the plan: web, lib");
		assertThat(text).contains("lib2 \u2014 lib @ b2, starts now (replaces lib)");
	}

	@Test
	void aPlansPromptsAreMaskedAndLongPlansAreCappedAtThePlanLimit() {
		String secretPrompt = "use token ghp_abcdefghijklmnopqrstuvwxyz0123456789ABCD for the registry";
		String masked = SlackToolSummary.summarize("plan_children", plan("[{\"key\":\"a\",\"servicePath\":\"/e/a\",\"branch\":\"b\",\"prompt\":\""
				+ secretPrompt + "\"}]"), false);
		assertThat(masked).doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz0123456789ABCD");

		StringBuilder many = new StringBuilder("[");
		for (int i = 0; i < 12; i++) {
			many.append(i > 0 ? "," : "").append("{\"key\":\"task").append(i).append("\",\"servicePath\":\"/eco/service").append(i)
					.append("\",\"branch\":\"feature/long-branch-name-").append(i).append("\",\"prompt\":\"").append("x".repeat(200)).append("\"}");
		}
		String capped = SlackToolSummary.summarize("plan_children", plan(many + "]"), false);
		assertThat(capped.length()).isLessThanOrEqualTo(SlackToolSummary.PLAN_MAX_CHARS + 1);   // +1: the ellipsis
	}

	@Test
	void otherToolsKeepTheirUsualShortSummary() {
		assertThat(SlackToolSummary.summarize("Bash", mapper.readTree("{\"command\":\"ls -la\"}"), false)).isEqualTo("ls -la");
		assertThat(SlackToolSummary.isAggregatePlan("mcp__memory__spawn_child_session")).isFalse();
		assertThat(SlackToolSummary.isAggregatePlan("my_plan_children")).isFalse();
	}
}
