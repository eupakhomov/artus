package de.pamir.agentic.ui.session;

import java.util.UUID;

/**
 * A session's review loop reached a terminal state ({@code done}, {@code stopped} or {@code failed}). {@code parentId} is the
 * aggregate / 7.4 parent of a child session, else null — an aggregate waits for all its children's PR-bot loops before it is asked
 * for its summary (phase 28 track X, decision X7.5).
 */
public record ReviewLoopEnded(UUID sessionId, UUID parentId, String state) {
}
