package de.pamir.agentic.ui.integration;

import java.util.UUID;

/**
 * Published when a ticket launch has created its session (phase 29): auto mode listens, to assign the ticket, move it to started and
 * link the launch to its triage row. An event, not a call, because the launch queue must not depend on the auto package.
 */
public record TicketLaunched(UUID launchId, String ticketRef, String origin, UUID sessionId) {
}
