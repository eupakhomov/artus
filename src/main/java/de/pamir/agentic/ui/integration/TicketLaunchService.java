package de.pamir.agentic.ui.integration;

import de.pamir.agentic.ui.config.SettingsRepository;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.integration.TicketLaunchRepository.Launch;
import de.pamir.agentic.ui.session.SessionEntity;
import de.pamir.agentic.ui.session.SessionLimitException;
import de.pamir.agentic.ui.session.SessionService;
import de.pamir.agentic.ui.session.SystemTurnLane;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 28 track T: the ticket board's launch queue. {@code POST /api/tickets/launch} stores rows; this service works them off one at a time —
 * import the ticket (branch + prompt, on the BACKGROUND system lane so the quick dialogs stay free), then create the session — while there is
 * room under {@code ARTUS_MAX_SESSIONS}; at the cap the rest wait. One service → a development session (Track R loop from the shared config's
 * {@code review} block); several, or none ("let the aggregate decide") → an aggregate session (Track X). Rows are in the DB, so a restart resumes.
 */
@Service
public class TicketLaunchService {

	private static final Logger log = LoggerFactory.getLogger(TicketLaunchService.class);
	static final String TEAM_SERVICES_KEY = "ticket.team-services";
	static final String WAITING_FOR_SLOT = "waiting for a free session slot";
	private static final List<String> CHILD_KEYS = List.of("provider", "model", "effort", "tools");
	/** Launch override (not a session field): the permission mode an aggregate's children start in; the dialog's choice, bypass when absent. */
	static final String CHILD_PERMISSION_KEY = "childPermissionMode";
	static final String DEFAULT_CHILD_PERMISSION = "bypassPermissions";

	public record Item(String ticketRef, String title, String team, List<String> servicePaths, String baseBranch, String branch, String prompt, String model) {
	}

	private final TicketLaunchRepository launches;
	private final TicketImportService imports;
	private final SessionService sessionService;
	private final GitWorktreeService worktrees;
	private final SettingsService settings;
	private final SettingsRepository settingsStore;
	private final ObjectMapper mapper;
	private final AtomicBoolean running = new AtomicBoolean();
	private volatile boolean recovered;
	private org.springframework.context.ApplicationEventPublisher events; // null in unit tests
	private de.pamir.agentic.ui.auto.AutoSettingsService autoSettings; // null in unit tests

	public TicketLaunchService(TicketLaunchRepository launches, TicketImportService imports, SessionService sessionService, GitWorktreeService worktrees,
							   SettingsService settings, SettingsRepository settingsStore, ObjectMapper mapper) {
		this.launches = launches;
		this.imports = imports;
		this.sessionService = sessionService;
		this.worktrees = worktrees;
		this.settings = settings;
		this.settingsStore = settingsStore;
		this.mapper = mapper;
	}

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setEvents(org.springframework.context.ApplicationEventPublisher events) {
		this.events = events;
	}

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setAutoSettings(de.pamir.agentic.ui.auto.AutoSettingsService autoSettings) {
		this.autoSettings = autoSettings;
	}

	// ------------------------------------------------------------------ requests

	/**
	 * Phase 29: queues a launch for auto mode. Same queue as the board's, but {@code origin = 'auto'} makes it keep the reserved slots free
	 * and respect the in-flight cap, and it carries the router's definition of done. A ticket whose launch is in flight is returned, not queued twice.
	 */
	public Launch enqueueAuto(Item item, JsonNode overrides, UUID templateId, JsonNode dod) {
		if (item.ticketRef() == null || item.ticketRef().isBlank()) {
			throw new IllegalArgumentException("every item needs a ticketRef");
		}
		String ref = item.ticketRef().strip().toUpperCase(java.util.Locale.ROOT);
		for (Launch l : launches.pending()) {
			if (l.ticketRef().equals(ref) && !TicketLaunchRepository.FAILED.equals(l.state())) {
				return l;
			}
			if (l.ticketRef().equals(ref)) {
				launches.delete(l.id()); // an earlier failure of this ticket is superseded, as on the board
			}
		}
		Launch launch = launches.insert(ref, item.title(), item.team(), item.servicePaths() == null ? List.of() : item.servicePaths(),
				blank(item.baseBranch()), blank(item.branch()), blank(item.prompt()), blank(item.model()), overrides, templateId,
				TicketLaunchRepository.ORIGIN_AUTO, dod);
		kick();
		return launch;
	}

