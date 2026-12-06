package de.pamir.agentic.ui.slack;

import tools.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * One line describing a tool call for a Slack permission prompt. Deliberately a whitelist-ish
 * summary, not a dump of the tool input: a Bash command is shown (that is what the person is
 * approving), a file edit shows the <em>path</em> only — never the content being written — and
 * anything else shows the tool name with a few short scalar arguments. {@code envVars} never
 * appear. The result is masked with {@link SlackRedactor} unless {@code verbose}.
 */
final class SlackToolSummary {

	static final int MAX_CHARS = 500;
	/** An aggregate plan lists every task: it is what is being approved, so it gets more room than an ordinary call. */
	static final int PLAN_MAX_CHARS = 1800;
	private static final int MAX_VALUE_CHARS = 120;
	private static final int MAX_FIELDS = 4;

	/** Argument names whose values are content or secrets-in-waiting, not worth (or safe) posting. */
	private static final Set<String> CONTENT_KEYS = Set.of(
			"content", "new_string", "old_string", "text", "body", "data", "contents", "file_text", "new_source",
			"edits", "plan", "env", "envvars", "env_vars", "environment", "headers");

	private static final Set<String> PATH_TOOLS = Set.of(
			"Edit", "Write", "MultiEdit", "NotebookEdit", "Read", "Glob", "Grep", "LS");

	private SlackToolSummary() {
	}

	static String summarize(String toolName, JsonNode input, boolean verbose) {
		String raw = describe(toolName, input);
		String shown = verbose ? raw : SlackRedactor.mask(raw);
		return truncate(shown, isAggregatePlan(toolName) ? PLAN_MAX_CHARS : MAX_CHARS);
	}

	/** Phase 27 track B: {@code plan_children} (bare or MCP-prefixed) — approving it starts several sessions. */
	static boolean isAggregatePlan(String toolName) {
		return toolName != null && (toolName.equals("plan_children") || toolName.endsWith("__plan_children"));
	}

	/**
	 * One line per task — key, service, branch, what it waits for, the model and the start of its prompt — because the
	 * default summary (scalar arguments only) would show just a session id next to an Allow button.
	 */
	private static String describePlan(JsonNode input) {
		StringBuilder sb = new StringBuilder();
		JsonNode tasks = input.path("tasks");
		if (!tasks.isArray() || tasks.isEmpty()) {
			return "";
		}
		// S4: what leaves the plan is part of what is approved — first, so the length cap can never cut it off
		java.util.LinkedHashSet<String> leaving = new java.util.LinkedHashSet<>();
		input.path("drop").forEach(d -> leaving.add(d.asText()));
		tasks.forEach(t -> {
			if (t.hasNonNull("supersedes") && !t.path("supersedes").asText().isBlank()) {
				leaving.add(t.path("supersedes").asText());
			}
		});
		if (!leaving.isEmpty()) {
			sb.append("Leaves the plan: ").append(String.join(", ", leaving)).append('\n');
		}
		sb.append(tasks.size()).append(tasks.size() == 1 ? " child session:" : " child sessions:");
		for (JsonNode t : tasks) {
			String service = t.path("servicePath").asText("");
			service = service.substring(service.lastIndexOf('/') + 1);
			sb.append("\n\u2022 ").append(t.path("key").asText("?")).append(" \u2014 ").append(service).append(" @ ")
					.append(t.path("branch").asText("?"));
			if (t.path("dependsOn").isArray() && !t.path("dependsOn").isEmpty()) {
				StringBuilder deps = new StringBuilder();
				t.path("dependsOn").forEach(d -> deps.append(deps.isEmpty() ? "" : ", ").append(d.asText()));
				sb.append(", after ").append(deps);
			} else {
				sb.append(", starts now");
			}
			if (t.hasNonNull("model") && !t.path("model").asText().isBlank()) {
				sb.append(" [").append(t.path("model").asText()).append(']');
			}
			if (t.path("publishes").asBoolean(false)) {
				sb.append(" (publishes: waits for your merge and the version)");
			}
			if (t.hasNonNull("supersedes") && !t.path("supersedes").asText().isBlank()) {
				sb.append(" (replaces ").append(t.path("supersedes").asText()).append(')');
			}
			sb.append("\n   ").append(truncate(t.path("prompt").asText("").replaceAll("\\s+", " ").strip(), 90));
		}
		return sb.toString();
	}

	private static String describe(String toolName, JsonNode input) {
		if (input == null || !input.isObject()) {
			return "";
		}
		if ("Bash".equals(toolName)) {
			return input.path("command").asText("");
		}
		if (isAggregatePlan(toolName)) {
			String plan = describePlan(input);
			if (!plan.isEmpty()) {
				return plan;
			}
		}
		if (PATH_TOOLS.contains(toolName)) {
			for (String key : new String[] {"file_path", "notebook_path", "path", "pattern"}) {
				if (input.hasNonNull(key)) {
					return input.get(key).asText();
				}
			}
			return "";
		}
		if ("WebFetch".equals(toolName) && input.hasNonNull("url")) {
			return input.get("url").asText();
		}
		StringBuilder sb = new StringBuilder();
		int shown = 0;
		Iterator<Map.Entry<String, JsonNode>> fields = input.properties().iterator();
		while (fields.hasNext() && shown < MAX_FIELDS) {
			Map.Entry<String, JsonNode> field = fields.next();
			JsonNode value = field.getValue();
			if (!value.isValueNode() || CONTENT_KEYS.contains(field.getKey().toLowerCase())) {
				continue;
			}
			if (shown > 0) {
				sb.append(", ");
			}
			sb.append(field.getKey()).append('=').append(truncate(value.asText(), MAX_VALUE_CHARS));
			shown++;
		}
		return sb.toString();
	}

	static String truncate(String s, int max) {
		if (s == null) {
			return "";
		}
		return s.length() > max ? s.substring(0, max) + "…" : s;
	}
}
