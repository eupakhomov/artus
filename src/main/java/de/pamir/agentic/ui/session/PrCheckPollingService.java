package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Polls gh for CI status on any session with an open PR, journaling a pr_status_changed
 * event whenever the aggregate status changes. Ticks every 30s regardless of the
 * configured interval, so raising/lowering it in Settings takes effect on the next tick
 * without a restart — see SettingsService.prCheckPollIntervalSeconds.
 */
@Service
public class PrCheckPollingService {

	private static final Logger log = LoggerFactory.getLogger(PrCheckPollingService.class);
	/**
	 * gh failures in a row before ERROR is stored. A single failure (GitHub's GraphQL "Something went wrong", a timeout) is common and
	 * says nothing about CI: storing ERROR for it used to stop the polling for good — and a review loop waiting for CI with it.
	 */
	static final int ERRORS_BEFORE_REPORTING = 5;

	private final SessionRepository sessions;
	private final SettingsService settings;
	private final GitOpsService gitOps;
	private final JournalPublisher journalPublisher;
	private final ObjectMapper mapper;
	/** session id → gh failures in a row. */
	private final Map<UUID, Integer> failures = new ConcurrentHashMap<>();

	public PrCheckPollingService(SessionRepository sessions, SettingsService settings, GitOpsService gitOps,
								  JournalPublisher journalPublisher, ObjectMapper mapper) {
		this.sessions = sessions;
		this.settings = settings;
		this.gitOps = gitOps;
		this.journalPublisher = journalPublisher;
		this.mapper = mapper;
	}

	@Scheduled(fixedDelay = 30_000)
	void pollPrChecks() {
		if (!settings.current().prChecksEnabled()) {
			return;
		}
		Instant cutoff = Instant.now().minusSeconds(settings.current().prCheckPollIntervalSeconds());
		for (SessionEntity session : sessions.findAwaitingPrCheck(cutoff)) {
			try {
				checkOne(session);
			} catch (RuntimeException e) {
				log.warn("PR check failed for session {}: {}", session.id(), e.getMessage());
			}
		}
	}

	void checkOne(SessionEntity session) {
		var result = gitOps.checkPrStatus(Path.of(session.worktreePath()), session.prUrl());
		if (result.status() == GitOpsService.PrCheckStatus.ERROR) {
			int inARow = failures.merge(session.id(), 1, Integer::sum);
			if (inARow < ERRORS_BEFORE_REPORTING) {
				sessions.touchPrCheck(session.id(), Instant.now()); // unknown, not failed: keep status and head, try again next interval
				return;
			}
			// still unanswered: say so (ERROR keeps being polled while the session is open), but keep the head commit we knew
			result = new GitOpsService.PrCheckResult(GitOpsService.PrCheckStatus.ERROR, session.prHeadSha());
		} else {
			failures.remove(session.id());
		}
		String status = result.status().name();
		String previousStatus = session.prCheckStatus();
		sessions.updatePrCheck(session.id(), status, result.headSha(), Instant.now());
		if (!status.equals(previousStatus)) {
			ObjectNode payload = mapper.createObjectNode()
					.put("url", session.prUrl())
					.put("status", status)
					.put("previousStatus", previousStatus)
					.put("headSha", result.headSha());
			journalPublisher.record(session.id(), "pr_status_changed", payload);
		}
	}
}
