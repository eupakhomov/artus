package de.pamir.agentic.ui.session;

import java.util.UUID;

/**
 * Published when any session's turn ended with nothing queued behind it (not after a Stop or a compaction) — the
 * generalisation of {@link ChildTurnSettled} the review loop (phase 28) needs for sessions that are not aggregate children.
 */
public record TurnSettled(UUID sessionId) {
}
