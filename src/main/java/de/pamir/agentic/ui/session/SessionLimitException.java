package de.pamir.agentic.ui.session;

/**
 * {@code ARTUS_MAX_SESSIONS} live sessions exist already. Still an {@link IllegalStateException} (REST maps it to 409 like before),
 * but typed so that the background schedulers that simply wait for a free slot (review loops, aggregates, the ticket launch queue)
 * can tell it from a real failure without matching the message.
 */
public class SessionLimitException extends IllegalStateException {

	public SessionLimitException(int maxSessions) {
		super("max concurrent sessions reached (" + maxSessions + ")");
	}
}
