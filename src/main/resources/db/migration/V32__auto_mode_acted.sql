-- gate A: how many router verdicts of this ticket auto mode has already acted on (posted questions / launched / decided to wait),
-- so one verdict is acted on exactly once and a re-triage (a new run) is acted on again
ALTER TABLE ticket_triage ADD COLUMN acted_runs int NOT NULL DEFAULT 0;
