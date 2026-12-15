package de.pamir.agentic.ui.tools;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link BridgeSupervisor} with real child processes (a shell one-liner stands in for mcp-proxy) and a fake MCP probe. */
class BridgeSupervisorTest {

	private final ObjectMapper mapper = new JsonMapper();
	private final McpProbe.Result up = new McpProbe.Result(true, List.of("t"), null);
	private final McpProbe.Result down = new McpProbe.Result(false, List.of(), "refused");
	private BridgeSupervisor supervisor;

	@AfterEach
	void stop() {
		if (supervisor != null) {
			supervisor.stop();
		}
	}

	private ToolEntry entry(String name, String script, boolean autostart) {
		BridgeSpec spec = new BridgeSpec("sh", List.of("-c", script), Map.of(), null, autostart, null);
		return new ToolEntry(name, "mcp", "", mapper.createObjectNode().put("type", "http").put("url", "http://127.0.0.1:{port}/mcp"), List.of(),
				false, null, null, false, "", spec);
	}

	private BridgeSupervisor supervisor(Path dir, List<ToolEntry> entries, Map<String, String> baseEnv, Function<String, String> env, BridgeSupervisor.Probe probe) {
		supervisor = new BridgeSupervisor(() -> entries, env, baseEnv, mapper, dir, probe, Duration.ofSeconds(8), Duration.ZERO);
		return supervisor;
	}

	@Test
	void ensureStartsTheProcessWaitsForTheHandshakeAndReturnsTheRealUrl(@TempDir Path dir) {
		ToolEntry e = entry("bq", "echo serving; sleep 30", false);
		BridgeSupervisor s = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, url -> up);

		String url = s.ensure(e);

		assertThat(url).matches("http://127\\.0\\.0\\.1:\\d+/mcp");
		BridgeSupervisor.Status st = s.status("bq").orElseThrow();
		assertThat(st.state()).isEqualTo(BridgeSupervisor.State.RUNNING);
		assertThat(st.pid()).isNotNull();
		assertThat(url).endsWith(st.port() + "/mcp");
		assertThat(s.ensure(e)).isEqualTo(url); // a second session reuses the same process and address

