-- Phase 28 track R: review loops (docs/plan/phase-28-review-loops-and-ticket-board.md).
-- `review_config` = the session's snapshot of the `review` config block (self-review, PR bot, CI fixing); NULL = loop off.
-- `review_of`     = for a reviewer session: the session it reviews (not parent_session_id, so an aggregate's child can
--                   self-review without breaking the depth-1 rule and reviewers never count against the child cap).
-- `review_state`  = the loop's state on the DEVELOPER session (see ReviewLoopService); NULL until a loop starts.
ALTER TABLE session ADD COLUMN review_config jsonb;
ALTER TABLE session ADD COLUMN review_of uuid REFERENCES session (id) ON DELETE CASCADE;
ALTER TABLE session ADD COLUMN review_state text;
CREATE INDEX session_review_of_idx ON session (review_of) WHERE review_of IS NOT NULL;

-- One row per review round of a loop. Stages: A = self-review (a reviewer session), B = a PR-bot round (may carry CI failures),
-- C = a CI-only round, I = a cross-service integration review, K:<task key> = a publisher's contract review. A round of an earlier
-- loop (the loop was started again after it ended) carries the suffix ~<n>: A~1, B~1 (ReviewRoundRepository.archiveLoop).
CREATE TABLE review_round (
    id                   uuid        PRIMARY KEY,
    session_id           uuid        NOT NULL REFERENCES session (id) ON DELETE CASCADE,
    stage                text        NOT NULL,            -- see above
    round                int         NOT NULL,
    state                text        NOT NULL,
    head_sha             text,
    reviewer_session_id  uuid        REFERENCES session (id) ON DELETE SET NULL,
    verdict              text,                            -- approve | changes_requested (reviewer rounds: A, I, K:*)
    summary              text,
    findings             jsonb,
    held_findings        jsonb,                           -- pauseBeforeFix: what waits for the user's release
    snapshots            jsonb,                           -- stage A: [{sessionId, service, repo, sha, path}]; I / K:*: SnapshotSet entries
    notes                text,                            -- the developer's request_review notes (what this round was asked to look at)
    answer               text,                            -- the developer's final answer to this round's findings (request_review notes that ended the stage)
    started_at           timestamptz NOT NULL DEFAULT now(),
    first_activity_at    timestamptz,
    completed_at         timestamptz,
    UNIQUE (session_id, stage, round)
);
CREATE INDEX review_round_session_idx ON review_round (session_id);