	public List<Launch> enqueue(List<Item> items, JsonNode overrides, UUID templateId) {
		if (items == null || items.isEmpty()) {
			throw new IllegalArgumentException("nothing to launch");
		}
		// a ticket whose launch is still in flight is not queued twice (a double click, two tabs): its existing launch is returned
		Map<String, Launch> inFlight = new LinkedHashMap<>();
		List<Launch> failed = new ArrayList<>();
		for (Launch l : launches.pending()) {
			if (TicketLaunchRepository.FAILED.equals(l.state())) {
				failed.add(l);
			} else {
				inFlight.putIfAbsent(l.ticketRef(), l);
			}
		}
		List<Launch> out = new ArrayList<>();
		for (Item item : items) {
			if (item.ticketRef() == null || item.ticketRef().isBlank()) {
				throw new IllegalArgumentException("every item needs a ticketRef");
			}
			String ref = item.ticketRef().strip().toUpperCase(java.util.Locale.ROOT);
			if (inFlight.containsKey(ref)) {
				out.add(inFlight.get(ref));
				continue;
			}
			// starting the ticket again supersedes its earlier failures: they would otherwise sit on the board until dismissed by hand
			failed.stream().filter(f -> f.ticketRef().equals(ref)).forEach(f -> launches.delete(f.id()));
			out.add(launches.insert(ref, item.title(), item.team(),
					item.servicePaths() == null ? List.of() : item.servicePaths(), blank(item.baseBranch()), blank(item.branch()), blank(item.prompt()),
					blank(item.model()), overrides, templateId));
		}
		kick();
		return out;
	}

	public Launch retry(UUID id) {
		if (!launches.transition(id, TicketLaunchRepository.FAILED, TicketLaunchRepository.QUEUED, null, null)) {
			throw new IllegalStateException("only a failed launch can be retried");
		}
		kick();
		return launches.get(id);
	}

	public void dismiss(UUID id) {
		Launch l = launches.get(id);
		if (TicketLaunchRepository.IMPORTING.equals(l.state()) || TicketLaunchRepository.STARTING.equals(l.state())) {
			throw new IllegalStateException("the launch is running right now");
		}
		launches.delete(id);
	}

	public List<Launch> pending() {
		return launches.pending();
	}

	public Map<String, List<String>> teamServices() {
		Map<String, List<String>> out = new LinkedHashMap<>();
		settingsStore.get(TEAM_SERVICES_KEY).filter(s -> !s.isBlank()).ifPresent(s -> {
			try {
				mapper.readTree(s).properties().forEach(e -> {
					List<String> paths = new ArrayList<>();
					e.getValue().forEach(p -> paths.add(p.asText()));
					out.put(e.getKey(), paths);
				});
			} catch (RuntimeException e) {
				log.warn("ignoring an unreadable {} setting", TEAM_SERVICES_KEY);
			}
		});
		return out;
	}

	// ------------------------------------------------------------------ the queue

	/** Starts a pass right away on its own virtual thread (the periodic tick is the safety net). */
	public void kick() {
		Thread.ofVirtual().name("ticket-launch").start(this::tick);
	}

	@Scheduled(fixedDelay = 30_000, initialDelay = 20_000)
	public void tick() {
		if (!running.compareAndSet(false, true)) {
			return;
		}
		try {
			recoverOnce();
			for (Launch next : launches.inState(TicketLaunchRepository.QUEUED)) {
				if (!process(next)) {
					break; // no free slot: the rest wait their turn
				}
			}
		} catch (RuntimeException e) {
			log.warn("ticket launch pass failed: {}", e.getMessage());
		} finally {
			running.set(false);
		}
	}

	/** After a restart nothing is in flight: an import is simply redone, a half-started session is not guessed at (Retry). */
	private void recoverOnce() {
		if (recovered) {
			return;
		}
		recovered = true;
		for (Launch l : launches.inState(TicketLaunchRepository.IMPORTING)) {
			launches.transition(l.id(), TicketLaunchRepository.IMPORTING, TicketLaunchRepository.QUEUED, null, null);
		}
		for (Launch l : launches.inState(TicketLaunchRepository.STARTING)) {
			launches.transition(l.id(), TicketLaunchRepository.STARTING, TicketLaunchRepository.FAILED, null,
					"interrupted by a restart while the session was being created — check the dashboard, then Retry or Dismiss");
		}
	}

