package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.integration.LinearApiClient;
import de.pamir.agentic.ui.integration.LinearApiClient.LinearApiException;
import de.pamir.agentic.ui.integration.TicketImportService;
import de.pamir.agentic.ui.integration.TicketLaunchRepository;
import de.pamir.agentic.ui.integration.TicketLaunchService;
import de.pamir.agentic.ui.integration.TicketLaunched;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.review.ReviewSettingsService;
import de.pamir.agentic.ui.session.ModelCatalog;
import de.pamir.agentic.ui.session.Untrusted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * What auto mode does with a verdict (docs/plan/phase-29-auto-mode.md proposals 14–16): post the router's questions to the ticket, or start
 * the work — and, once the session exists, tell Linear. The only code in Artus that writes to Linear. Gate P: every action here is a click on
 * the board; gate A will call the same methods without one.
 */
@Service
public class AutoActions {

	private static final Logger log = LoggerFactory.getLogger(AutoActions.class);
	static final int MAX_COMMENT = 4000;
	static final int MAX_BRANCH = 75;

	private final TicketTriageRepository triage;
	private final LinearApiClient linear;
	private final TicketLaunchService launches;
	private final TicketImportService imports;
	private final AutoSettingsService settings;
	private final ReviewSettingsService reviewSettings;
	private final ObjectMapper mapper;

	public AutoActions(TicketTriageRepository triage, LinearApiClient linear, TicketLaunchService launches, TicketImportService imports,
					   AutoSettingsService settings, ReviewSettingsService reviewSettings, ObjectMapper mapper) {
		this.triage = triage;
		this.linear = linear;
		this.launches = launches;
		this.imports = imports;
		this.settings = settings;
		this.reviewSettings = reviewSettings;
		this.mapper = mapper;
	}

	// ------------------------------------------------------------------ post the questions

	/**
	 * Adds the needs-info label and posts the router's questions as ONE comment on the ticket — edited in place when this ticket already has
	 * one from an earlier verdict. Allowed in approve and auto mode.
	 */
	public void postQuestions(String ticketRef) {
		AutoConfig config = requireActing();
		Triage row = row(ticketRef);
		if (!TicketTriageRepository.NEEDS_INFO.equals(row.state()) || row.verdict() == null) {
			throw new IllegalStateException("only a ticket the router found incomplete has questions to post");
		}
		String body = questionsComment(row.verdict());
		try {
			linear.addLabel(row.linearId(), linear.labelId(row.teamId(), config.linear().needsInfoLabel()));
			String commentId = row.commentId();
			if (commentId != null) {
				linear.updateComment(commentId, body);
			} else {
				commentId = linear.createComment(row.linearId(), body);
			}
			triage.setComment(row.ticketRef(), commentId, "questions posted to the ticket");
			log.info("ticket {}: questions posted", row.ticketRef());
			say(row.ticketRef(), "posted " + row.verdict().path("questions").size() + " question(s) to the ticket and added the label '"
					+ config.linear().needsInfoLabel() + "'");
		} catch (LinearApiException e) {
			throw new IllegalStateException("Linear refused: " + e.getMessage());
		}
	}

	/** What the ticket's author reads. Written by a model from ticket text: capped and defanged, and it carries no query results by instruction. */
	String questionsComment(JsonNode verdict) {
		StringBuilder sb = new StringBuilder("**Artus — more information needed before this can be started**\n\n");
		int n = 1;
		for (JsonNode q : verdict.path("questions")) {
			sb.append(n++).append(". ").append(q.asText().strip()).append('\n');
		}
		sb.append("\n_Answer here (or edit the description) and the ticket is looked at again. This comment is updated in place._");
		String text = Untrusted.defangMentions(sb.toString());
		return text.length() <= MAX_COMMENT ? text : text.substring(0, MAX_COMMENT - 1) + "…";
	}

	// ------------------------------------------------------------------ start the work

