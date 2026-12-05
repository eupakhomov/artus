package de.pamir.agentic.ui.review;

import de.pamir.agentic.ui.review.BotReviewDetector.Finding;
import de.pamir.agentic.ui.review.FindingsStrategy.Output;
import de.pamir.agentic.ui.review.FindingsStrategy.Param;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** The built-in {@link FindingsStrategy} set. Adding a bot with a new layout = one more entry here. */
public final class FindingsStrategies {

	public static final String ALL = "all";
	public static final String INLINE = "inline";
	public static final String INLINE_AND_SECTIONS = "inline+sections";
	public static final String SECTIONS = "sections";

	private static final Map<String, FindingsStrategy> BY_ID = new LinkedHashMap<>();

	static {
		register(new Simple(ALL, "Everything the bot wrote",
				"Every inline comment, every non-approving review body and every comment of the bot. The right start for an unknown bot "
						+ "— noisy for one with a sticky summary.",
				List.of(new Param("ignoreBodyPattern", "Regex: bodies matching it (a marker-only review, a status notice) are not findings", false)),
				(o, p) -> {
					Pattern ignore = optionalPattern(p.get("ignoreBodyPattern"));
					List<Finding> out = new ArrayList<>(inline(o));
					for (var r : o.reviews()) {
						if (!"APPROVED".equalsIgnoreCase(r.state()) && usable(r.body(), ignore)) {
							out.add(new Finding("review-" + r.id(), null, null, r.body()));
						}
					}
					for (var c : o.issue()) {
						if (usable(c.body(), ignore)) {
							out.add(new Finding("comment-" + c.id(), null, null, c.body()));
						}
					}
					return out;
				}));
		register(new Simple(INLINE, "Inline comments only",
				"One finding per inline review comment; review bodies and issue comments (summaries, walkthroughs) are ignored.",
				List.of(), (o, p) -> inline(o)));
		register(new Simple(INLINE_AND_SECTIONS, "Inline comments + summary sections",
				"Inline comments, plus the <details> sections of the bot's summary comment whose title matches — for a bot that posts "
						+ "the findings it cannot anchor to a line only in its summary (e.g. a \"1 finding (not posted inline)\" section).",
				List.of(new Param("titlePattern", "Regex (case-insensitive find) on the section title", true)),
				(o, p) -> {
					List<Finding> out = new ArrayList<>(inline(o));
					out.addAll(sections(o, p.get("titlePattern")));
					return out;
				}));
		register(new Simple(SECTIONS, "Summary sections only",
				"Only the <details> sections of the bot's comments whose title matches; inline comments are ignored.",
				List.of(new Param("titlePattern", "Regex (case-insensitive find) on the section title", true)),
				(o, p) -> sections(o, p.get("titlePattern"))));
	}

	private FindingsStrategies() {
	}

	public static List<FindingsStrategy> all() {
		return List.copyOf(BY_ID.values());
	}

	public static FindingsStrategy get(String id) {
		FindingsStrategy s = BY_ID.get(id == null || id.isBlank() ? ALL : id);
		if (s == null) {
			throw new IllegalArgumentException("unknown findings strategy '" + id + "' (known: " + BY_ID.keySet() + ")");
		}
		return s;
	}

	private static void register(FindingsStrategy s) {
		BY_ID.put(s.id(), s);
	}

	private static List<Finding> inline(Output o) {
		List<Finding> out = new ArrayList<>();
		for (var c : o.inline()) {
			out.add(new Finding("gh-" + c.id(), c.path(), c.line(), c.body()));
		}
		return out;
	}

	private static List<Finding> sections(Output o, String titlePattern) {
		List<Finding> out = new ArrayList<>();
		for (var c : o.issue()) {
			if (c.body() == null) {
				continue;
			}
			int n = 0;
			for (String block : BotReviewDetector.summaryBlocks(c.body(), titlePattern)) {
				out.add(new Finding("summary-" + c.id() + "-" + (++n), null, null, block));
			}
		}
		return out;
	}

	private static boolean usable(String body, Pattern ignore) {
		return body != null && !body.isBlank() && (ignore == null || !ignore.matcher(body).find());
	}

	private static Pattern optionalPattern(String regex) {
		return regex == null || regex.isBlank() ? null : Pattern.compile(regex, Pattern.DOTALL);
	}

	private record Simple(String id, String label, String description, List<Param> params,
						  java.util.function.BiFunction<Output, Map<String, String>, List<Finding>> fn) implements FindingsStrategy {

		@Override
		public void validate(Map<String, String> p) {
			FindingsStrategy.super.validate(p);
			for (String key : p.keySet()) {
				if (params.stream().noneMatch(x -> x.name().equals(key))) {
					throw new IllegalArgumentException("findings strategy '" + id + "' has no parameter '" + key + "'");
				}
			}
			for (String key : List.of("ignoreBodyPattern", "titlePattern")) {
				if (p.get(key) != null && !p.get(key).isBlank()) {
					try {
						Pattern.compile(p.get(key));
					} catch (PatternSyntaxException e) {
						throw new IllegalArgumentException("findings strategy '" + id + "': " + key + " is not a valid regex: " + e.getDescription());
					}
				}
			}
		}

		@Override
		public List<Finding> extract(Output output, Map<String, String> p) {
			return fn.apply(output, p == null ? Map.of() : p);
		}
	}
}
