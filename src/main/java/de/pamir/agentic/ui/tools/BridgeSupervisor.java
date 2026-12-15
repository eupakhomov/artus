package de.pamir.agentic.ui.tools;

import de.pamir.agentic.ui.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the host process behind every catalog entry that has a {@link BridgeSpec} (docs/plan/phase-29-auto-mode.md, "Managed
 * bridges", proposals 26–31): starts it, probes it with the MCP handshake, restarts it with backoff, stops it with the backend.
 * It is a plain loopback HTTP server of the user's own choosing (mcp-proxy, mcp-remote, …) — nothing about a particular tool is
 * built in. The process gets only {@code PATH}/{@code HOME}-class variables plus the entry's own {@code env}, never the backend's
 * full environment (so no {@code ARTUS_TOKEN}, no Linear key).
 */
@Component
public class BridgeSupervisor implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(BridgeSupervisor.class);

	public enum State { STOPPED, STARTING, RUNNING, NEEDS_SIGN_IN, FAILED }

	public record Status(String name, State state, Long pid, Integer port, String url, String signInUrl, Instant lastProbeAt,
						 String error, List<String> lastLines) {
	}

	/** One MCP handshake against {@code url}; replaceable in tests. */
	public interface Probe {
		McpProbe.Result probe(String url);
	}

	static final int MAX_FAILURES = 5;
	static final Duration HEALTHY_RESET = Duration.ofMinutes(5);
	private static final Pattern DEFAULT_SIGN_IN = Pattern.compile("https://\\S*authori[sz]e\\S*");
	private static final List<String> BASE_ENV = List.of("PATH", "HOME", "USER", "LOGNAME", "LANG", "LC_ALL", "TMPDIR", "SHELL");
	private static final int LINES = 40;

	private final Supplier<List<ToolEntry>> catalog;
	private final Function<String, String> env;
	private final Map<String, String> baseEnv;
	private final ObjectMapper mapper;
	private final Path dir;
	private final Probe probe;
	private final Duration startTimeout;
	/** How long a failing probe must have lasted after an authorisation URL appeared before it counts as "needs sign-in" (mcp-remote prints the URL on every run, even with a valid cached token). */
	private final Duration signInGrace;
	private final Map<String, Bridge> bridges = new ConcurrentHashMap<>();
	private volatile boolean running;

	@Autowired
	public BridgeSupervisor(ToolCatalogService catalog, ObjectMapper mapper, AppProperties props) {
		this(catalog::entries, catalog.env(), System.getenv(), mapper, Path.of(props.logDir(), "bridge"),
				url -> new McpProbe(mapper, Duration.ofSeconds(10)).probe(mapper.createObjectNode().put("type", "http").put("url", url)),
				Duration.ofSeconds(90), Duration.ofSeconds(20));
	}

	BridgeSupervisor(Supplier<List<ToolEntry>> catalog, Function<String, String> env, Map<String, String> baseEnv, ObjectMapper mapper, Path dir,
					 Probe probe, Duration startTimeout, Duration signInGrace) {
		this.signInGrace = signInGrace;
		this.catalog = catalog;
		this.env = env;
		this.baseEnv = baseEnv;
		this.mapper = mapper;
		this.dir = dir;
		this.probe = probe;
		this.startTimeout = startTimeout;
	}

	/** Mutable runtime state of one bridge; every change happens under {@code synchronized (this)}. */
	private static final class Bridge {
		final String name;
		Process process;
		int port;
		State state = State.STOPPED;
		int failures;
		Instant startedAt;
		Instant nextStartAt = Instant.EPOCH;
		Instant lastProbeAt;
		String signInUrl;
		Instant signInSeenAt;
		String error;
		final Deque<String> lines = new ArrayDeque<>();

		Bridge(String name) {
			this.name = name;
		}
	}

	// ------------------------------------------------------------------ public API

	/** The entries that have a bridge. */
	private Optional<ToolEntry> entry(String name) {
		return catalog.get().stream().filter(e -> e.name().equals(name) && e.bridge() != null).findFirst();
	}

	/**
	 * Makes sure the bridge of {@code entry} is serving and returns its url ({@code {port}} replaced). Starts it when stopped and
	 * waits until the MCP handshake passes; throws {@link IllegalStateException} with the reason when it fails, needs a sign-in,
	 * or does not come up within the start timeout.
	 */
	public String ensure(ToolEntry entry) {
		if (entry.bridge() == null) {
			return entry.server().path("url").asText();
		}
		Bridge b = bridges.computeIfAbsent(entry.name(), Bridge::new);
		synchronized (b) {
			if (b.state == State.FAILED) {
				throw new IllegalStateException("tool '" + entry.name() + "': its bridge failed (" + b.error + ") — restart it in Settings → Tools");
			}
			if (!alive(b)) {
				start(entry, b);
			}
		}
		long deadline = System.nanoTime() + startTimeout.toNanos();
		while (true) {
			String url = urlOf(entry, b);
			synchronized (b) {
				if (b.state == State.FAILED) {
					throw new IllegalStateException("tool '" + entry.name() + "': its bridge failed (" + b.error + ")");
				}
				if (b.state == State.RUNNING) {
					return url;
				}
			}
			if (!alive(b)) {
				synchronized (b) {
					if (b.process != null) { // it ran and died (a start that failed outright has no process and already says why)
						fail(b, "the bridge process exited" + tail(b));
					}
					throw new IllegalStateException("tool '" + entry.name() + "': " + b.error);
				}
			}
			McpProbe.Result r = probe.probe(url);
			synchronized (b) {
				b.lastProbeAt = Instant.now();
				if (r.ok()) {
					b.state = State.RUNNING;
					b.error = null;
					return url;
				}
				if (signInPending(b)) {
					b.state = State.NEEDS_SIGN_IN;
					throw new IllegalStateException("tool '" + entry.name() + "' needs a sign-in: open " + b.signInUrl);
				}
			}
			if (System.nanoTime() > deadline) {
				throw new IllegalStateException("tool '" + entry.name() + "': its bridge did not answer within " + startTimeout.toSeconds() + " s"
						+ (r.error() == null ? "" : " (" + r.error() + ")") + tail(b));
			}
			sleep(1000);
		}
	}

	public List<Status> status() {
		List<Status> out = new ArrayList<>();
		for (ToolEntry e : catalog.get()) {
			if (e.bridge() == null) {
				continue;
			}
			Bridge b = bridges.get(e.name());
			if (b == null) {
				out.add(new Status(e.name(), State.STOPPED, null, null, null, null, null, null, List.of()));
				continue;
			}
			synchronized (b) {
				out.add(new Status(e.name(), b.state, b.process != null && b.process.isAlive() ? b.process.pid() : null, b.port == 0 ? null : b.port,
						b.port == 0 ? null : urlOf(e, b), b.signInUrl, b.lastProbeAt, b.error, List.copyOf(b.lines)));
			}
		}
		return out;
	}

	public Optional<Status> status(String name) {
		return status().stream().filter(s -> s.name().equals(name)).findFirst();
	}

	/** Stops and starts it again, clearing a {@code FAILED} state; does not wait for it to come up. */
	public void restart(String name) {
		ToolEntry e = entry(name).orElseThrow(() -> new IllegalArgumentException("no bridge entry '" + name + "'"));
		Bridge b = bridges.computeIfAbsent(name, Bridge::new);
		synchronized (b) {
			kill(b);
			b.failures = 0;
			b.nextStartAt = Instant.EPOCH;
			b.error = null;
			start(e, b);
		}
	}

	public void stop(String name) {
		Bridge b = bridges.get(name);
		if (b == null) {
			return;
		}
		synchronized (b) {
			kill(b);
			b.state = State.STOPPED;
			b.failures = 0;
			b.error = null;
			b.signInUrl = null;
		}
	}

	/** First word of the command that cannot be found on this host's PATH, else null (so an entry can say "uvx not found"). */
	public String missingProgram(ToolEntry e) {
		if (e.bridge() == null) {
			return null;
		}
		String program = e.bridge().command();
		if (program.contains("/") || program.contains("\\")) {
			return Files.isExecutable(Path.of(program)) ? null : program;
		}
		String path = baseEnv.getOrDefault("PATH", "");
		for (String d : path.split(java.io.File.pathSeparator)) {
			if (!d.isBlank() && Files.isExecutable(Path.of(d, program))) {
				return null;
			}
		}
		return program;
	}

	// ------------------------------------------------------------------ periodic work

	@Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
	public void tick() {
		if (!running) {
			return;
		}
		try {
			tickOnce();
		} catch (RuntimeException e) {
			log.warn("bridge tick failed: {}", e.toString());
		}
	}

	void tickOnce() {
		for (ToolEntry e : catalog.get()) {
			if (e.bridge() == null) {
				continue;
			}
			Bridge b = bridges.computeIfAbsent(e.name(), Bridge::new);
			boolean needsProbe;
			synchronized (b) {
				if (b.state == State.FAILED) {
					continue;
				}
				if (!alive(b)) {
					if (b.state == State.STOPPED && !e.bridge().autostart()) {
						continue; // not started yet and not wanted yet — the first session that selects it starts it
					}
					if (b.state != State.STOPPED) {
						fail(b, "the bridge process exited" + tail(b)); // counts a failure; FAILED after MAX_FAILURES
					}
					if (b.state != State.FAILED && Instant.now().isAfter(b.nextStartAt)) {
						start(e, b);
					}
					continue;
				}
				if (b.state == State.RUNNING && b.startedAt != null && Duration.between(b.startedAt, Instant.now()).compareTo(HEALTHY_RESET) > 0) {
					b.failures = 0;
				}
				needsProbe = true;
			}
			if (needsProbe) {
				McpProbe.Result r = probe.probe(urlOf(e, b));
				synchronized (b) {
					b.lastProbeAt = Instant.now();
					if (r.ok()) {
						b.state = State.RUNNING;
						b.error = null;
					} else if (signInPending(b) && b.state != State.RUNNING) {
						b.state = State.NEEDS_SIGN_IN;
					} else if (b.state == State.RUNNING) {
						b.error = r.error(); // up but not answering: shown, not restarted — a slow remote is not a dead process
					}
				}
			}
		}
	}

	// ------------------------------------------------------------------ lifecycle

	@Override
	public void start() {
		running = true;
		sweepOrphans();
		Thread.ofVirtual().name("bridge-autostart").start(() -> {
			for (ToolEntry e : catalog.get()) {
				if (e.bridge() != null && e.bridge().autostart()) {
					Bridge b = bridges.computeIfAbsent(e.name(), Bridge::new);
					synchronized (b) {
						if (!alive(b) && b.state != State.FAILED) {
							start(e, b);
						}
					}
				}
			}
		});
	}

	@Override
	public void stop() {
		running = false;
		bridges.values().forEach(b -> {
			synchronized (b) {
				kill(b);
				b.state = State.STOPPED;
			}
		});
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	/** After the sidecars (which stop first), before the web server. */
	@Override
	public int getPhase() {
		return SmartLifecycle.DEFAULT_PHASE - 100;
	}

	// ------------------------------------------------------------------ process handling (callers hold the bridge's monitor)

	/** An authorisation URL was printed and the handshake still fails after the grace period. */
	private boolean signInPending(Bridge b) {
		return b.signInUrl != null && b.signInSeenAt != null && !Instant.now().isBefore(b.signInSeenAt.plus(signInGrace));
	}

	private boolean alive(Bridge b) {
		return b.process != null && b.process.isAlive();
	}

	private void start(ToolEntry e, Bridge b) {
		BridgeSpec spec = e.bridge();
		b.signInUrl = null;
		b.signInSeenAt = null;
		b.error = null;
		b.lines.clear();
		try {
			Files.createDirectories(dir);
			b.port = pickPort(e.name(), spec, b);
			List<String> cmd = new ArrayList<>();
			cmd.add(spec.command());
			for (String a : spec.args()) {
				cmd.add(spec.substitute(expand(e.name(), a), b.port));
			}
			ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
			pb.environment().clear();
			for (String k : BASE_ENV) {
				String v = baseEnv.get(k);
				if (v != null) {
					pb.environment().put(k, v);
				}
			}
			spec.env().forEach((k, v) -> pb.environment().put(k, spec.substitute(expand(e.name(), v), b.port)));
			Process p = pb.start();
			b.process = p;
			b.startedAt = Instant.now();
			b.state = State.STARTING;
			Files.writeString(dir.resolve(e.name() + ".pid"), Long.toString(p.pid()));
			Files.writeString(dir.resolve(e.name() + ".port"), Integer.toString(b.port));
			Pattern signIn = spec.signInPattern().isEmpty() ? DEFAULT_SIGN_IN : Pattern.compile(spec.signInPattern());
			Thread.ofVirtual().name("bridge-" + e.name()).start(() -> pump(e.name(), b, p, signIn));
			log.info("bridge '{}' started (pid {}, port {})", e.name(), p.pid(), b.port);
		} catch (IOException | RuntimeException ex) {
			fail(b, "could not start: " + ex.getMessage());
		}
	}

	/** Copies the bridge's output to its log file and the line buffer, and picks up an authorisation URL. */
	private void pump(String name, Bridge b, Process p, Pattern signIn) {
		Path file = dir.resolve(name + ".log");
		try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = in.readLine()) != null) {
				Files.writeString(file, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
				synchronized (b) {
					if (b.process != p) {
						return; // superseded by a restart
					}
					if (b.lines.size() >= LINES) {
						b.lines.removeFirst();
					}
					b.lines.addLast(line);
					Matcher m = signIn.matcher(line);
					if (b.signInUrl == null && m.find()) {
						b.signInUrl = m.group();
						b.signInSeenAt = Instant.now();
					}
				}
			}
		} catch (IOException ignored) {
			// the process went away; the tick notices
		}
	}

	private String expand(String entry, String text) {
		String out = ToolCatalog.expand(mapper.getNodeFactory().stringNode(text), env, mapper).asText();
		if (out.contains("${")) {
			throw new IllegalStateException("tool '" + entry + "': a variable in its bridge is not set on this host (" + out + ")");
		}
		return out;
	}

	private int pickPort(String name, BridgeSpec spec, Bridge b) throws IOException {
		if (spec.port() != null) {
			return spec.port();
		}
		Path remembered = dir.resolve(name + ".port"); // the same port across backend restarts, so parked sessions' MCP files stay valid
		if (b.port != 0 && bindable(b.port)) {
			return b.port;
		}
		if (Files.exists(remembered)) {
			try {
				int p = Integer.parseInt(Files.readString(remembered).strip());
				if (bindable(p)) {
					return p;
				}
			} catch (RuntimeException ignored) {
				// fall through to a fresh port
			}
		}
		try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return s.getLocalPort();
		}
	}

	private static boolean bindable(int port) {
		try (ServerSocket s = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	private String urlOf(ToolEntry e, Bridge b) {
		return e.bridge().substitute(e.server().path("url").asText(), b.port);
	}

	private void fail(Bridge b, String reason) {
		kill(b);
		b.failures++;
		b.error = reason;
		if (b.failures >= MAX_FAILURES) {
			b.state = State.FAILED;
			log.warn("bridge '{}' failed {} times in a row, giving up: {}", b.name, b.failures, reason);
		} else {
			b.state = State.STOPPED;
			long backoff = Math.min(60, 2L << Math.min(b.failures, 5));
			b.nextStartAt = Instant.now().plusSeconds(backoff);
			log.warn("bridge '{}': {} — restarting in {} s", b.name, reason, backoff);
		}
	}

	/** SIGTERM to the process and all its descendants (a bridge is usually a chain: uvx → python → npx → node), SIGKILL after 5 s. */
	private void kill(Bridge b) {
		Process p = b.process;
		b.process = null;
		if (p == null) {
			return;
		}
		List<ProcessHandle> family = new ArrayList<>(p.descendants().toList());
		family.add(p.toHandle());
		family.forEach(ProcessHandle::destroy);
		try {
			if (!p.waitFor(5, TimeUnit.SECONDS)) {
				family.forEach(ProcessHandle::destroyForcibly);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			family.forEach(ProcessHandle::destroyForcibly);
		}
		try {
			Files.deleteIfExists(dir.resolve(b.name + ".pid"));
		} catch (IOException ignored) {
			// a stale pid file is only a hint
		}
	}

	/** A pid file left by a crashed backend: stop that process tree if it still runs, so its port is free again. */
	void sweepOrphans() {
		if (!Files.isDirectory(dir)) {
			return;
		}
		try (var files = Files.list(dir)) {
			for (Path f : files.filter(x -> x.getFileName().toString().endsWith(".pid")).toList()) {
				try {
					long pid = Long.parseLong(Files.readString(f).strip());
					ProcessHandle.of(pid).ifPresent(h -> {
						log.info("stopping bridge process {} left by an earlier run", pid);
						h.descendants().forEach(ProcessHandle::destroy);
						h.destroy();
					});
				} catch (RuntimeException | IOException ignored) {
					// unreadable pid file: ignore
				}
				Files.deleteIfExists(f);
			}
		} catch (IOException ignored) {
			// no directory to sweep
		}
	}

	private String tail(Bridge b) {
		List<String> last = new ArrayList<>(b.lines);
		if (last.isEmpty()) {
			return "";
		}
		return " — last output: " + String.join(" | ", last.subList(Math.max(0, last.size() - 3), last.size()));
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted while waiting for a bridge");
		}
	}
}