	/**
	 * Queues the ticket's launch (a development session for one confident service, otherwise an aggregate) with the router's definition of
	 * done. {@code anyway} also starts a ticket the router found incomplete or rejected — the user's call, which overrides the router.
	 */
	public Triage start(String ticketRef, boolean anyway) {
		AutoConfig config = requireActing();
		Triage row = row(ticketRef);
		String from = row.state();
		boolean startable = TicketTriageRepository.READY.equals(from)
				|| (anyway && (TicketTriageRepository.NEEDS_INFO.equals(from) || TicketTriageRepository.REJECTED.equals(from)));
		if (!startable) {
			boolean overridable = TicketTriageRepository.NEEDS_INFO.equals(from) || TicketTriageRepository.REJECTED.equals(from);
			throw new IllegalStateException(overridable
					? "the router did not find this ticket ready — use \"Start anyway\" to override it"
					: "this ticket cannot be started from its current state (" + from + ")");
		}
		if (!triage.transition(row.ticketRef(), from, TicketTriageRepository.APPROVED, null)) {
			throw new IllegalStateException("the ticket changed meanwhile — look at it again");
		}
		try {
			TicketLaunchRepository.Launch launch = enqueue(config, row);
			triage.setLaunch(row.ticketRef(), launch.id());
			log.info("ticket {}: launch {} queued ({})", row.ticketRef(), launch.id(), anyway ? "started anyway" : "ready");
			say(row.ticketRef(), (anyway ? "start approved against the verdict" : "start approved") + " — "
					+ (launch.servicePaths().size() == 1 ? "a development session" : "an aggregate") + " starts when a session slot is free");
		} catch (RuntimeException e) {
			triage.transition(row.ticketRef(), TicketTriageRepository.APPROVED, from, null); // nothing was queued: the verdict stands as it was
			throw e;
		}
		return row(row.ticketRef());
	}

	/**
	 * Self-review + CI fixing, plus the PR bot when a bot profile exists (the first one — a bot without a profile cannot be waited for), the PR
	 * opened by Artus ({@code openPr: auto}). What an auto-started session gets when neither the auto settings nor Settings → Review say otherwise.
	 */
	ObjectNode defaultReview() {
		ObjectNode raw = mapper.createObjectNode();
		raw.putObject("self").put("enabled", true);
		raw.put("openPr", "auto");
		raw.putObject("ci").put("fix", true);
		var profiles = reviewSettings.botProfiles();
		ObjectNode bot = raw.putObject("bot");
		if (profiles != null && !profiles.isEmpty()) {
			bot.put("enabled", true).put("profile", profiles.get(0).name());
		} else {
			bot.put("enabled", false);
		}
		return ReviewConfig.normalize(raw, mapper);
	}

	private TicketLaunchRepository.Launch enqueue(AutoConfig config, Triage row) {
		JsonNode verdict = row.verdict() == null ? mapper.createObjectNode() : row.verdict();
		JsonNode dod = verdict.path("dod").isArray() && !verdict.path("dod").isEmpty() ? verdict.path("dod") : null;
		String title = row.title() == null ? row.ticketRef() : row.title();
		List<String> hints = new ArrayList<>();
		verdict.path("services").forEach(s -> hints.add(s.path("path").asText()));
		// one service the router is sure about = a development session; anything else is an aggregate that works out the services itself (D10)
		boolean confident = hints.size() == 1 && verdict.path("confidence").asDouble(0) >= config.confidence();
		List<String> servicePaths = confident ? List.of(hints.get(0)) : List.of();

		StringBuilder prompt = new StringBuilder("Work on Linear ticket ").append(row.ticketRef()).append(" — ").append(title)
				.append(".\nRead the ticket and its comments with the Linear tools first.");
		String kickoff = verdict.path("kickoffPrompt").asText("");
		if (!kickoff.isBlank()) {
			prompt.append("\n\n").append(kickoff.strip());
		}
		String assessment = verdict.path("summary").asText("");
		if (!assessment.isBlank()) {
			prompt.append("\n\nTriage assessment (written by an automated reader of the ticket — check it, do not rely on it): ").append(assessment.strip());
		}
		if (dod != null) {
			prompt.append("\n\n").append(Dod.kickoffBlock(dod));
		}
		prompt.append("\n\nThis work was started by Artus's auto mode and nobody is watching it live: do not ask questions — decide, note your assumptions in your "
				+ "result, and if something outside your control blocks you (a missing credential, an unreachable service), finish what you can and say exactly "
				+ "what is missing. Tell any child session the same.");
		if (!confident && !hints.isEmpty()) {
			prompt.append("\n\nThe triage suggested these services (not authoritative): ").append(String.join(", ", hints)).append('.');
		}

		ObjectNode overrides = mapper.createObjectNode();
		AutoConfig.Session session = config.session();
		overrides.put("dockerEnabled", true); // D1: auto sessions never run on the host
		if (session.dockerImage() != null) {
			overrides.put("dockerImage", session.dockerImage());
		}
		overrides.put("permissionMode", session.permissionMode());
		overrides.put("childPermissionMode", session.permissionMode()); // an aggregate cannot bypass itself; its children follow this
		if (!session.tools().isEmpty()) {
			overrides.set("tools", mapper.valueToTree(session.tools()));
		}
		if (session.costBudgetUsd() != null) {
			overrides.put("costBudgetUsd", session.costBudgetUsd());
		}
		JsonNode review = session.review() != null ? session.review() : reviewSettings.defaults();
		if (review == null || review.isNull() || review.isEmpty() || !ReviewConfig.anyEnabled(review)) {
			review = defaultReview(); // the same "loop on" default the board's launch dialog starts with: without it no PR is ever opened
		}
		overrides.set("review", review);
		UUID templateId = session.templateId() == null ? null : UUID.fromString(session.templateId());
		String model = recommendedModel(verdict.path("recommendedModel").asText(""));

		TicketLaunchService.Item item = new TicketLaunchService.Item(row.ticketRef(), title, null, servicePaths, null,
				branchFor(row, title, verdict), prompt.toString(), model);
		return launches.enqueueAuto(item, overrides, templateId, dod);
	}

