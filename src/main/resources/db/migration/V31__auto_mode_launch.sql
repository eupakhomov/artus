-- Phase 29 gate P: launches started by auto mode, and the definition of done they carry (docs/plan/phase-29-auto-mode.md).
-- `origin` = who queued the launch: the ticket board ('board') or auto mode ('auto'); only auto launches keep slots free for interactive work.
-- `dod` = the router's definition of done, [{item, check}]; copied to the session it starts (session.dod) for the reviewers and the PR body.
ALTER TABLE ticket_launch ADD COLUMN origin text NOT NULL DEFAULT 'board';
ALTER TABLE ticket_launch ADD COLUMN dod jsonb;
ALTER TABLE session ADD COLUMN dod jsonb;
