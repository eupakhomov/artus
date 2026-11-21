package de.pamir.agentic.ui.session;

import java.util.UUID;

/**
 * A child session of an aggregate stopped working for good without (necessarily) reporting: its sidecar crashed or
 * it was closed. {@link AggregateService} listens, marks the task blocked and wakes the aggregate with the facts
 * (docs/plan/phase-27-docker-and-aggregate-sessions.md track B, decision 4). {@code how} is {@code crashed} or {@code closed}.
 */
public record ChildSessionEnded(UUID childId, UUID parentId, String how) {
}
