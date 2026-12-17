package de.pamir.agentic.ui.review;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

/**
 * The session's {@code review} config block (docs/plan/phase-28 proposal 8): structural parsing and normalisation only.
 * Anything that needs a catalog (provider, model, bot profile, template) is checked by {@code SessionConfigFactory},
 * which has them. Absent / all-off normalises to {@code null}: the loop is off.
 */
public final class ReviewConfig {

	public static final String OPEN_PR_AUTO = "auto";
	public static final String OPEN_PR_MANUAL = "manual";
	public static final int DEFAULT_SELF_ROUNDS = 2;
	public static final int DEFAULT_BOT_ROUNDS = 2;
	public static final int DEFAULT_CI_ROUNDS = 3;
	static final int MAX_ROUNDS = 10;
	/**
	 * CI checks the agent cannot fix by changing code (vulnerability / compliance gates): when only these fail, the agent is told to
	 * report them and stop instead of being sent into a fix round. Case-insensitive substrings of the check name; override with
	 * {@code review.ci.reportOnly} (an empty list switches the rule off).
	 */
	public static final List<String> DEFAULT_REPORT_ONLY_CHECKS = List.of("cve", "vulnerab", "wiz", "trivy", "snyk");

	private static final Set<String> KEYS = Set.of("self", "openPr", "bot", "ci", "pauseBeforeFix");
	private static final Set<String> SELF_KEYS = Set.of("enabled", "provider", "model", "effort", "permissionMode", "templateId", "maxRounds");
	private static final Set<String> BOT_KEYS = Set.of("enabled", "profile", "maxRounds");
	private static final Set<String> CI_KEYS = Set.of("fix", "maxRounds", "reportOnly");
	private static final Set<String> PERMISSION_MODES = Set.of("default", "acceptEdits", "plan", "bypassPermissions");
	private static final Set<String> EFFORTS = Set.of("low", "medium", "high", "xhigh", "max");

	private ReviewConfig() {
	}

	/**
	 * Returns the normalised block (defaults filled in for every sub-block that is present), or {@code null} when the
	 * block is absent or nothing in it is enabled. Unknown keys, wrong types and out-of-range numbers are a 400.
	 */
	public static ObjectNode normalize(JsonNode raw, ObjectMapper mapper) {
		if (raw == null || raw.isNull() || raw.isMissingNode()) {
			return null;
		}
		if (!(raw instanceof ObjectNode in)) {
			throw new IllegalArgumentException("review must be a JSON object");
		}
		rejectUnknown(in, KEYS, "review");
		ObjectNode out = mapper.createObjectNode();
		boolean any = false;

		ObjectNode selfOut = out.putObject("self");
		JsonNode self = in.get("self");
		if (self != null && !self.isNull()) {
			ObjectNode s = obj(self, "review.self");
			rejectUnknown(s, SELF_KEYS, "review.self");
			selfOut.put("enabled", bool(s, "enabled", false, "review.self"));
			putText(selfOut, s, "provider", "review.self");
			putText(selfOut, s, "model", "review.self");
			putText(selfOut, s, "effort", "review.self");
			putText(selfOut, s, "permissionMode", "review.self");
			putText(selfOut, s, "templateId", "review.self");
			selfOut.put("maxRounds", rounds(s, DEFAULT_SELF_ROUNDS, "review.self"));
			String effort = text(selfOut, "effort");
			if (effort != null && !EFFORTS.contains(effort)) {
				throw new IllegalArgumentException("review.self.effort must be one of " + EFFORTS);
			}
			String mode = text(selfOut, "permissionMode");
			if (mode != null && !PERMISSION_MODES.contains(mode)) {
				throw new IllegalArgumentException("review.self.permissionMode must be one of " + PERMISSION_MODES);
			}
		} else {
			selfOut.put("enabled", false).put("maxRounds", DEFAULT_SELF_ROUNDS);
		}
		any |= selfOut.path("enabled").asBoolean();

		String openPr = OPEN_PR_AUTO;
		if (in.hasNonNull("openPr")) {
			openPr = in.get("openPr").asText();
			if (!OPEN_PR_AUTO.equals(openPr) && !OPEN_PR_MANUAL.equals(openPr)) {
				throw new IllegalArgumentException("review.openPr must be 'auto' or 'manual'");
			}
		}
		out.put("openPr", openPr);

		ObjectNode botOut = out.putObject("bot");
		JsonNode bot = in.get("bot");
		if (bot != null && !bot.isNull()) {
			ObjectNode b = obj(bot, "review.bot");
			rejectUnknown(b, BOT_KEYS, "review.bot");
			botOut.put("enabled", bool(b, "enabled", false, "review.bot"));
			putText(botOut, b, "profile", "review.bot");
			botOut.put("maxRounds", rounds(b, DEFAULT_BOT_ROUNDS, "review.bot"));
			if (botOut.path("enabled").asBoolean() && text(botOut, "profile") == null) {
				throw new IllegalArgumentException("review.bot.profile is required when the bot is enabled");
			}
		} else {
			botOut.put("enabled", false).put("maxRounds", DEFAULT_BOT_ROUNDS);
		}
		any |= botOut.path("enabled").asBoolean();

		ObjectNode ciOut = out.putObject("ci");
		JsonNode ci = in.get("ci");
		if (ci != null && !ci.isNull()) {
			ObjectNode c = obj(ci, "review.ci");
			rejectUnknown(c, CI_KEYS, "review.ci");
			ciOut.put("fix", bool(c, "fix", false, "review.ci"));
			ciOut.put("maxRounds", rounds(c, DEFAULT_CI_ROUNDS, "review.ci"));
			JsonNode reportOnly = c.get("reportOnly");
			if (reportOnly != null && !reportOnly.isNull()) {
				if (!reportOnly.isArray() || reportOnly.size() > 20) {
					throw new IllegalArgumentException("review.ci.reportOnly must be a list of at most 20 check-name fragments");
				}
				var names = ciOut.putArray("reportOnly");
				for (JsonNode n : reportOnly) {
					if (!n.isString() || n.asText().isBlank() || n.asText().length() > 60) {
						throw new IllegalArgumentException("review.ci.reportOnly entries must be non-blank strings of at most 60 characters");
					}
					names.add(n.asText().strip());
				}
			}
		} else {
			ciOut.put("fix", false).put("maxRounds", DEFAULT_CI_ROUNDS);
		}
		any |= ciOut.path("fix").asBoolean();

		out.put("pauseBeforeFix", bool(in, "pauseBeforeFix", false, "review"));
		return any ? out : null;
	}

