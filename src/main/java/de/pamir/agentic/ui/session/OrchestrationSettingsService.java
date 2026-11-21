package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsRepository;
import org.springframework.stereotype.Service;

/**
 * {@code orchestration.max-children} (docs/plan/phase-27-docker-and-aggregate-sessions.md decision B9): how many child
 * sessions one parent may have — the plan size of an aggregate and, as before, the lifetime cap of 7.4's
 * {@code spawn_child_session}. A standalone setting with its own endpoint (like Docker's), read on every use so a change
 * applies at once. Default 5, clamped to 1..12.
 */
@Service
public class OrchestrationSettingsService {

	public static final String KEY = "orchestration.max-children";
	public static final int DEFAULT_MAX_CHILDREN = 5;
	static final int MIN = 1;
	static final int MAX = 12;

	private final SettingsRepository repo;

	public OrchestrationSettingsService(SettingsRepository repo) {
		this.repo = repo;
	}

	public int maxChildren() {
		return repo.get(KEY).map(raw -> {
			try {
				return clamp(Integer.parseInt(raw.strip()));
			} catch (NumberFormatException e) {
				return DEFAULT_MAX_CHILDREN; // a hand-edited bad value must not take orchestration down
			}
		}).orElse(DEFAULT_MAX_CHILDREN);
	}

	/** Persists and returns the stored (clamped) value; out-of-range input is a 400 rather than a silent change. */
	public int setMaxChildren(int value) {
		if (value < MIN || value > MAX) {
			throw new IllegalArgumentException("max children must be between " + MIN + " and " + MAX + ", got " + value);
		}
		repo.set(KEY, Integer.toString(value));
		return value;
	}

	private static int clamp(int v) {
		return Math.min(MAX, Math.max(MIN, v));
	}
}