	/** @return false when the pass should stop (no free session slot) */
	boolean process(Launch launch) {
		if (sessionService.atSessionLimit()) {
			launches.setNote(launch.id(), WAITING_FOR_SLOT);
			return false;
		}
		String hold = autoHold(launch);
		if (hold != null) {
			launches.setNote(launch.id(), hold);
			return true; // this one waits; a board launch behind it may still go
		}
		if (!launches.transition(launch.id(), TicketLaunchRepository.QUEUED, TicketLaunchRepository.IMPORTING, null, null)) {
			return true; // somebody else moved it
		}
		Launch current = launch;
		try {
			if (blank(launch.branch()) == null || blank(launch.prompt()) == null) {
				TicketImportService.TicketImportResult imported = imports.importTicket(launch.ticketRef(), SystemTurnLane.BACKGROUND);
				String model = blank(launch.model()) != null ? launch.model() : imported.recommendedModel();
				launches.fill(launch.id(), blank(launch.branch()) != null ? launch.branch() : imported.branchName(),
						blank(launch.prompt()) != null ? launch.prompt() : imported.prompt(), model);
				current = launches.get(launch.id());
			}
			launches.transition(launch.id(), TicketLaunchRepository.IMPORTING, TicketLaunchRepository.STARTING, null, null);
			SessionEntity session = create(current);
			launches.started(launch.id(), session.id());
			rememberServices(current);
			if (events != null) {
				events.publishEvent(new TicketLaunched(launch.id(), launch.ticketRef(), current.origin(), session.id()));
			}
			log.info("ticket {} launched as session {}", launch.ticketRef(), session.id());
		} catch (RuntimeException e) {
			String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
			String from = launches.find(launch.id()).map(Launch::state).orElse(TicketLaunchRepository.IMPORTING);
			if (e instanceof SessionLimitException) { // lost the race for the last slot: wait, do not fail
				launches.transition(launch.id(), from, TicketLaunchRepository.QUEUED, WAITING_FOR_SLOT, null);
				return false;
			}
			log.warn("ticket {}: launch failed: {}", launch.ticketRef(), message);
			launches.transition(launch.id(), from, TicketLaunchRepository.FAILED, null, message);
		}
		return true;
	}

	/**
	 * Why an auto-origin launch must wait although a session slot is free (proposal 18), or null: it keeps {@code reserveSlots} of the cap free for
	 * interactive work, and at most {@code maxInFlight} auto sessions may be open without a pull request. Board launches are not held.
	 */
	String autoHold(Launch launch) {
		if (!launch.auto() || autoSettings == null) {
			return null;
		}
		var limits = autoSettings.current().limits();
		if (sessionService.liveSessionCount() >= sessionService.maxSessions() - limits.reserveSlots()) {
			return "waiting — auto mode keeps " + limits.reserveSlots() + " session slot(s) free for interactive work";
		}
		if (sessionService.countOpenWithoutPr(launches.autoSessionIds()) >= limits.maxInFlight()) {
			return "waiting — " + limits.maxInFlight() + " auto session(s) are still open without a pull request";
		}
		return null;
	}

	// ------------------------------------------------------------------ creating the session

	SessionEntity create(Launch l) {
		ObjectNode overrides = l.overrides() instanceof ObjectNode o ? o.deepCopy() : mapper.createObjectNode();
		overrides.put("ticketRef", l.ticketRef());
		if (l.dod() != null && !l.dod().isNull() && !l.dod().isEmpty()) {
			overrides.set("dod", l.dod()); // phase 29: carried to session.dod for the reviewers and the PR body
		}
		if (blank(l.model()) != null && blank(overrides.path("model").asText(null)) == null) {
			overrides.put("model", l.model());
		}
		if (l.servicePaths().size() == 1) {
			return createDevelopment(l, overrides);
		}
		return createAggregate(l, overrides);
	}

	private SessionEntity createDevelopment(Launch l, ObjectNode overrides) {
		Path service = Path.of(l.servicePaths().get(0)).toAbsolutePath().normalize();
		Path repo = worktrees.repoRootOf(service).orElseThrow(() -> new IllegalArgumentException("not a git service: " + service));
		String base = blank(l.baseBranch()) != null ? l.baseBranch() : worktrees.defaultBranch(repo);
		overrides.put("kickoffPrompt", l.prompt());
		overrides.remove(CHILD_PERMISSION_KEY); // only meaningful for an aggregate's children
		return sessionService.create(new SessionService.CreateOptions(sessionName(l), l.branch(), base, repo.toString(), l.templateId(), overrides, null, false)
				.withServicePath(service.toString()));
	}

