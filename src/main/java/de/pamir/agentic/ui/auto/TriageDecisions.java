package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageComment;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageTicket;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * What the poller does with one ticket it has just listed (docs/plan/phase-29-auto-mode.md proposals 11–12). Pure, so the rules are tested
 * without Linear or a database.
 */
final class TriageDecisions {

	enum Action {
		/** Nothing to do. */
		IGNORE,
		/** Never seen: store it and triage it. */
		QUEUE,
		/** Seen, changed since its verdict: triage it again. */
		REQUEUE
	}

	private TriageDecisions() {
	}

	/**
	 * The content a verdict was about: title, description and what OTHER people wrote in the comments. Not {@code updatedAt} (our own
	 * label and comment writes bump it) and not the API key owner's own comments (the questions auto mode itself posted).
	 */
	static String contentHash(TriageTicket ticket, String viewerId) {
		StringBuilder sb = new StringBuilder();
		sb.append(ticket.title().strip()).append('\u0000').append(ticket.description() == null ? "" : ticket.description().strip());
		for (TriageComment c : ticket.comments()) {
			if (viewerId != null && viewerId.equals(c.authorId())) {
				continue;
			}
			sb.append('\u0000').append(c.authorId()).append('\u0001').append(c.body().strip());
		}
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e); // SHA-256 is required of every JVM
		}
	}

	/**
	 * @param existing   the ticket's row, or null
	 * @param viewerId   the API key's owner: tickets assigned to somebody else are not ours to start
	 * @param hasSession a session of this ticket is open, or a launch of it is in flight
	 */
	static Action decide(Triage existing, TriageTicket ticket, String viewerId, boolean hasSession) {
		if (ticket.assigneeId() != null && viewerId != null && !ticket.assigneeId().equals(viewerId)) {
			return Action.IGNORE;
		}
		if (hasSession) {
			return Action.IGNORE;
		}
		if (existing == null) {
			return Action.QUEUE;
		}
		boolean changed = !existing.contentHash().equals(contentHash(ticket, viewerId));
		return switch (existing.state()) {
			// ready too (a deviation from the first draft): the ticket was edited before anyone acted on its verdict, so the verdict is stale
			case TicketTriageRepository.NEEDS_INFO, TicketTriageRepository.REJECTED, TicketTriageRepository.FAILED, TicketTriageRepository.READY ->
					changed ? Action.REQUEUE : Action.IGNORE;
			// queued / triaging: in progress; approved / launched: acted on; skipped: a human said "never"
			default -> Action.IGNORE;
		};
	}
}