		s.stop("bq");
		assertThat(s.status("bq").orElseThrow().state()).isEqualTo(BridgeSupervisor.State.STOPPED);
		assertThat(ProcessHandle.of(st.pid())).isEmpty();
	}

	@Test
	void theBridgeSeesOnlyTheBaseEnvironmentAndItsOwnVariables(@TempDir Path dir) throws Exception {
		BridgeSpec spec = new BridgeSpec("sh", List.of("-c", "echo token=[$ARTUS_TOKEN] own=[$OWN] path=[$PATH]; sleep 30"), Map.of("OWN", "${SECRET}"), null, false, null);
		ToolEntry e = new ToolEntry("bq", "mcp", "", mapper.createObjectNode().put("url", "http://127.0.0.1:{port}/mcp"), List.of(), false, null, null,
				false, "", spec);
		BridgeSupervisor s = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH"), "ARTUS_TOKEN", "must-not-leak"),
				v -> "SECRET".equals(v) ? "s3cret" : null, url -> up);

		s.ensure(e);
		Thread.sleep(300);

		String out = String.join("\n", s.status("bq").orElseThrow().lastLines());
		assertThat(out).contains("token=[]").contains("own=[s3cret]").doesNotContain("must-not-leak");
		assertThat(Files.readString(dir.resolve("bq.log"))).contains("own=[s3cret]");
	}

	@Test
	void anAuthorisationUrlInTheOutputTurnsAFailingProbeIntoNeedsSignIn(@TempDir Path dir) {
		ToolEntry e = entry("dd", "echo 'Please authorize: https://app.example/oauth2/v1/authorize?x=1'; sleep 30", false);
		BridgeSupervisor s = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, url -> down);

		assertThatThrownBy(() -> s.ensure(e)).isInstanceOf(IllegalStateException.class).hasMessageContaining("needs a sign-in")
				.hasMessageContaining("https://app.example/oauth2/v1/authorize?x=1");
		BridgeSupervisor.Status st = s.status("dd").orElseThrow();
		assertThat(st.state()).isEqualTo(BridgeSupervisor.State.NEEDS_SIGN_IN);
		assertThat(st.signInUrl()).isEqualTo("https://app.example/oauth2/v1/authorize?x=1");

		// the user signs in: the next probe passes and the state recovers
		AtomicBoolean signedIn = new AtomicBoolean();
		supervisor.stop();
		BridgeSupervisor again = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, url -> signedIn.get() ? up : down);
		assertThatThrownBy(() -> again.ensure(e)).hasMessageContaining("needs a sign-in");
		signedIn.set(true);
		again.tickOnce();
		assertThat(again.status("dd").orElseThrow().state()).isEqualTo(BridgeSupervisor.State.RUNNING);
	}

	@Test
	void aSignInUrlPrintedOnEveryRunIsNotASignInRequestUntilTheGracePeriodPasses(@TempDir Path dir) {
		ToolEntry e = entry("dd", "echo 'https://app.example/oauth2/v1/authorize?x=1'; sleep 30", false);
		supervisor = new BridgeSupervisor(() -> List.of(e), v -> null, Map.of("PATH", System.getenv("PATH")), mapper, dir, url -> down,
				Duration.ofSeconds(2), Duration.ofSeconds(60));

		assertThatThrownBy(() -> supervisor.ensure(e)).hasMessageContaining("did not answer").hasMessageNotContaining("needs a sign-in");
		assertThat(supervisor.status("dd").orElseThrow().state()).isNotEqualTo(BridgeSupervisor.State.NEEDS_SIGN_IN);
	}

	@Test
	void aBridgeThatKeepsDyingEndsFailedUntilItIsRestartedByHand(@TempDir Path dir) {
		ToolEntry e = entry("bad", "echo boom; exit 1", false);
		BridgeSupervisor s = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, url -> down);

		for (int i = 0; i < BridgeSupervisor.MAX_FAILURES; i++) {
			assertThatThrownBy(() -> s.ensure(e)).isInstanceOf(IllegalStateException.class);
		}

		BridgeSupervisor.Status st = s.status("bad").orElseThrow();
		assertThat(st.state()).isEqualTo(BridgeSupervisor.State.FAILED);
		assertThat(st.error()).contains("exited").contains("boom");
		assertThatThrownBy(() -> s.ensure(e)).hasMessageContaining("failed").hasMessageContaining("restart it");

		s.restart("bad");
		assertThat(s.status("bad").orElseThrow().error()).isNull();
	}

	@Test
	void theTickRestartsADeadAutostartBridgeAfterABackoffAndLeavesAnUnwantedOneAlone(@TempDir Path dir) throws Exception {
		ToolEntry wanted = entry("auto", "sleep 30", true);
		ToolEntry lazy = entry("lazy", "sleep 30", false);
		BridgeSupervisor s = supervisor(dir, List.of(wanted, lazy), Map.of("PATH", System.getenv("PATH")), v -> null, url -> up);
		s.start();
		long deadline = System.currentTimeMillis() + 5000;
		while (s.status("auto").orElseThrow().pid() == null && System.currentTimeMillis() < deadline) {
			Thread.sleep(50);
		}
		long pid = s.status("auto").orElseThrow().pid();
		assertThat(s.status("lazy").orElseThrow().state()).isEqualTo(BridgeSupervisor.State.STOPPED);

		ProcessHandle.of(pid).orElseThrow().destroyForcibly();
		Thread.sleep(300);
		s.tickOnce();

		BridgeSupervisor.Status st = s.status("auto").orElseThrow();
		assertThat(st.state()).isEqualTo(BridgeSupervisor.State.STOPPED); // waiting out its backoff, not hot-looping
		assertThat(st.error()).contains("exited");
		assertThat(s.status("lazy").orElseThrow().pid()).isNull();
	}

	@Test
	void anUnsetVariableInTheBridgeIsNamedInsteadOfBeingStartedBlank(@TempDir Path dir) {
		BridgeSpec spec = new BridgeSpec("sh", List.of("-c", "sleep 30 # ${NOPE}"), Map.of(), null, false, null);
		ToolEntry e = new ToolEntry("x", "mcp", "", mapper.createObjectNode().put("url", "http://127.0.0.1:{port}/mcp"), List.of(), false, null, null,
				false, "", spec);
		BridgeSupervisor s = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, url -> up);

		assertThatThrownBy(() -> s.ensure(e)).hasMessageContaining("not set on this host").hasMessageContaining("NOPE");
	}

	@Test
	void theSamePortComesBackAfterARestartOfTheBackend(@TempDir Path dir) {
		ToolEntry e = entry("bq", "sleep 30", false);
		BridgeSupervisor first = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, url -> up);
		String url = first.ensure(e);
		first.stop();

		BridgeSupervisor second = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, u -> up);

		assertThat(second.ensure(e)).isEqualTo(url);
	}

	@Test
	void aProcessLeftByACrashedBackendIsStoppedAtStartup(@TempDir Path dir) throws Exception {
		Process orphan = new ProcessBuilder("sleep", "60").start();
		Files.writeString(dir.resolve("old.pid"), Long.toString(orphan.pid()));
		BridgeSupervisor s = supervisor(dir, List.of(), Map.of("PATH", System.getenv("PATH")), v -> null, url -> up);

		s.sweepOrphans();

		assertThat(orphan.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
		assertThat(dir.resolve("old.pid")).doesNotExist();
	}

	@Test
	void aMissingProgramIsReportedByName(@TempDir Path dir) {
		BridgeSpec spec = new BridgeSpec("definitely-not-installed", List.of(), Map.of(), null, false, null);
		ToolEntry e = new ToolEntry("x", "mcp", "", mapper.createObjectNode().put("url", "http://127.0.0.1:8765/mcp"), List.of(), false, null, null, false, "", spec);
		BridgeSupervisor s = supervisor(dir, List.of(e), Map.of("PATH", System.getenv("PATH")), v -> null, url -> up);

		assertThat(s.missingProgram(e)).isEqualTo("definitely-not-installed");
		assertThat(s.missingProgram(entry("ok", "x", false))).isNull(); // sh exists
	}
}
