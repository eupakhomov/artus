package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.journal.EventJournal.JournalEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

/**
 * Tells "the agent chose to stop without reporting" from "the provider refused the turn" (spend cap, auth, outage). Both end a
 * turn with nothing submitted, but only the first is worth a reminder — a reminder to a reviewer whose provider is down just fails
 * again and hides the real reason. Reads the two journal events a failed turn leaves behind: the sidecar's {@code error} and the
 * {@code turn_complete} whose {@code stopReason} starts with {@code failed} (Codex) or is {@code error_during_execution} (Claude).
 */
final class ProviderFailure {

	private static final int MAX_LENGTH = 300;
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private ProviderFailure() {
	}

	/** The provider's own message when the session's last turn failed, empty when it simply ended without reporting. */
	static Optional<String> describe(Optional<JournalEvent> lastTurnComplete, Optional<JournalEvent> lastError) {
		String stop = lastTurnComplete.map(e -> e.payload().path("stopReason").asText("")).orElse("");
		boolean failed = stop.startsWith("failed") || stop.equals("error_during_execution");
		if (!failed) {
			return Optional.empty();
		}
		long turnSeq = lastTurnComplete.get().seq();
		String message = lastError.filter(e -> e.seq() <= turnSeq).map(e -> readable(e.payload().path("message").asText(""))).orElse("");
		if (message.isBlank()) {
			message = stop.startsWith("failed:") ? stop.substring("failed:".length()).strip() : stop;
		}
		return Optional.of(cap(message));
	}

	/** Codex wraps the provider's text as {@code {"error":{"message":…}}}; anything else is shown as it is. */
	private static String readable(String raw) {
		String text = raw.strip();
		if (text.startsWith("{")) {
			try {
				JsonNode json = MAPPER.readTree(text);
				String inner = json.path("error").path("message").asText("");
				if (inner.isBlank()) {
					inner = json.path("message").asText("");
				}
				if (!inner.isBlank()) {
					return inner.strip();
				}
			} catch (RuntimeException e) {
				// not JSON after all: fall through to the raw text
			}
		}
		return text;
	}

	private static String cap(String text) {
		String one = text.replaceAll("\\s+", " ").strip();
		return one.length() <= MAX_LENGTH ? one : one.substring(0, MAX_LENGTH - 1) + "…";
	}
}
