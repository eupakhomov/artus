package de.pamir.agentic.ui.docker;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Builds the {@code docker run} argv that wraps a sidecar command (docs/plan/phase-27-docker-and-aggregate-sessions.md
 * Track A, decisions 1, 2, 6, 8). Pure: no I/O, no environment access, unit-tested directly.
 * <ul>
 *   <li>Identity-path mounts — every path is the same inside as outside, so no sidecar flag is translated.</li>
 *   <li>{@code --mount type=bind} (never {@code -v}): a missing source is an error, not a root-owned directory
 *       silently created on the host.</li>
 *   <li>Environment values never appear in the argv: the caller puts them in the docker client's own process
 *       environment and this builder only emits {@code -e NAME}.</li>
 *   <li>Everything a container can write is untrusted for the backend's host-side git, which runs in the worktree and
 *       would execute a planted {@code core.fsmonitor}/hook/filter. So besides {@code hooks/} and {@code config}: the
 *       worktree's own {@code .git} <em>file</em> is pinned read-only (else the container swaps it for a directory with
 *       its own config — reproduced live), {@code .git/worktrees} is read-only except this session's own admin dir, and
 *       that admin dir's {@code commondir}/{@code gitdir} are read-only too (they redirect where git reads its config).
 *       {@link de.pamir.agentic.ui.process.DockerLauncher} re-validates the layout on every spawn.</li>
 * </ul>
 */
public final class DockerCommandBuilder {

	public static final String LABEL = "artus.session";
	/** Where the sidecars are baked into the image; relative launcher parts resolve under it. */
	public static final String IMAGE_ROOT = "/opt/artus";

	public static String containerName(UUID sessionId) {
		return "artus-" + sessionId;
	}

	/**
	 * @param gitDir     shared {@code <repo>/.git} of the worktree, null for a session without a repo (system / aggregate)
	 * @param gitFile    the worktree's own {@code .git} file ({@code gitdir: ...}); pinned read-only
	 * @param adminDir   {@code <gitDir>/worktrees/<name>}, the only writable part of {@code .git/worktrees}
	 * @param readOnly   host paths mounted read-only (ecosystem, context dirs, skills, plugins, MCP file, graph dir)
	 * @param readWrite  extra rw host paths besides the worktree and home (the aggregate's scratch dir, ...)
	 * @param envNames   variables to pass as {@code -e NAME}; their values are set by the caller on the process
	 * @param literalEnv non-secret variables that must NOT travel through the docker client's own environment (they
	 *                   would steer the client itself, e.g. {@code HOME}, {@code DOCKER_*}) — emitted as {@code -e NAME=value}
	 */
	public record Spec(UUID sessionId, String image, String user, String network, String cpus, String memory,
					   Path worktree, Path gitDir, Path gitFile, Path adminDir, Path home, Path workdir, List<Path> readOnly, List<Path> readWrite,
					   List<DockerSettings.Mount> extraMounts, Set<String> envNames, Map<String, String> literalEnv,
					   List<String> command) {
	}

	private DockerCommandBuilder() {
	}

	public static List<String> build(Spec s) {
		List<String> a = new ArrayList<>(List.of("docker", "run", "-i", "--rm", "--init",
				"--name", containerName(s.sessionId()), "--label", LABEL + "=" + s.sessionId(),
				"--user", s.user(), "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "2048",
				"--network", s.network(), "--add-host=host.docker.internal:host-gateway",
				// never fetch an image at spawn: creation requires it locally, and a wake after it was removed must fail
				// with "No such image" rather than pull whatever a registry serves under that name (found live, phase 27)
				"--pull", "never"));
		if (s.cpus() != null && !s.cpus().isBlank()) {
			a.addAll(List.of("--cpus", s.cpus()));
		}
		if (s.memory() != null && !s.memory().isBlank()) {
			a.addAll(List.of("--memory", s.memory()));
		}
		Set<String> mounted = new LinkedHashSet<>();
		if (s.worktree() != null) {
			bind(a, mounted, s.worktree(), s.worktree(), false);
		}
		if (s.gitFile() != null) {
			bind(a, mounted, s.gitFile(), s.gitFile(), true); // a mounted file cannot be renamed or unlinked from inside
		}
		if (s.gitDir() != null) {
			bind(a, mounted, s.gitDir(), s.gitDir(), false);
			// later mounts shadow the earlier, wider one — read-only islands inside the rw git dir
			bind(a, mounted, s.gitDir().resolve("hooks"), s.gitDir().resolve("hooks"), true);
			bind(a, mounted, s.gitDir().resolve("config"), s.gitDir().resolve("config"), true);
			if (s.adminDir() != null) {
				bind(a, mounted, s.gitDir().resolve("worktrees"), s.gitDir().resolve("worktrees"), true);
				bind(a, mounted, s.adminDir(), s.adminDir(), false);
				bind(a, mounted, s.adminDir().resolve("commondir"), s.adminDir().resolve("commondir"), true);
				bind(a, mounted, s.adminDir().resolve("gitdir"), s.adminDir().resolve("gitdir"), true);
			}
		}
		if (s.home() != null) {
			bind(a, mounted, s.home(), s.home(), false);
		}
		for (Path p : s.readWrite()) {
			bind(a, mounted, p, p, false);
		}
		for (Path p : s.readOnly()) {
			bind(a, mounted, p, p, true);
		}
		for (DockerSettings.Mount m : s.extraMounts()) {
			bind(a, mounted, Path.of(m.host()), Path.of(m.container()), m.readOnly());
		}
		for (String name : s.envNames()) {
			a.addAll(List.of("-e", name));
		}
		s.literalEnv().forEach((name, value) -> a.addAll(List.of("-e", name + "=" + value)));
		if (s.workdir() != null) {
			a.addAll(List.of("-w", s.workdir().toString()));
		}
		a.add(s.image());
		for (String part : s.command()) {
			a.add(part);
		}
		return a;
	}

	/** Container-side launcher: a relative path with a slash (e.g. {@code sidecar/dist/index.js}) lives under {@link #IMAGE_ROOT}. */
	public static List<String> containerCommand(List<String> hostCommand) {
		List<String> out = new ArrayList<>();
		for (String part : hostCommand) {
			out.add(part.contains("/") && !part.startsWith("/") ? IMAGE_ROOT + "/" + part : part);
		}
		return out;
	}

	private static void bind(List<String> a, Set<String> mounted, Path host, Path container, boolean ro) {
		String src = host.toAbsolutePath().normalize().toString();
		String dst = container.toAbsolutePath().normalize().toString();
		if (src.contains(",") || dst.contains(",")) {
			throw new IllegalArgumentException("docker mount path must not contain a comma: " + src);
		}
		// the identical (dst, mode) twice is harmless to skip; a conflicting mode for the same dst keeps the first
		if (!mounted.add(dst)) {
			return;
		}
		a.add("--mount");
		a.add("type=bind,src=" + src + ",dst=" + dst + (ro ? ",readonly" : ""));
	}
}