	/** Any part of the loop is switched on (self-review, the PR bot or CI fixing). */
	public static boolean anyEnabled(JsonNode config) {
		return selfEnabled(config) || botEnabled(config) || ciFix(config);
	}

	public static boolean selfEnabled(JsonNode config) {
		return config != null && config.path("self").path("enabled").asBoolean(false);
	}

	public static boolean botEnabled(JsonNode config) {
		return config != null && config.path("bot").path("enabled").asBoolean(false);
	}

	/**
	 * What a child of an aggregate or a 7.4 parent carries: the coordinator's PR-bot / CI part with self-review off (the coordinator's
	 * group review covers the child's code). Null when that leaves nothing to do. {@code ciFixOff}: a publisher's CI stays with its chain.
	 */
	public static ObjectNode childLoopBlock(JsonNode config, boolean ciFixOff) {
		if (!(config instanceof ObjectNode obj) || !(botEnabled(config) || ciFix(config))) {
			return null;
		}
		ObjectNode copy = obj.deepCopy();
		if (copy.get("self") instanceof ObjectNode self) {
			self.put("enabled", false);
		}
		if (ciFixOff && copy.get("ci") instanceof ObjectNode ci) {
			ci.put("fix", false);
		}
		return botEnabled(copy) || ciFix(copy) ? copy : null;
	}

	/** The check-name fragments whose failure is reported to the agent rather than fixed (see {@link #DEFAULT_REPORT_ONLY_CHECKS}). */
	public static List<String> reportOnlyChecks(JsonNode config) {
		JsonNode configured = config == null ? null : config.path("ci").get("reportOnly");
		if (configured == null || !configured.isArray()) {
			return DEFAULT_REPORT_ONLY_CHECKS;
		}
		List<String> out = new java.util.ArrayList<>();
		configured.forEach(n -> out.add(n.asText()));
		return out;
	}

	/** True when {@code checkName} contains one of the fragments, ignoring case. */
	public static boolean isReportOnly(String checkName, List<String> fragments) {
		String name = checkName == null ? "" : checkName.toLowerCase(java.util.Locale.ROOT);
		return fragments.stream().anyMatch(f -> !f.isBlank() && name.contains(f.toLowerCase(java.util.Locale.ROOT)));
	}

	public static boolean ciFix(JsonNode config) {
		return config != null && config.path("ci").path("fix").asBoolean(false);
	}

	private static ObjectNode obj(JsonNode node, String where) {
		if (node instanceof ObjectNode o) {
			return o;
		}
		throw new IllegalArgumentException(where + " must be a JSON object");
	}

	private static void rejectUnknown(ObjectNode node, Set<String> allowed, String where) {
		node.propertyNames().forEach(key -> {
			if (!allowed.contains(key)) {
				throw new IllegalArgumentException(where + "." + key + " is not supported (allowed: "
						+ new java.util.TreeSet<>(allowed) + ")");
			}
		});
	}

	private static boolean bool(ObjectNode node, String field, boolean fallback, String where) {
		JsonNode v = node.get(field);
		if (v == null || v.isNull()) {
			return fallback;
		}
		if (!v.isBoolean()) {
			throw new IllegalArgumentException(where + "." + field + " must be true or false");
		}
		return v.asBoolean();
	}

	private static void putText(ObjectNode out, ObjectNode in, String field, String where) {
		JsonNode v = in.get(field);
		if (v == null || v.isNull()) {
			return;
		}
		if (!v.isString()) {
			throw new IllegalArgumentException(where + "." + field + " must be a string");
		}
		String s = v.asText().strip();
		if (!s.isEmpty()) {
			out.put(field, s);
		}
	}

	private static int rounds(ObjectNode node, int fallback, String where) {
		JsonNode v = node.get("maxRounds");
		if (v == null || v.isNull()) {
			return fallback;
		}
		if (!v.isInt() || v.asInt() < 1 || v.asInt() > MAX_ROUNDS) {
			throw new IllegalArgumentException(where + ".maxRounds must be a whole number from 1 to " + MAX_ROUNDS);
		}
		return v.asInt();
	}

	private static String text(ObjectNode node, String field) {
		return node.hasNonNull(field) ? node.get(field).asText() : null;
	}
}
