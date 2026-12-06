package de.pamir.agentic.ui.docker;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DockerCommandBuilderTest {

	private static final UUID ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

	private static DockerCommandBuilder.Spec spec(Path gitDir, List<Path> ro, Set<String> env) {
		return new DockerCommandBuilder.Spec(ID, "artus-session:latest", "1000:1000", "bridge", null, null,
				Path.of("/wt/s1"), gitDir, gitDir == null ? null : Path.of("/wt/s1/.git"),
				gitDir == null ? null : gitDir.resolve("worktrees/s1"), Path.of("/home/u/agentic-docker-home/" + ID), Path.of("/wt/s1/svc"),
				ro, List.of(), List.of(), env, java.util.Map.of(), List.of("node", "/opt/artus/sidecar/dist/index.js", "--cwd", "/wt/s1/svc"));
	}

	@Test
	void wrapsTheSidecarCommandWithIsolationFlags() {
		List<String> a = DockerCommandBuilder.build(spec(Path.of("/repo/.git"), List.of(), Set.of()));
		assertThat(a).startsWith("docker", "run", "-i", "--rm", "--init", "--name", "artus-" + ID);
		assertThat(a).containsSubsequence("--label", "artus.session=" + ID);
		assertThat(a).containsSubsequence("--user", "1000:1000", "--cap-drop", "ALL", "--security-opt", "no-new-privileges");
		assertThat(a).contains("--add-host=host.docker.internal:host-gateway");
		assertThat(a).containsSubsequence("--pull", "never"); // a missing image is an error, never a registry pull
		assertThat(a).containsSubsequence("-w", "/wt/s1/svc", "artus-session:latest", "node", "/opt/artus/sidecar/dist/index.js");
		assertThat(a).doesNotContain("--privileged", "-v", "--volume");
	}

	@Test
	void mountsAtIdenticalPathsWithGitHooksAndConfigReadOnly() {
		List<String> a = DockerCommandBuilder.build(spec(Path.of("/repo/.git"), List.of(Path.of("/eco")), Set.of()));
		assertThat(a).contains("type=bind,src=/wt/s1,dst=/wt/s1");
		assertThat(a).contains("type=bind,src=/repo/.git,dst=/repo/.git");
		assertThat(a).contains("type=bind,src=/repo/.git/hooks,dst=/repo/.git/hooks,readonly");
		assertThat(a).contains("type=bind,src=/repo/.git/config,dst=/repo/.git/config,readonly");
		assertThat(a).contains("type=bind,src=/eco,dst=/eco,readonly");
		assertThat(a).contains("type=bind,src=/home/u/agentic-docker-home/" + ID + ",dst=/home/u/agentic-docker-home/" + ID);
	}

	@Test
	void everythingHostGitReadsConfigFromIsPinnedReadOnly() {
		List<String> a = DockerCommandBuilder.build(spec(Path.of("/repo/.git"), List.of(), Set.of()));
		// the worktree's own .git file (else the container swaps it for a directory with its own config)
		assertThat(a).contains("type=bind,src=/wt/s1/.git,dst=/wt/s1/.git,readonly");
		// other sessions' admin dirs are read-only; this session's own is writable, minus the redirecting files
		assertThat(a).contains("type=bind,src=/repo/.git/worktrees,dst=/repo/.git/worktrees,readonly");
		assertThat(a).contains("type=bind,src=/repo/.git/worktrees/s1,dst=/repo/.git/worktrees/s1");
		assertThat(a).contains("type=bind,src=/repo/.git/worktrees/s1/commondir,dst=/repo/.git/worktrees/s1/commondir,readonly");
		assertThat(a).contains("type=bind,src=/repo/.git/worktrees/s1/gitdir,dst=/repo/.git/worktrees/s1/gitdir,readonly");
		// the writable admin dir is never mounted read-only as a whole
		assertThat(a).doesNotContain("type=bind,src=/repo/.git/worktrees/s1,dst=/repo/.git/worktrees/s1,readonly");
	}

	@Test
	void noGitDirMeansNoGitMounts() {
		List<String> a = DockerCommandBuilder.build(spec(null, List.of(), Set.of()));
		assertThat(a.stream().filter(x -> x.contains(".git"))).isEmpty();
	}

	@Test
	void envValuesNeverAppearOnlyNames() {
		Set<String> env = new LinkedHashSet<>(List.of("ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL"));
		List<String> a = DockerCommandBuilder.build(spec(null, List.of(), env));
		assertThat(a).containsSubsequence("-e", "ANTHROPIC_AUTH_TOKEN", "-e", "ANTHROPIC_BASE_URL");
		assertThat(a.stream().filter(x -> x.contains("="))).noneMatch(x -> x.startsWith("ANTHROPIC"));
	}

	@Test
	void literalEnvTravelsInTheArgvAndNamedEnvStaysByName() {
		var s = new DockerCommandBuilder.Spec(ID, "img", "1:1", "bridge", null, null, Path.of("/wt"), null, null, null, null, null,
				List.of(), List.of(), List.of(), new LinkedHashSet<>(List.of("ANTHROPIC_AUTH_TOKEN")),
				java.util.Map.of("HOME", "/h/s1"), List.of("x"));
		List<String> a = DockerCommandBuilder.build(s);
		assertThat(a).containsSubsequence("-e", "ANTHROPIC_AUTH_TOKEN");
		assertThat(a).containsSubsequence("-e", "HOME=/h/s1");
	}

	@Test
	void extraMountsAndLimits() {
		var s = new DockerCommandBuilder.Spec(ID, "img", "1:1", "host", "2", "4g", Path.of("/wt"), null, null, null, null, null,
				List.of(), List.of(), List.of(DockerSettings.parseMount("/h/.m2:/root/.m2:ro")), Set.of(), java.util.Map.of(), List.of("x"));
		List<String> a = DockerCommandBuilder.build(s);
		assertThat(a).containsSubsequence("--network", "host", "--cpus", "2", "--memory", "4g");
		assertThat(a).contains("type=bind,src=/h/.m2,dst=/root/.m2,readonly");
	}

	@Test
	void commaInAPathIsRejectedBecauseItWouldInjectMountOptions() {
		assertThatThrownBy(() -> DockerCommandBuilder.build(spec(null, List.of(Path.of("/a,b")), Set.of())))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void relativeLauncherPartsResolveUnderTheImageRoot() {
		assertThat(DockerCommandBuilder.containerCommand(List.of("node", "sidecar/dist/index.js", "/abs/x")))
				.containsExactly("node", "/opt/artus/sidecar/dist/index.js", "/abs/x");
	}
}
