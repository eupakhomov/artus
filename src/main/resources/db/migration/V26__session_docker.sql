-- Phase 27 track A: sessions in Docker. `docker_enabled` is baked at creation (the CLI's conversation store
-- lives in a per-session container home, so a live session cannot be flipped); `docker_image` is the image the
-- session was started with (NULL = the Settings default at creation time was used and is stored here too, so a
-- resume after a Settings change keeps the same image).
ALTER TABLE session ADD COLUMN docker_enabled boolean NOT NULL DEFAULT false;
ALTER TABLE session ADD COLUMN docker_image text;
