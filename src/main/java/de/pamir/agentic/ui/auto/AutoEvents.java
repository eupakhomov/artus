package de.pamir.agentic.ui.auto;

/** Spring events auto mode publishes for anything that wants to mirror it (Slack): a verdict arrived, and what was done about a ticket. */
public final class AutoEvents {

	private AutoEvents() {
	}

	/** A router reported on {@code ticketRef}; the row now holds the verdict. */
	public record VerdictRecorded(String ticketRef) {
	}

	/** Something was done (or deliberately not done) about a ticket, in one line a person can read. */
	public record TicketActed(String ticketRef, String text) {
	}
}
