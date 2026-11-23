package de.pamir.agentic.ui.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Admits a Docker session's scoped MCP token (see {@link McpSessionTokens}) and nothing wider. Runs before
 * {@link AuthTokenFilter}/{@link LocalClientFilter}: a request carrying a scoped token is
 * <ul>
 *   <li>refused (403) anywhere but {@code /api/mcp/**} — the token never reaches the REST API or the actuator;</li>
 *   <li>for each JSON-RPC {@code tools/call} in the body, refused unless {@code arguments.sessionId} is the token's
 *       own session — one container cannot act as another session (except on the credential proxy,
 *       {@code /api/mcp/proxy/**}, which binds the session to the token itself);</li>
 *   <li>otherwise marked ({@link #ATTRIBUTE}) so the two gates above stand aside: a container is not a "trusted
 *       local client" and does not hold the dashboard token, but this token is the gate for exactly this path.</li>
 * </ul>
 * Any other request (no/unknown bearer) falls through to the normal gates untouched.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class McpScopeFilter extends OncePerRequestFilter {

	/** Request attribute set once a scoped token has been validated for this request. */
	public static final String ATTRIBUTE = "artus.mcp.scoped-session";
	private static final String PREFIX = "Bearer ";
	private static final Logger log = LoggerFactory.getLogger(McpScopeFilter.class);
	private static final int MAX_BODY = 4 * 1024 * 1024;
	/** {@code de.pamir.agentic.ui.docker.DockerMcpConfig.PROXY_PATH} */
	static final String PROXY_PATH = "/api/mcp/proxy/";

	private final McpSessionTokens tokens;
	private final ObjectMapper mapper;

	public McpScopeFilter(McpSessionTokens tokens, ObjectMapper mapper) {
		this.tokens = tokens;
		this.mapper = mapper;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String header = request.getHeader("Authorization");
		UUID session = header != null && header.startsWith(PREFIX)
				? tokens.sessionFor(header.substring(PREFIX.length()).strip()).orElse(null) : null;
		if (session == null) {
			chain.doFilter(request, response);
			return;
		}
		String path = RequestPaths.normalized(request);
		if (!path.startsWith("/api/mcp/")) {
			deny(response, "a session MCP token is valid only on /api/mcp/", request);
			return;
		}
		HttpServletRequest forward = request;
		if ("POST".equalsIgnoreCase(request.getMethod())) {
			byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
			if (body.length > MAX_BODY) {
				response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
				return;
			}
			// the credential proxy (McpProxyController) forwards third-party tool calls, which carry no sessionId: there the
			// session is taken from this token alone and the entry's own allow-list is enforced
			String problem = path.startsWith(PROXY_PATH) ? null : scopeProblem(body, session);
			if (problem != null) {
				deny(response, problem, request);
				return;
			}
			forward = new CachedBody(request, body);
		}
		request.setAttribute(ATTRIBUTE, session);
		forward.setAttribute(ATTRIBUTE, session);
		chain.doFilter(forward, response);
	}

	/** Null when every {@code tools/call} in the JSON-RPC body (object or batch) targets {@code session}. Package-private for tests. */
	String scopeProblem(byte[] body, UUID session) {
		JsonNode root;
		try {
			root = mapper.readTree(body);
		} catch (RuntimeException e) {
			return "unreadable MCP request";
		}
		Iterable<JsonNode> messages = root.isArray() ? root : java.util.List.of(root);
		for (JsonNode message : messages) {
			if (!"tools/call".equals(message.path("method").asText(""))) {
				continue;
			}
			String claimed = message.path("params").path("arguments").path("sessionId").asText("");
			if (!session.toString().equalsIgnoreCase(claimed)) {
				return "this MCP token belongs to another session (sessionId must be your own)";
			}
		}
		return null;
	}

	private void deny(HttpServletResponse response, String detail, HttpServletRequest request) throws IOException {
		log.warn("scoped MCP token refused for {} {}: {}", request.getMethod(), request.getRequestURI(), detail);
		response.setStatus(HttpServletResponse.SC_FORBIDDEN);
		response.setContentType("application/problem+json");
		response.getWriter().write("{\"status\":403,\"detail\":\"" + detail + "\"}");
	}

	/** The already-read body, readable again by the MCP transport. */
	private static final class CachedBody extends HttpServletRequestWrapper {
		private final byte[] body;

		CachedBody(HttpServletRequest request, byte[] body) {
			super(request);
			this.body = body;
		}

		@Override
		public ServletInputStream getInputStream() {
			ByteArrayInputStream in = new ByteArrayInputStream(body);
			return new ServletInputStream() {
				@Override
				public int read() {
					return in.read();
				}

				@Override
				public boolean isFinished() {
					return in.available() == 0;
				}

				@Override
				public boolean isReady() {
					return true;
				}

				@Override
				public void setReadListener(ReadListener listener) {
					throw new UnsupportedOperationException();
				}
			};
		}

		@Override
		public BufferedReader getReader() {
			return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
		}

		@Override
		public int getContentLength() {
			return body.length;
		}

		@Override
		public long getContentLengthLong() {
			return body.length;
		}
	}
}
