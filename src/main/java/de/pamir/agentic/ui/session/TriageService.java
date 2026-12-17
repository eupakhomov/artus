package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.auto.AutoConfig;
import de.pamir.agentic.ui.auto.AutoSettingsService;
import de.pamir.agentic.ui.auto.TicketTriageRepository;
import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.git.ServiceCatalog;
import de.pamir.agentic.ui.integration.LinearApiClient;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.tools.ToolCatalogService;
import de.pamir.agentic.ui.tools.ToolEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Auto mode's router (docs/plan/phase-29-auto-mode.md proposal 13): one read-only session per ticket, in Docker, that judges the ticket
 * against the rubric, the code and the data tools and reports with {@code submit_triage}. This class creates it, validates and stores the
 * verdict, chases a silent router once, and closes it afterwards. The decision of what to do with a verdict is {@code AutoModeService}'s.
 *
 * <p>Lives in the session package for {@link Untrusted} and {@link Reviewers}' read-only tool lists.
 */
@Service
public class TriageService {

	private static final Logger log = LoggerFactory.getLogger(TriageService.class);

	static final int MAX_DOD = 12;
	static final int MAX_QUESTIONS = 5;
	static final int MAX_TEXT = 400;
	static final int MAX_SUMMARY = 1500;
	static final int MAX_PROMPT = 4000;
	/** A runaway router is bounded by turns, not only by the daily budget. */
	static final int ROUTER_MAX_TURNS = 80;
	/** What a router may run without a prompt: files and read-only inspection; the data tools are added by name. */
	static final List<String> READ_ONLY_TOOLS = Reviewers.SNAPSHOT_TOOLS;
	private static final Pattern BRANCH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,99}");

	public record Dod(String item, String check) {
	}

	public record ServiceHint(String path, String why) {
	}

	/** What {@code submit_triage} carries. */
	public record VerdictInput(String verdict, String summary, List<Dod> dod, List<ServiceHint> services, List<String> questions,
							   Double confidence, String branchName, String kickoffPrompt, String recommendedModel) {
	}

	private final TicketTriageRepository triage;
	private final SessionService sessionService;
	private final SessionRepository sessions;
	private final AutoSettingsService settings;
	private final LinearApiClient linear;
	private final ServiceCatalog serviceCatalog;
	private final ToolCatalogService toolCatalog;
	private final EventJournal journal;
	private final JournalPublisher publisher;
	private final ObjectMapper mapper;
	private org.springframework.context.ApplicationEventPublisher events;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setEvents(org.springframework.context.ApplicationEventPublisher events) {
		this.events = events;
	}

	/** router id → times it went idle without a verdict. */
	private final Map<UUID, Integer> silences = new ConcurrentHashMap<>();
	/** routers whose cost was already added to their ticket's row (a router settles once after its verdict; this guards a repeat). */
	private final java.util.Set<UUID> costed = ConcurrentHashMap.newKeySet();

	public TriageService(TicketTriageRepository triage, SessionService sessionService, SessionRepository sessions, AutoSettingsService settings,
						 LinearApiClient linear, ServiceCatalog serviceCatalog, ToolCatalogService toolCatalog, EventJournal journal,
						 JournalPublisher publisher, ObjectMapper mapper) {
		this.triage = triage;
		this.sessionService = sessionService;
		this.sessions = sessions;
		this.settings = settings;
		this.linear = linear;
		this.serviceCatalog = serviceCatalog;
		this.toolCatalog = toolCatalog;
		this.journal = journal;
		this.publisher = publisher;
		this.mapper = mapper;
	}

	// ------------------------------------------------------------------ starting a router

	/**
	 * Starts the router for a queued row (queued → triaging). A full house is not a failure: the row stays queued.
	 *
	 * @return false when there was no free session slot
	 */
	public boolean start(Triage row) {
		if (!triage.transition(row.ticketRef(), TicketTriageRepository.QUEUED, TicketTriageRepository.TRIAGING, null)) {
			return true; // somebody else moved it
		}
		try {
			AutoConfig config = settings.current();
			LinearApiClient.Issue issue = linear.fetchIssue(row.ticketRef());
			SessionEntity router = sessionService.create(new SessionService.CreateOptions("triage " + row.ticketRef(), SessionEntity.TRIAGE_REPO,
					SessionEntity.TRIAGE_REPO, null, null, overrides(config, row.ticketRef(), issue), null, false)
					.withSessionType(SessionEntity.SESSION_TYPE_TRIAGE));
			triage.setRouter(row.ticketRef(), router.id());
			log.info("ticket {}: router session {} started", row.ticketRef(), router.id());
			return true;
		} catch (SessionLimitException e) {
			triage.transition(row.ticketRef(), TicketTriageRepository.TRIAGING, TicketTriageRepository.QUEUED, "waiting for a free session slot");
			return false;
		} catch (RuntimeException e) {
			String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
			log.warn("ticket {}: could not start a router: {}", row.ticketRef(), message);
			triage.transition(row.ticketRef(), TicketTriageRepository.TRIAGING, TicketTriageRepository.FAILED, "could not start the router: " + message);
			return true;
		}
	}

	ObjectNode overrides(AutoConfig config, String ticketRef, LinearApiClient.Issue issue) {
		ObjectNode o = mapper.createObjectNode();
		o.put("provider", "claude"); // catalog preApprove and the tool pre-approval below are Claude-only (v1)
		String model = config.router().model();
		if (List.of("cheap", "standard", "premium").contains(model)) {
			// a tier resolves to whatever the provider's catalog calls it now; none known yet = the provider's own default
			ModelCatalog.byTier("claude", model).ifPresent(id -> o.put("model", id));
		} else {
			o.put("model", model);
		}
		o.put("effort", config.router().effort());
		o.put("permissionMode", "default"); // a router reads text strangers wrote: it never skips approvals (decision 1)
		o.put("maxTurns", ROUTER_MAX_TURNS);
		o.put("dockerEnabled", true);
		o.put("slackEnabled", false);
		o.put("reflectionEnabled", false);
		o.put("codeIntelEnabled", false);
		String ecosystem = serviceCatalog.ecosystemRoot();
		if (ecosystem == null || ecosystem.isBlank()) {
			o.putNull("ecosystemPath");
		} else {
			o.put("ecosystemPath", ecosystem);
		}
		List<String> allowed = new ArrayList<>(READ_ONLY_TOOLS);
		allowed.addAll(dataToolGrants(config.router().tools()));
		o.set("allowedTools", mapper.valueToTree(allowed));
		o.set("tools", mapper.valueToTree(config.router().tools()));
		o.put("kickoffPrompt", kickoffPrompt(config, ticketRef, issue));
		return o;
	}

	/** {@code mcp__<server>} for each catalog MCP server the router may use — pre-approved, since nobody is there to answer a prompt. */
	List<String> dataToolGrants(List<String> names) {
		List<String> out = new ArrayList<>();
		for (ToolEntry e : toolCatalog.entries()) {
			if (names.contains(e.name()) && !e.isPlugin()) {
				out.add("mcp__" + e.name());
			}
		}
		return out;
	}

	String kickoffPrompt(AutoConfig config, String ticketRef, LinearApiClient.Issue issue) {
		StringBuilder sb = new StringBuilder();
		sb.append("Triage ticket ").append(ticketRef).append(".\n\n## Rubric\n").append(config.rubric()).append("\n\n");
		List<ServiceCatalog.Service> services = serviceCatalog.services();
		if (!services.isEmpty()) {
			sb.append("## Services in the ecosystem\n");
			for (ServiceCatalog.Service s : services) {
				sb.append("- ").append(s.name()).append(" — ").append(s.path()).append('\n');
			}
			sb.append('\n');
		}
		sb.append("## The ticket\n").append(Untrusted.wrap("ticket", ticketRef, "a Linear user", issue.render(24_000))).append("\n\n");
		sb.append("## Report\nCall `submit_triage` once with verdict `ready`, `needs_info` or `rejected`:\n"
				+ "- `ready`: `dod` = 1–" + MAX_DOD + " items, each {item: what must be true, check: how a reviewer verifies it}; `services` "
				+ "(path + why): name every service the ticket mentions or clearly concerns, even for a read-only investigation — leave it empty only when "
				+ "you really cannot tell; optional `branchName`, `kickoffPrompt` (what the developer "
				+ "session should be told, beyond the DoD) and `recommendedModel` (cheap | standard | premium).\n"
				+ "- `needs_info`: `questions` = 1–" + MAX_QUESTIONS + " specific questions to the ticket's author; only what would change WHAT is built.\n"
				+ "- `rejected`: not code work, a duplicate, or out of scope — say which in the summary.\n"
				+ "Always: `summary` (what you checked and why) and `confidence` (0–1). Never put query results, identifiers or personal data in them.");
		return sb.toString();
	}

	// ------------------------------------------------------------------ the verdict

	/**
	 * {@code submit_triage}: validates (a bad report is an {@link IllegalArgumentException} the router sees and can correct), stores the
	 * verdict and moves the row. The router is closed once its turn has settled.
	 */
	public String submit(UUID sessionId, VerdictInput in) {
		SessionEntity session = sessions.find(sessionId).orElseThrow(() -> new IllegalArgumentException("no session " + sessionId));
		if (!session.triage()) {
			throw new IllegalStateException("submit_triage is only usable from a triage session");
		}
		Triage row = triage.findByRouter(sessionId).orElseThrow(() -> new IllegalStateException("this router has no ticket"));
		if (!TicketTriageRepository.TRIAGING.equals(row.state())) {
			throw new IllegalStateException("a verdict for " + row.ticketRef() + " was already recorded — end your turn");
		}
		ObjectNode verdict = validate(in);
		String state = switch (verdict.path("verdict").asText()) {
			case "ready" -> TicketTriageRepository.READY;
			case "needs_info" -> TicketTriageRepository.NEEDS_INFO;
			default -> TicketTriageRepository.REJECTED;
		};
		// no cost yet: a turn's cost reaches the journal only when the turn ends, i.e. after this call — it is added in settled()
		if (!triage.recordVerdict(row.ticketRef(), state, verdict, BigDecimal.ZERO)) {
			throw new IllegalStateException("a verdict for " + row.ticketRef() + " was already recorded — end your turn");
		}
		publisher.record(sessionId, "triage_verdict", mapper.createObjectNode().put("ticketRef", row.ticketRef()).put("state", state)
				.put("confidence", verdict.path("confidence").asDouble()).put("summary", verdict.path("summary").asText()));
		if (events != null) {
			events.publishEvent(new de.pamir.agentic.ui.auto.AutoEvents.VerdictRecorded(row.ticketRef()));
		}
		log.info("ticket {}: verdict {} (confidence {})", row.ticketRef(), state, verdict.path("confidence").asDouble());
		return "Recorded: " + verdict.path("verdict").asText() + ". End your turn now.";
	}

	ObjectNode validate(VerdictInput in) {
		if (in == null) {
			throw new IllegalArgumentException("a verdict is required");
		}
		String kind = in.verdict() == null ? "" : in.verdict().strip().toLowerCase(java.util.Locale.ROOT);
		if (!List.of("ready", "needs_info", "rejected").contains(kind)) {
			throw new IllegalArgumentException("verdict must be ready, needs_info or rejected — not '" + in.verdict() + "'");
		}
		if (in.summary() == null || in.summary().isBlank()) {
			throw new IllegalArgumentException("summary is required: what you checked and why you decided so");
		}
		if (in.confidence() == null || in.confidence() < 0 || in.confidence() > 1) {
			throw new IllegalArgumentException("confidence is required and must be between 0 and 1");
		}
		ObjectNode v = mapper.createObjectNode();
		v.put("verdict", kind);
		v.put("summary", clip(in.summary(), MAX_SUMMARY));
		v.put("confidence", in.confidence());

		ArrayNode dod = v.putArray("dod");
		List<Dod> items = in.dod() == null ? List.of() : in.dod();
		if ("ready".equals(kind)) {
			if (items.isEmpty()) {
				throw new IllegalArgumentException("a ready ticket needs a definition of done: dod must have at least one {item, check}");
			}
			if (items.size() > MAX_DOD) {
				throw new IllegalArgumentException("dod has " + items.size() + " items — at most " + MAX_DOD + "; merge the small ones");
			}
			for (Dod d : items) {
				if (d == null || d.item() == null || d.item().isBlank()) {
					throw new IllegalArgumentException("every dod entry needs an item");
				}
				dod.addObject().put("item", clip(d.item(), MAX_TEXT)).put("check", d.check() == null ? "" : clip(d.check(), MAX_TEXT));
			}
		}
		ArrayNode questions = v.putArray("questions");
		List<String> qs = in.questions() == null ? List.of() : in.questions().stream().filter(q -> q != null && !q.isBlank()).toList();
		if ("needs_info".equals(kind)) {
			if (qs.isEmpty()) {
				throw new IllegalArgumentException("needs_info needs at least one specific question");
			}
			if (qs.size() > MAX_QUESTIONS) {
				throw new IllegalArgumentException("at most " + MAX_QUESTIONS + " questions — keep the ones that change what is built");
			}
			qs.forEach(q -> questions.add(clip(q, MAX_TEXT)));
		}
		ArrayNode services = v.putArray("services");
		ArrayNode dropped = v.putArray("droppedServices");
		if ("ready".equals(kind)) {
			List<ServiceCatalog.Service> known = serviceCatalog.services();
			for (ServiceHint hint : in.services() == null ? List.<ServiceHint>of() : in.services()) {
				if (hint == null || hint.path() == null || hint.path().isBlank()) {
					continue;
				}
				ServiceCatalog.Service match = resolve(known, hint.path().strip());
				if (match == null) {
					dropped.add(hint.path().strip());
				} else if (services.valueStream().noneMatch(n -> n.path("path").asText().equals(match.path()))) {
					services.addObject().put("name", match.name()).put("path", match.path()).put("why", hint.why() == null ? "" : clip(hint.why(), MAX_TEXT));
				}
			}
			if (in.branchName() != null && BRANCH.matcher(in.branchName().strip()).matches()) {
				v.put("branchName", in.branchName().strip());
			}
			if (in.kickoffPrompt() != null && !in.kickoffPrompt().isBlank()) {
				v.put("kickoffPrompt", clip(in.kickoffPrompt(), MAX_PROMPT));
			}
			if (in.recommendedModel() != null && !in.recommendedModel().isBlank()) {
				v.put("recommendedModel", in.recommendedModel().strip());
			}
		}
		return v;
	}

	private static ServiceCatalog.Service resolve(List<ServiceCatalog.Service> known, String pathOrName) {
		for (ServiceCatalog.Service s : known) {
			if (s.path().equals(pathOrName) || s.name().equals(pathOrName)) {
				return s;
			}
		}
		try {
			String normalized = Path.of(pathOrName).toAbsolutePath().normalize().toString();
			return known.stream().filter(s -> s.path().equals(normalized)).findFirst().orElse(null);
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static String clip(String s, int max) {
		String t = s.strip();
		return t.length() <= max ? t : t.substring(0, max - 1) + "…";
	}

	// ------------------------------------------------------------------ keeping routers honest

	/** A router went idle: with a verdict recorded it is done (closed); without one it is reminded once, then its row fails. */
	@EventListener
	public void onTurnSettled(TurnSettled event) {
		Thread.ofVirtual().name("triage-settled").start(() -> {
			try {
				settled(event.sessionId());
			} catch (RuntimeException e) {
				log.warn("triage: turn-settled handling failed for {}: {}", event.sessionId(), e.getMessage());
			}
		});
	}

	void settled(UUID id) {
		SessionEntity s = sessions.find(id).orElse(null);
		if (s == null || !s.triage()) {
			return;
		}
		Triage row = triage.findByRouter(id).orElse(null);
		if (row == null && justCreated(s)) {
			return; // the row is linked to its router a moment after the session exists — not an orphan yet
		}
		if (row == null || !TicketTriageRepository.TRIAGING.equals(row.state())) {
			if (row != null && costed.add(id)) {
				triage.addCost(row.ticketRef(), journal.costToDate(id)); // the verdict is in and the turn is over: now the cost is known
			}
			close(id);
			return;
		}
		int n = silences.merge(id, 1, Integer::sum);
		if (n == 1) {
			sessionService.sendUserMessage(id, "You ended your turn without calling submit_triage. Report your decision now: call "
					+ "`submit_triage` with sessionId=" + id + " — explaining in prose does not record anything.");
			return;
		}
		if (fail(row, id, "the router ended its turn twice without a verdict")) {
			log.warn("ticket {}: router {} stayed silent — failed", row.ticketRef(), id);
		}
		close(id);
	}

	/** A router closed from outside (the user, the orphan cleaner) while its ticket was still being triaged: that triage failed. */
	@EventListener
	public void onSessionClosed(SessionClosed event) {
		silences.remove(event.sessionId());
		costed.remove(event.sessionId());
		triage.findByRouter(event.sessionId()).ifPresent(row -> {
			if (fail(row, event.sessionId(), "the router session was closed before it reported")) {
				log.warn("ticket {}: router {} closed without a verdict", row.ticketRef(), event.sessionId());
			}
		});
	}

	/**
	 * Housekeeping on the poller's tick: a router whose session is gone or crashed fails its ticket (a restart-interrupted one is
	 * re-queued — it never reported, nothing was lost), and a router that already reported but is still open is closed.
	 */
	public void reconcile() {
		for (Triage row : triage.inState(TicketTriageRepository.TRIAGING)) {
			SessionEntity router = row.routerSessionId() == null ? null : sessions.find(row.routerSessionId()).orElse(null);
			if (router == null) {
				// no router yet: the row was moved to triaging and the backend stopped before the session existed
				triage.transition(row.ticketRef(), TicketTriageRepository.TRIAGING, TicketTriageRepository.QUEUED, null);
				continue;
			}
			switch (router.state()) {
				case CLOSED, CLOSING, FAILED -> fail(row, router.id(), "the router session ended without a verdict");
				case CRASHED -> {
					boolean restart = "backend_restart".equals(router.crashReason());
					boolean moved = restart ? triage.transition(row.ticketRef(), TicketTriageRepository.TRIAGING, TicketTriageRepository.QUEUED, null)
							: fail(row, router.id(), "the router crashed");
					if (moved) {
						close(router.id());
					}
				}
				default -> {
				}
			}
		}
		for (SessionEntity s : sessions.findAll()) {
			if (!s.triage() || s.state() == SessionState.CLOSED || s.state() == SessionState.CLOSING) {
				continue;
			}
			Triage row = triage.findByRouter(s.id()).orElse(null);
			if (row == null && justCreated(s)) {
				continue;
			}
			if (row == null || !TicketTriageRepository.TRIAGING.equals(row.state())) {
				if (s.state() == SessionState.IDLE || s.state() == SessionState.PARKED || s.state() == SessionState.CRASHED) {
					close(s.id());
				}
			}
		}
	}

	/** A session younger than this may simply not be linked to its ticket row yet. */
	private static boolean justCreated(SessionEntity s) {
		return s.createdAt() != null && s.createdAt().isAfter(java.time.Instant.now().minusSeconds(120));
	}

	/** triaging → failed, keeping what the router cost so far (it counts against the daily budget either way). */
	private boolean fail(Triage row, UUID routerId, String note) {
		if (!triage.transition(row.ticketRef(), TicketTriageRepository.TRIAGING, TicketTriageRepository.FAILED, note)) {
			return false;
		}
		triage.addCost(row.ticketRef(), journal.costToDate(routerId));
		return true;
	}

	private void close(UUID routerId) {
		Thread.ofVirtual().name("triage-close").start(() -> {
			try {
				sessionService.close(routerId, "discard", null);
			} catch (RuntimeException e) {
				log.warn("triage: could not close router {}: {}", routerId, e.getMessage());
			}
		});
	}
}
