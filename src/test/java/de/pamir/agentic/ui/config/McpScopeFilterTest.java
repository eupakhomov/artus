package de.pamir.agentic.ui.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class McpScopeFilterTest {

	private final McpSessionTokens tokens = new McpSessionTokens();
	private McpScopeFilter filter;
	private final UUID mine = UUID.randomUUID();
	private final UUID other = UUID.randomUUID();
	private String token;

	@BeforeEach
	void setUp() {
		filter = new McpScopeFilter(tokens, new ObjectMapper());
		token = tokens.mint(mine);
	}

	private static String call(UUID session) {
		return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"search_memory\","
				+ "\"arguments\":{\"sessionId\":\"" + session + "\",\"query\":\"x\"}}}";
	}

	private MockHttpServletRequest post(String path, String body, String bearer) {
		MockHttpServletRequest r = new MockHttpServletRequest("POST", path);
		r.setContent(body.getBytes(StandardCharsets.UTF_8));
		if (bearer != null) {
			r.addHeader("Authorization", "Bearer " + bearer);
		}
		return r;
	}

	private MockHttpServletResponse run(MockHttpServletRequest req, MockFilterChain chain) throws Exception {
		MockHttpServletResponse resp = new MockHttpServletResponse();
		filter.doFilter(req, resp, chain);
		return resp;
	}

	@Test
	void ownSessionCallPassesMarksTheRequestAndKeepsTheBodyReadable() throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletResponse resp = run(post("/api/mcp/memory", call(mine), token), chain);
		assertThat(resp.getStatus()).isEqualTo(200);
		assertThat(chain.getRequest()).isNotNull();
		assertThat(chain.getRequest().getAttribute(McpScopeFilter.ATTRIBUTE)).isEqualTo(mine);
		String body = new String(((jakarta.servlet.http.HttpServletRequest) chain.getRequest()).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertThat(body).contains(mine.toString());
	}

	@Test
	void theCredentialProxyTakesTheSessionFromTheTokenSoThirdPartyCallsNeedNoSessionId() throws Exception {
		String linearCall = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"get_issue\",\"arguments\":{\"id\":\"X-1\"}}}";
		MockFilterChain chain = new MockFilterChain();
		assertThat(run(post("/api/mcp/proxy/linear", linearCall, token), chain).getStatus()).isEqualTo(200);
		assertThat(chain.getRequest().getAttribute(McpScopeFilter.ATTRIBUTE)).isEqualTo(mine);
		// a traversal out of the proxy path is judged by where it lands
		MockFilterChain escaped = new MockFilterChain();
		assertThat(run(post("/api/mcp/proxy/../memory", linearCall, token), escaped).getStatus()).isEqualTo(403);
	}

	@Test
	void anotherSessionsIdIsRefused() throws Exception {
		MockFilterChain chain = new MockFilterChain();
		MockHttpServletResponse resp = run(post("/api/mcp/memory", call(other), token), chain);
		assertThat(resp.getStatus()).isEqualTo(403);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void aToolCallWithoutASessionIdIsRefused() throws Exception {
		String noId = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"x\",\"arguments\":{}}}";
		MockFilterChain chain = new MockFilterChain();
		assertThat(run(post("/api/mcp/memory", noId, token), chain).getStatus()).isEqualTo(403);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void oneForeignCallInABatchRefusesTheWholeBatch() throws Exception {
		String batch = "[" + call(mine) + "," + call(other) + "]";
		MockFilterChain chain = new MockFilterChain();
		assertThat(run(post("/api/mcp/memory", batch, token), chain).getStatus()).isEqualTo(403);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void handshakeAndToolListingNeedNoSessionId() throws Exception {
		String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}";
		MockFilterChain chain = new MockFilterChain();
		assertThat(run(post("/api/mcp/memory", init, token), chain).getStatus()).isEqualTo(200);
		assertThat(chain.getRequest()).isNotNull();
	}

	@Test
	void theTokenIsUselessOutsideTheMcpPath() throws Exception {
		for (String path : new String[] {"/api/sessions", "/api/settings", "/actuator/env", "/api/mcpx/memory"}) {
			MockFilterChain chain = new MockFilterChain();
			assertThat(run(post(path, call(mine), token), chain).getStatus()).as(path).isEqualTo(403);
			assertThat(chain.getRequest()).as(path).isNull();
		}
	}

	@Test
	void pathTricksNormalizeTheSameWayTheRouterDoes() throws Exception {
		// resolves to /api/sessions — must not be mistaken for /api/mcp/
		MockFilterChain chain = new MockFilterChain();
		assertThat(run(post("/api/mcp/../sessions", call(mine), token), chain).getStatus()).isEqualTo(403);
		assertThat(chain.getRequest()).isNull();
	}

	@Test
	void unknownOrMissingTokensFallThroughToTheNormalGates() throws Exception {
		for (String bearer : new String[] {"nope", null}) {
			MockFilterChain chain = new MockFilterChain();
			MockHttpServletResponse resp = run(post("/api/sessions", "{}", bearer), chain);
			assertThat(resp.getStatus()).isEqualTo(200);
			assertThat(chain.getRequest()).isNotNull();
			assertThat(chain.getRequest().getAttribute(McpScopeFilter.ATTRIBUTE)).isNull();
		}
	}

	@Test
	void revokedAndReMintedTokensStopWorking() throws Exception {
		String second = tokens.mint(mine);
		MockFilterChain stale = new MockFilterChain();
		// the first token was replaced → unknown → normal gates (which would then 401), never the scoped path
		run(post("/api/mcp/memory", call(mine), token), stale);
		assertThat(stale.getRequest().getAttribute(McpScopeFilter.ATTRIBUTE)).isNull();
		tokens.revoke(mine);
		MockFilterChain revoked = new MockFilterChain();
		run(post("/api/mcp/memory", call(mine), second), revoked);
		assertThat(revoked.getRequest().getAttribute(McpScopeFilter.ATTRIBUTE)).isNull();
	}

	@Test
	void theTwoGatesStandAsideOnlyForAScopedRequest() {
		AuthTokenFilter authFilter = new AuthTokenFilter(mock(AuthTokenService.class));
		MockHttpServletRequest scoped = new MockHttpServletRequest("POST", "/api/mcp/memory");
		scoped.setAttribute(McpScopeFilter.ATTRIBUTE, mine);
		assertThat(authFilter.shouldNotFilter(scoped)).isTrue();
		assertThat(authFilter.shouldNotFilter(new MockHttpServletRequest("POST", "/api/mcp/memory"))).isFalse();
	}
}
