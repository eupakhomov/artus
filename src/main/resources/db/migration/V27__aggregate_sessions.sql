-- Phase 27 track B: aggregate sessions (docs/plan/phase-27-docker-and-aggregate-sessions.md).
-- `child_config` = the defaults an aggregate's child sessions are created with (provider, model, effort,
-- permissionMode, template, tools, dockerEnabled/dockerImage); NULL for every other session.
ALTER TABLE session ADD COLUMN child_config jsonb;

-- One row per planned child task of an aggregate. The backend scheduler (AggregateService) owns the state machine:
-- waiting -> running -> done | blocked | failed. `child_id` is the development session started for the task.
CREATE TABLE aggregate_task (
    aggregate_id uuid        NOT NULL REFERENCES session (id) ON DELETE CASCADE,
    task_key     text        NOT NULL,
    service_path text        NOT NULL,
    branch       text        NOT NULL,
    prompt       text        NOT NULL,
    depends_on   jsonb       NOT NULL DEFAULT '[]'::jsonb,
    publishes    boolean     NOT NULL DEFAULT false,
    model        text,
    state        text        NOT NULL DEFAULT 'waiting',
    child_id     uuid        REFERENCES session (id) ON DELETE SET NULL,
    handover     jsonb,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (aggregate_id, task_key)
);
CREATE INDEX aggregate_task_child_idx ON aggregate_task (child_id);
