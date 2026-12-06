package de.pamir.agentic.ui.session;

import java.util.UUID;

/**
 * A child session finished a turn and has nothing queued — it is IDLE and waiting. {@link AggregateService} uses it to notice a
 * child that stopped without calling {@code report_result} (docs/plan/phase-27-docker-and-aggregate-sessions.md decision 5).
 */
public record ChildTurnSettled(UUID childId, UUID parentId) {
}
