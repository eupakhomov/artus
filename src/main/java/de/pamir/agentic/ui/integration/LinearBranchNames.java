package de.pamir.agentic.ui.integration;

import java.net.URI;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic branch names from a Linear issue URL, e.g.
 * {@code https://linear.app/acme/issue/TKT-530/bank-feed-sync} + template
 * {@code "user/{{ticket}}-{{description}}"} → {@code user/TKT-530-bank-feed-sync}.
 * Placeholders: {@code {{ticket}}} (identifier as written in the URL) and {@code {{description}}} (the URL's slug).
 */
final class LinearBranchNames {

	private static final Pattern PATH = Pattern.compile("/issue/([A-Za-z][A-Za-z0-9]*-\\d+)(?:/([^/?#]*))?");
	private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*(ticket|description)\\s*}}");

	/** Longest branch name the remote accepts ("Branch name length is bigger than 75 characters"), prefix included. */
	static final int MAX_LENGTH = 75;

	private LinearBranchNames() {
	}

	/** Cuts {@code slug} to at most {@code max} characters at a '-' boundary (hard cut only if there is none). */
	static String shorten(String slug, int max) {
		if (slug.length() <= max) {
			return slug;
		}
		String cut = slug.substring(0, max);
		int dash = cut.lastIndexOf('-');
		if (slug.charAt(max) != '-' && dash > 0) {
			cut = cut.substring(0, dash);
		}
		return cut.replaceAll("[-/]+$", "");
	}

	/** Empty when there is no template, or {@code url} is not a Linear issue URL. */
	static Optional<String> fromUrl(String url, String template) {
		if (url == null || template == null || template.isBlank()) {
			return Optional.empty();
		}
		String path;
		try {
			URI uri = URI.create(url.strip());
			if (uri.getHost() == null || !uri.getHost().equalsIgnoreCase("linear.app") || uri.getRawPath() == null) {
				return Optional.empty();
			}
			path = uri.getRawPath();
		} catch (IllegalArgumentException e) {
			return Optional.empty();
		}
		Matcher m = PATH.matcher(path);
		if (!m.find()) {
			return Optional.empty();
		}
		String ticket = m.group(1).toUpperCase(java.util.Locale.ROOT);
		String description = m.group(2) == null ? "" : m.group(2);
		// Fill the description last and shorten only it (at a word boundary), so the user's prefix and the
		// ticket id always survive and the name never ends mid-word.
		String withoutDescription = PLACEHOLDER.matcher(template.strip()).replaceAll(r ->
				"ticket".equals(r.group(1)) ? Matcher.quoteReplacement(ticket) : "\u0000");
		int budget = Math.max(0, MAX_LENGTH - withoutDescription.replace("\u0000", "").length());
		String shortened = shorten(TicketImportService.sanitizeBranch(description, 500), budget);
		String branch = TicketImportService.sanitizeBranch(withoutDescription.replace("\u0000", shortened), MAX_LENGTH);
		return branch.isBlank() ? Optional.empty() : Optional.of(branch);
	}
}
