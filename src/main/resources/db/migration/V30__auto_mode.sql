-- Phase 29 gate S: auto mode's triage state (docs/plan/phase-29-auto-mode.md).
-- One row per Linear ticket the poller picked up. `content_hash` (title + description + other people's comments) decides re-triage:
-- a ticket is looked at again only when it changed, never because of an `updatedAt` bump (our own label/comment writes cause those).
-- `runs` keeps every verdict of the ticket, for calibrating the router against the user's own judgement.
CREATE TABLE ticket_triage (
    ticket_ref        text        PRIMARY KEY,
    linear_id         text,
    team_id           text,
    title             text,
    content_hash      text        NOT NULL,
    state             text        NOT NULL,   -- queued | triaging | ready | needs_info | rejected | approved | launched | skipped | failed
    verdict           jsonb,
    router_session_id uuid,
    launch_id         uuid,
    comment_id        text,
    note              text,
    cost_usd          numeric(12, 6) NOT NULL DEFAULT 0,
    runs              jsonb       NOT NULL DEFAULT '[]'::jsonb,
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ticket_triage_state_idx ON ticket_triage (state, updated_at);
