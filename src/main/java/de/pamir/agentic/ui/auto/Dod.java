package de.pamir.agentic.ui.auto;

import tools.jackson.databind.JsonNode;

/**
 * The router's definition of done, [{item, check}], as text for the three places it travels to (docs/plan/phase-29-auto-mode.md
 * proposal 17): the developer's kickoff prompt, the reviewers' criteria and the pull request body.
 */
public final class Dod {

	private Dod() {
	}

	public static boolean present(JsonNode dod) {
		return dod != null && dod.isArray() && !dod.isEmpty();
	}

	/** For the session that does the work. */
	public static String kickoffBlock(JsonNode dod) {
		if (!present(dod)) {
			return "";
		}
		StringBuilder sb = new StringBuilder("## Definition of done\nEvery item must be true when you finish; the check says how a reviewer will verify it.\n");
		dod.forEach(d -> sb.append(line(d)));
		sb.append("If an item says the answer goes on the ticket, post it as a comment with the Linear `save_comment` tool.");
		return sb.toString();
	}

	/** For a reviewer: unmet items are findings. */
	public static String reviewBlock(JsonNode dod) {
		if (!present(dod)) {
			return "";
		}
		StringBuilder sb = new StringBuilder("The ticket's definition of done — judge the work against it. Raise a `major` finding, naming the item, "
				+ "for every item that is not met or cannot be verified from the work:\n");
		dod.forEach(d -> sb.append(line(d)));
		return sb.toString();
	}

	/** For the pull request body. Every box is unticked: nothing in the review says which items were met, the reviewer ticks them. */
	public static String prChecklist(JsonNode dod) {
		if (!present(dod)) {
			return "";
		}
		StringBuilder sb = new StringBuilder("### Definition of done\n");
		dod.forEach(d -> sb.append(line(d)));
		return sb.toString();
	}

	private static String line(JsonNode d) {
		String item = d.path("item").asText("").strip();
		String check = d.path("check").asText("").strip();
		return "- [ ] " + item + (check.isEmpty() ? "" : " — check: " + check) + "\n";
	}
}
