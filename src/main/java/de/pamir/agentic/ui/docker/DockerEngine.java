package de.pamir.agentic.ui.docker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Thin wrapper over the {@code docker} CLI for what the backend itself needs: is an engine reachable, is the
 * image there, and container cleanup by name / by the {@code artus.session} label. Everything short-lived (10 s).
 * Never pulls or builds an image (phase 27 decision 3).
 */
@Component
public class DockerEngine {

	private static final Logger log = LoggerFactory.getLogger(DockerEngine.class);
	private static final long TIMEOUT_SECONDS = 10;

	/** Seam for tests: runs argv, returns exit code + merged output. */
	interface Runner {
		Result run(List<String> argv);
	}

	record Result(int exit, String output) {
	}

	/** {@code available} = the engine answered; {@code version} is its server version; {@code error} says why not. */
	public record Status(boolean available, String version, String error) {
	}

	private final Runner runner;

	public DockerEngine() {
		this(DockerEngine::exec);
	}

	DockerEngine(Runner runner) {
		this.runner = runner;
	}

	public Status status() {
		Result r = runner.run(List.of("docker", "version", "--format", "{{.Server.Version}}"));
		if (r.exit() == 0 && !r.output().isBlank()) {
			return new Status(true, r.output().strip(), null);
		}
		return new Status(false, null, r.output().isBlank() ? "docker did not answer" : firstLine(r.output()));
	}

	public boolean imagePresent(String image) {
		return runner.run(List.of("docker", "image", "inspect", "--format", "{{.Id}}", image)).exit() == 0;
	}

	/** Null when a session can start in this image, else the reason (a 400 at creation). */
	public String problemWith(String image) {
		Status s = status();
		if (!s.available()) {
			return "Docker is not available: " + s.error();
		}
		if (!imagePresent(image)) {
			return "Docker image '" + image + "' not found — build it with scripts/build-image.sh or set another image "
					+ "(Settings → Docker)";
		}
		return null;
	}

	/** Best-effort {@code docker kill}; a container that is already gone is fine. */
	public void kill(String containerName) {
		Result r = runner.run(List.of("docker", "kill", containerName));
		if (r.exit() != 0 && !r.output().contains("No such container") && !r.output().contains("is not running")) {
			log.debug("docker kill {}: {}", containerName, firstLine(r.output()));
		}
	}

	private static String firstLine(String s) {
		int i = s.indexOf('\n');
		return (i < 0 ? s : s.substring(0, i)).strip();
	}

	private static Result exec(List<String> argv) {
		try {
			Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
			p.getOutputStream().close();
			boolean done = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
			if (!done) {
				p.destroyForcibly();
				return new Result(-1, "docker " + argv.get(1) + " timed out after " + TIMEOUT_SECONDS + " s");
			}
			return new Result(p.exitValue(), new String(p.getInputStream().readAllBytes()));
		} catch (IOException e) {
			return new Result(-1, e.getMessage() == null ? "docker not found" : e.getMessage());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return new Result(-1, "interrupted");
		}
	}
}
