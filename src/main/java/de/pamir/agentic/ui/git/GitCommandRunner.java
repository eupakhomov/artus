package de.pamir.agentic.ui.git;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Component
public class GitCommandRunner {

	private static final Logger log = LoggerFactory.getLogger(GitCommandRunner.class);
	private static final int TIMEOUT_SECONDS = 60;

	/** Phase 27 H0: keeps git in a Docker session's worktree from running anything the container planted. */
	private final GitGuard guard;

	/** Unguarded: unit tests and hand-built runners that never touch a Docker session's worktree. */
	public GitCommandRunner() {
		this(GitGuard.NONE);
	}

	@Autowired
	public GitCommandRunner(GitGuard guard) {
		this.guard = guard;
	}

	/**
	 * The environment additions for any process that runs git in {@code cwd} — also {@code gh}, which runs git itself.
	 * Applied to {@code environment} in place.
	 */
	public void guardEnvironment(Path cwd, Map<String, String> environment) {
		environment.putAll(guard.envFor(cwd, environment));
	}

	/** Null when git in Docker sessions' worktrees can be guarded on this host, else why not. */
	public String guardProblem() {
		return guard.problem();
	}

	private ProcessBuilder builder(List<String> command, Path workingDir) {
		ProcessBuilder pb = new ProcessBuilder(command).directory(workingDir.toFile());
		guardEnvironment(workingDir, pb.environment());
		return pb;
	}

	public record GitResult(int exitCode, String stdout, String stderr) {

		public boolean ok() {
			return exitCode == 0;
		}
	}

	public GitResult run(Path workingDir, String... args) {
		List<String> command = new ArrayList<>();
		command.add("git");
		command.addAll(List.of(args));
		try {
			Process process = builder(command, workingDir).start();
			String stdout = new String(process.getInputStream().readAllBytes());
			String stderr = new String(process.getErrorStream().readAllBytes());
			if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				throw new GitException("git timed out: " + String.join(" ", command));
			}
			log.debug("git {} -> {}", String.join(" ", args), process.exitValue());
			return new GitResult(process.exitValue(), stdout.strip(), stderr.strip());
		} catch (IOException e) {
			throw new GitException("git failed to start: " + e.getMessage());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new GitException("git interrupted");
		}
	}

	/** Raw stdout bytes of a git command, capped: reading stops at {@code maxBytes + 1} and the process is killed. */
	public record BytesResult(int exitCode, byte[] stdout, boolean truncated) {

		public boolean ok() {
			return exitCode == 0;
		}
	}

	/**
	 * For content that must not be {@code strip()}ped or decoded with the platform charset
	 * ({@code git show rev:path}). Returns at most {@code maxBytes} bytes and flags truncation.
	 */
	public BytesResult runBytes(Path workingDir, int maxBytes, String... args) {
		List<String> command = new ArrayList<>();
		command.add("git");
		command.addAll(List.of(args));
		try {
			Process process = builder(command, workingDir)
					.redirectError(ProcessBuilder.Redirect.DISCARD).start();
			byte[] read = process.getInputStream().readNBytes(maxBytes + 1);
			boolean truncated = read.length > maxBytes;
			if (truncated) {
				process.destroyForcibly();
				process.waitFor(5, TimeUnit.SECONDS);
				return new BytesResult(0, java.util.Arrays.copyOf(read, maxBytes), true);
			}
			if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				throw new GitException("git timed out: " + String.join(" ", command));
			}
			return new BytesResult(process.exitValue(), read, false);
		} catch (IOException e) {
			throw new GitException("git failed to start: " + e.getMessage());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new GitException("git interrupted");
		}
	}

	public GitResult runOrThrow(Path workingDir, String... args) {
		GitResult result = run(workingDir, args);
		if (!result.ok()) {
			throw new GitException("git " + String.join(" ", args) + " failed: " + result.stderr());
		}
		return result;
	}
}
