package de.pamir.agentic.ui.auto;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The {@code auto.config} setting (docs/plan/phase-29-auto-mode.md proposal 10): which Linear tickets auto mode looks at, how the router
 * judges them, what it may start and how much it may spend. Everything here is plain data; the checks that need other services (Docker
 * usable, tool names in the catalog, the review block, the Linear key) live in {@link AutoSettingsService}.
 */
public record AutoConfig(
		String mode,
		List<Filter> filters,
		int pollMinutes,
		String rubric,
		double confidence,
		Router router,
		Session session,
		Linear linear,
		Limits limits
) {

	public static final String OFF = "off";
	public static final String SHADOW = "shadow";
	public static final String APPROVE = "approve";
	public static final String AUTO = "auto";
	static final Set<String> MODES = Set.of(OFF, SHADOW, APPROVE, AUTO);
	static final Set<String> STATE_TYPES = Set.of("triage", "backlog", "unstarted", "started");
	static final Set<String> TIERS = Set.of("cheap", "standard", "premium");
	public static final int MIN_POLL_MINUTES = 5;

	static final String RUBRIC_V1 = """
			A ticket is READY when a developer who has never seen it could start work from it alone. Check:
			1. Problem — what is wrong or missing, and for whom. A one-line title with no context is not enough.
			2. Expected outcome — what must be true when the work is done, concretely enough to verify.
			3. Scope — what is in and what is explicitly out; no open design question that changes the result.
			4. How to check it — tests, a query, a log line, a screen: something a reviewer can run or read.
			Verify claims against reality instead of trusting them: the code in the ecosystem (does the thing the ticket names exist?) and,
			when the tools are available, the data (error rates, affected entities, when it started).
			NOT knowing which services are involved is NOT a reason to ask for more information — the next stage works that out.
			Ask for more information (needs_info) only when a missing answer would change WHAT is built; ask specific questions, at most five.
			Reject (rejected) tickets that are not code work, duplicate another ticket, or are clearly out of scope.""";

	public static final String DEFAULT_RUBRIC = """
			A ticket is READY when a developer who has never seen it could start work from it alone. Check:
			1. Problem — what is wrong or missing, and for whom. A one-line title with no context is not enough.
			2. Expected outcome — what must be true when the work is done, concretely enough to verify.
			3. Scope — what is in and what is explicitly out; no open design question that changes the result.
			4. How to check it — tests, a query, a log line, a screen: something a reviewer can run or read.
			Verify claims against reality instead of trusting them: the code in the ecosystem (does the thing the ticket names exist?) and,
			when the tools are available, the data (error rates, affected entities, when it started).
			INVESTIGATION tickets ("look into X", "find out why Y", "count Z", "check whether W") are real work, not rejections: the deliverable is a
			written finding instead of a change. Such a ticket is READY when the question is specific enough to answer; its definition of done is the
			questions to answer and where the answer goes (a comment on the ticket, unless it says otherwise), and its checks are what a reader can
			verify in that answer (a number, a query, the files it came from). It needs more information only when the question itself is unclear.
			NOT knowing which services are involved is NOT a reason to ask for more information — the next stage works that out.
			Ask for more information (needs_info) only when a missing answer would change WHAT is built or answered; ask specific questions, at most five.
			Reject (rejected) tickets that need neither code, nor an investigation, nor data (pure admin, a meeting, a decision to be made by people),
			that duplicate another ticket, or that are clearly out of scope.""";

	/** Earlier shipped defaults: a stored copy of one of these is "the default", so a better default reaches installs that never edited it. */
	static final java.util.List<String> LEGACY_RUBRICS = java.util.List.of(RUBRIC_V1);

	/** One Linear selection: tickets of {@code team}/{@code project} carrying every label, in one of the workflow {@code states} (types). */
	public record Filter(String team, String project, List<String> labels, List<String> states) {
	}

	/** The routing session: model tier (cheap/standard/premium) or a concrete model name, effort, and the catalog tools it may use. */
	public record Router(String model, String effort, List<String> tools) {
	}

	/** What a launched session starts with. {@code review} is a {@code ReviewConfig} block (null = none); {@code templateId} optional. */
	public record Session(String templateId, List<String> tools, JsonNode review, String dockerImage, Double costBudgetUsd, String permissionMode) {
	}

	/** What auto mode may write to Linear. State names are workflow state <em>types</em>, resolved per team. */
	public record Linear(String needsInfoLabel, boolean assignOnStart, String startedState, String prOpenedState) {
	}

	/** Capacity and spend: see proposal 18. */
	public record Limits(int maxInFlight, double dailyBudgetUsd, int reserveSlots, int queueLimit, Integer maxRouters) {

		public Limits(int maxInFlight, double dailyBudgetUsd, int reserveSlots, int queueLimit) {
			this(maxInFlight, dailyBudgetUsd, reserveSlots, queueLimit, null);
		}

		/** Routers at once; configs saved before this existed (null) used {@code maxInFlight} for it. */
		public int routers() {
			return maxRouters == null ? maxInFlight : maxRouters;
		}
	}

	public static AutoConfig defaults() {
		return new AutoConfig(OFF, List.of(), 10, DEFAULT_RUBRIC, 0.75,
				new Router("standard", "high", List.of()),
				new Session(null, List.of(), null, null, 15.0, "bypassPermissions"),
				new Linear("needs-info", true, "started", null),
				new Limits(2, 60.0, 1, 3, 1));
	}

	public boolean enabled() {
		return !OFF.equals(mode);
	}

	/**
	 * Fills what is missing with the defaults and rejects what cannot be right (400 with the reason). Pure: no I/O, so a hand-edited
	 * setting row can be read through it too.
	 */
	public AutoConfig validated() {
		AutoConfig d = defaults();
		String m = mode == null || mode.isBlank() ? OFF : mode.strip().toLowerCase(Locale.ROOT);
		if (!MODES.contains(m)) {
			throw new IllegalArgumentException("mode must be one of off, shadow, approve, auto — not '" + mode + "'");
		}
		List<Filter> fs = new ArrayList<>();
		for (Filter f : filters == null ? List.<Filter>of() : filters) {
			fs.add(validFilter(f));
		}
		if (!OFF.equals(m) && fs.isEmpty()) {
			throw new IllegalArgumentException("auto mode needs at least one filter (team or project, plus a label)");
		}
		if (pollMinutes < MIN_POLL_MINUTES) {
			throw new IllegalArgumentException("pollMinutes must be at least " + MIN_POLL_MINUTES);
		}
		if (!(confidence >= 0.0 && confidence <= 1.0)) {
			throw new IllegalArgumentException("confidence must be between 0 and 1");
		}
		Router r = router == null ? d.router() : router;
		String effort = blankToNull(r.effort());
		Router router2 = new Router(blankToNull(r.model()) == null ? d.router().model() : r.model().strip(), effort == null ? d.router().effort() : effort,
				names(r.tools(), "router.tools"));
		Session s = session == null ? d.session() : session;
		String permission = blankToNull(s.permissionMode()) == null ? d.session().permissionMode() : s.permissionMode().strip();
		if (!Set.of("default", "acceptEdits", "bypassPermissions").contains(permission)) {
			throw new IllegalArgumentException("session.permissionMode must be default, acceptEdits or bypassPermissions");
		}
		if (s.costBudgetUsd() != null && s.costBudgetUsd() <= 0) {
			throw new IllegalArgumentException("session.costBudgetUsd must be positive (or empty for no limit)");
		}
		Session session2 = new Session(blankToNull(s.templateId()), names(s.tools(), "session.tools"),
				s.review() == null || s.review().isNull() ? null : s.review(), blankToNull(s.dockerImage()), s.costBudgetUsd(), permission);
		Linear l = linear == null ? d.linear() : linear;
		String label = blankToNull(l.needsInfoLabel());
		String started = blankToNull(l.startedState()) == null ? d.linear().startedState() : l.startedState().strip().toLowerCase(Locale.ROOT);
		String opened = blankToNull(l.prOpenedState()) == null ? null : l.prOpenedState().strip().toLowerCase(Locale.ROOT);
		for (String type : new String[] {started, opened}) {
			if (type != null && !Set.of("started", "unstarted", "backlog", "triage").contains(type)) {
				throw new IllegalArgumentException("linear state types must be started, unstarted, backlog or triage — not '" + type + "'");
			}
		}
		Linear linear2 = new Linear(label == null ? d.linear().needsInfoLabel() : label, l.assignOnStart(), started, opened);
		Limits li = limits == null ? d.limits() : limits;
		if (li.maxInFlight() < 1 || li.reserveSlots() < 0 || li.queueLimit() < 0 || li.dailyBudgetUsd() <= 0 || li.routers() < 1) {
			throw new IllegalArgumentException("limits: maxInFlight >= 1, maxRouters >= 1, reserveSlots >= 0, queueLimit >= 0, dailyBudgetUsd > 0");
		}
		li = new Limits(li.maxInFlight(), li.dailyBudgetUsd(), li.reserveSlots(), li.queueLimit(), li.routers());
		return new AutoConfig(m, List.copyOf(fs), pollMinutes, effectiveRubric(rubric), confidence, router2,
				session2, linear2, li);
	}

	/** Blank, or a copy of an earlier shipped default, means "the default": it follows improvements to it. */
	static String effectiveRubric(String stored) {
		String text = blankToNull(stored);
		return text == null || LEGACY_RUBRICS.contains(text) ? DEFAULT_RUBRIC : text;
	}

	/** The same config with {@code rubric} replaced (what is persisted: a rubric equal to the default is stored blank). */
	AutoConfig withRubric(String rubric) {
		return new AutoConfig(mode, filters, pollMinutes, rubric, confidence, router, session, linear, limits);
	}

	private static Filter validFilter(Filter f) {
		if (f == null) {
			throw new IllegalArgumentException("a filter is empty");
		}
		String team = blankToNull(f.team());
		String project = blankToNull(f.project());
		List<String> labels = new ArrayList<>();
		for (String label : f.labels() == null ? List.<String>of() : f.labels()) {
			if (blankToNull(label) != null) {
				labels.add(label.strip());
			}
		}
		if (team == null && project == null) {
			throw new IllegalArgumentException("a filter needs a team or a project");
		}
		if (labels.isEmpty()) {
			// the label is the human act that hands a ticket to Artus (decision 3): a filter without one would take every ticket
			throw new IllegalArgumentException("a filter needs at least one label — adding it is what hands a ticket to Artus");
		}
		List<String> states = new ArrayList<>();
		for (String state : f.states() == null || f.states().isEmpty() ? List.of("unstarted", "backlog") : f.states()) {
			String type = state == null ? "" : state.strip().toLowerCase(Locale.ROOT);
			if (!STATE_TYPES.contains(type)) {
				throw new IllegalArgumentException("filter states are workflow state types (triage, backlog, unstarted, started) — not '" + state + "'");
			}
			states.add(type);
		}
		return new Filter(team, project, List.copyOf(labels), List.copyOf(states));
	}

	private static List<String> names(List<String> in, String what) {
		List<String> out = new ArrayList<>();
		for (String n : in == null ? List.<String>of() : in) {
			if (n == null || n.isBlank()) {
				throw new IllegalArgumentException(what + " contains an empty name");
			}
			if (!out.contains(n.strip())) {
				out.add(n.strip());
			}
		}
		return List.copyOf(out);
	}

	private static String blankToNull(String s) {
		return s == null || s.isBlank() ? null : s.strip();
	}
}