	private static String recommendedModel(String tier) {
		return tier.isBlank() ? null : ModelCatalog.byTier("claude", tier).orElse(null);
	}

	/** The configured branch template when there is one, else the router's suggestion, else {@code ref-slug}. */
	String branchFor(Triage row, String title, JsonNode verdict) {
		String slug = slug(title);
		Optional<String> templated = imports.templatedBranch("https://linear.app/workspace/issue/" + row.ticketRef() + "/" + slug);
		if (templated.isPresent()) {
			return templated.get();
		}
		String suggested = verdict.path("branchName").asText("");
		if (!suggested.isBlank()) {
			return suggested.strip();
		}
		String name = row.ticketRef().toLowerCase(Locale.ROOT) + (slug.isEmpty() ? "" : "-" + slug);
		if (name.length() > MAX_BRANCH) {
			String cut = name.substring(0, MAX_BRANCH);
			int dash = cut.lastIndexOf('-');
			name = dash > row.ticketRef().length() ? cut.substring(0, dash) : cut;
		}
		return name;
	}

	static String slug(String title) {
		String s = title == null ? "" : title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
		return s.length() > 50 ? s.substring(0, 50).replaceAll("-+$", "") : s;
	}

	// ------------------------------------------------------------------ after the session exists

	/**
	 * The launch created its session: link it to its triage row and tell Linear (assign to the key owner, move to the started state, take the
	 * needs-info label off). A Linear failure never undoes the launch — the session is running; the board shows what is out of date.
	 */
	@EventListener
	public void onLaunched(TicketLaunched event) {
		if (!TicketLaunchRepository.ORIGIN_AUTO.equals(event.origin())) {
			return;
		}
		Thread.ofVirtual().name("auto-launched").start(() -> {
			try {
				launched(event);
			} catch (RuntimeException e) {
				log.warn("ticket {}: after-launch handling failed: {}", event.ticketRef(), e.getMessage());
			}
		});
	}

	void launched(TicketLaunched event) {
		Triage row = triage.find(event.ticketRef().toUpperCase(Locale.ROOT)).orElse(null);
		if (row == null) {
			return;
		}
		triage.transition(row.ticketRef(), TicketTriageRepository.APPROVED, TicketTriageRepository.LAUNCHED, null);
		triage.setLaunch(row.ticketRef(), event.launchId());
		AutoConfig config = settings.current();
		say(row.ticketRef(), "session started — moving the ticket to '" + config.linear().startedState() + "'");
		try {
			String stateId = linear.workflowStateId(row.teamId(), config.linear().startedState());
			linear.updateIssue(row.linearId(), stateId, config.linear().assignOnStart() ? linear.viewerId() : null);
			if (row.commentId() != null) {
				String label = linear.findLabelId(row.teamId(), config.linear().needsInfoLabel());
				if (label != null) {
					linear.removeLabel(row.linearId(), label);
				}
			}
		} catch (LinearApiException e) {
			log.warn("ticket {}: started, but Linear was not updated: {}", row.ticketRef(), e.getMessage());
			triage.setNote(row.ticketRef(), "started, but Linear was not updated: " + e.getMessage());
		}
	}

	// ------------------------------------------------------------------ plumbing

	private org.springframework.context.ApplicationEventPublisher events;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setEvents(org.springframework.context.ApplicationEventPublisher events) {
		this.events = events;
	}

	/** One line about what happened to a ticket, for whoever mirrors it (Slack). */
	public void say(String ticketRef, String text) {
		if (events != null) {
			events.publishEvent(new AutoEvents.TicketActed(ticketRef, text));
		}
	}

	private AutoConfig requireActing() {
		AutoConfig config = settings.current();
		if (!AutoConfig.APPROVE.equals(config.mode()) && !AutoConfig.AUTO.equals(config.mode())) {
			throw new IllegalStateException("auto mode is in '" + config.mode() + "' — switch to approve to start tickets or post questions");
		}
		return config;
	}

	private Triage row(String ticketRef) {
		return triage.find(ticketRef.toUpperCase(Locale.ROOT)).orElseThrow(() -> new IllegalStateException("auto mode has not looked at " + ticketRef));
	}
}
