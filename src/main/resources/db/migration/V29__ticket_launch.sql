-- Phase 28 track T: the ticket board's launch queue (docs/plan/phase-28-review-loops-and-ticket-board.md).
-- One row per ticket the user asked to start. A tick imports the ticket (branch + prompt, BACKGROUND system lane) and creates the session while
-- there is room under ARTUS_MAX_SESSIONS; the rows survive a restart. `service_paths` has one entry = a development session, several (or none =
-- "let the aggregate decide") = an aggregate session.
CREATE TABLE ticket_launch (
    id            uuid        PRIMARY KEY,
    ticket_ref    text        NOT NULL,
    title         text,
    team          text,
    service_paths jsonb       NOT NULL DEFAULT '[]'::jsonb,
    base_branch   text,
    branch        text,
    prompt        text,
    model         text,
    overrides     jsonb       NOT NULL DEFAULT '{}'::jsonb,
    template_id   uuid,
    state         text        NOT NULL,                 -- queued | importing | starting | started | failed
    note          text,                                 -- why a queued row waits ("waiting for a free session slot")
    session_id    uuid,
    error         text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ticket_launch_state_idx ON ticket_launch (state, created_at);
