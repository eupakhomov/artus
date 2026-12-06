package de.pamir.agentic.ui.session;

import tools.jackson.databind.JsonNode;

import java.util.UUID;

/**
 * A cross-service review of a group (phase 28 track X) is over — approved, capped, nothing new to review, skipped by the
 * user or failed. The coordinator (an aggregate, a 7.4 parent) carries on from here: contract review → the publish chain,
 * integration review → the PRs. Published off the loop's lock, on its own thread.
 *
 * @param stage       {@code I} (integration) or {@code K:<task key>} (contract)
 * @param approved    the last round approved (possibly with optional remarks); false for a cap / failure / skip
 * @param outstanding the last round's findings that were not re-reviewed — they belong in the PR descriptions; may be null
 */
public record GroupReviewFinished(UUID coordinatorId, String stage, boolean approved, String reason, JsonNode outstanding) {
}