	/**
	 * Several services (or "let the aggregate decide"): an aggregate on Claude plans one child per service. The shared config becomes the
	 * children's (a Codex last-session config keeps its provider/model for them); the aggregate itself runs on Claude's default model.
	 */
	private SessionEntity createAggregate(Launch l, ObjectNode overrides) {
		ObjectNode childConfig = mapper.createObjectNode();
		for (String key : CHILD_KEYS) {
			if (overrides.hasNonNull(key)) {
				childConfig.set(key, overrides.get(key));
			}
		}
		// the children's permissions are chosen explicitly (the aggregate itself can never bypass); bypass unless the launch says otherwise
		String childPermission = blank(overrides.path(CHILD_PERMISSION_KEY).asText(null));
		childConfig.put("permissionMode", childPermission != null ? childPermission : DEFAULT_CHILD_PERMISSION);
		overrides.remove(CHILD_PERMISSION_KEY);
		if (l.templateId() != null) {
			childConfig.put("templateId", l.templateId().toString());
		}
		String provider = overrides.path("provider").asText("claude");
		if (!"claude".equals(provider)) {
			// the aggregate itself must be Claude; the other provider's model and effort scale stay with the children (childConfig)
			overrides.put("provider", "claude");
			overrides.remove(List.of("model", "effort"));
		}
		if ("bypassPermissions".equals(overrides.path("permissionMode").asText())) {
			overrides.put("permissionMode", "default"); // an aggregate cannot bypass permissions; its children keep the choice
		}
		overrides.set("childConfig", childConfig);
		if (blank(overrides.path("ecosystemPath").asText(null)) == null) {
			String ecosystem = blank(settings.current().ecosystemRoot()) != null ? settings.current().ecosystemRoot() : commonParent(l.servicePaths());
			if (ecosystem != null) {
				overrides.put("ecosystemPath", ecosystem);
			}
		}
		StringBuilder prompt = new StringBuilder(l.prompt());
		if (l.servicePaths().isEmpty()) {
			prompt.append("\n\nWhich services this ticket touches is for you to decide: use list_services, then plan the work with plan_children.");
		} else {
			prompt.append("\n\nThe services involved: ").append(String.join(", ", l.servicePaths())).append(". Plan one task per service with plan_children.");
		}
		prompt.append(" Use the branch name `").append(l.branch()).append("` for every child.");
		overrides.put("kickoffPrompt", prompt.toString());
		overrides.remove("tools");
		return sessionService.create(new SessionService.CreateOptions(sessionName(l), "(aggregate)", "(aggregate)", null, null, overrides, null, false)
				.withSessionType("aggregate"));
	}

	static final int NAME_SLUG_MAX = 40;

	private static String sessionName(Launch l) {
		return sessionName(l.ticketRef(), l.title(), l.branch());
	}

	/**
	 * "ENG-123 fix login redirect": the ticket id plus the start of its title (or, with no title, of the branch slug), so
	 * sessions started from the board can be told apart. Cut at a word boundary; just the id when there is nothing to add.
	 */
	static String sessionName(String ref, String title, String branch) {
		String slug = title == null ? "" : title.strip();
		if (slug.isEmpty() && branch != null) {
			String b = branch.strip();
			int at = b.toUpperCase(java.util.Locale.ROOT).indexOf(ref.toUpperCase(java.util.Locale.ROOT));
			slug = (at >= 0 ? b.substring(at + ref.length()) : b.substring(b.lastIndexOf('/') + 1)).replaceAll("[-_/]+", " ");
		}
		slug = slug.replaceAll("\\s+", " ").strip();
		if (slug.length() > NAME_SLUG_MAX) {
			int space = slug.lastIndexOf(' ', NAME_SLUG_MAX);
			slug = slug.substring(0, space > 0 ? space : NAME_SLUG_MAX).strip();
		}
		return slug.isEmpty() ? ref : ref + " " + slug;
	}

	/** With no ecosystem root configured, the folder that holds every chosen service is the natural one; null when there are none to go by. */
	static String commonParent(List<String> servicePaths) {
		Path common = null;
		for (String p : servicePaths) {
			Path parent = Path.of(p).toAbsolutePath().normalize().getParent();
			while (common != null && parent != null && !parent.startsWith(common)) {
				common = common.getParent();
			}
			common = common == null ? parent : common;
		}
		return common == null ? null : common.toString();
	}

	/** The team's last-used services seed the next launch for the same team (the picker pre-ticks them). */
	private void rememberServices(Launch l) {
		if (blank(l.team()) == null || l.servicePaths().isEmpty()) {
			return;
		}
		try {
			ObjectNode all = mapper.createObjectNode();
			teamServices().forEach((team, paths) -> {
				ArrayNode a = all.putArray(team);
				paths.forEach(a::add);
			});
			ArrayNode mine = all.putArray(l.team());
			l.servicePaths().forEach(mine::add);
			settingsStore.set(TEAM_SERVICES_KEY, all.toString());
		} catch (RuntimeException e) {
			log.warn("could not remember the services for team {}: {}", l.team(), e.getMessage());
		}
	}

	private static String blank(String s) {
		return s == null || s.isBlank() ? null : s.strip();
	}
}
