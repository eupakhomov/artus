package de.pamir.agentic.ui.session;

import java.util.UUID;

/** Published once a session is CLOSED (worktree removed). {@code reviewOf} is the developer a closed reviewer served, else null. */
public record SessionClosed(UUID sessionId, UUID reviewOf) {
}
