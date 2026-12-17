package de.pamir.agentic.ui.integration;

import de.pamir.agentic.ui.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Direct Linear GraphQL access for API-key mode (phase 19): the ticket list and an issue with its
 * comments, without an LLM turn or MCP round trips. Used by {@link TicketImportService} only; any
 * failure surfaces as {@link LinearApiException} and the caller falls back to the system-turn path.
 * The key never leaves this process (it is the same env-var value the Linear MCP server block uses).
 */
@Component
public class LinearApiClient {

	static final String ENDPOINT = "https://api.linear.app/graphql";
	private static final Duration TIMEOUT = Duration.ofSeconds(10);
	private static final Pattern IDENTIFIER = Pattern.compile("([A-Za-z][A-Za-z0-9]*-\\d+)");

	private static final String LIST_QUERY = "query { viewer { assignedIssues(first: 100, orderBy: updatedAt, "
			+ "filter: { state: { type: { nin: [\"completed\", \"canceled\"] } } }) "
			+ "{ nodes { identifier title url priority priorityLabel updatedAt state { name type } team { key name } "
			+ "project { name } labels { nodes { name } } } } } }";
	/** Phase 29: the auto-mode poll — one filtered page of issues with what the content hash and the verdict need. */
	private static final String FILTER_QUERY = "query($filter: IssueFilter, $after: String) { viewer { id } "
			+ "issues(first: 25, after: $after, orderBy: updatedAt, filter: $filter) { pageInfo { hasNextPage endCursor } "
			+ "nodes { id identifier title description url updatedAt state { name type } team { id key name } project { name } "
			+ "assignee { id } labels { nodes { name } } comments(first: 50) { nodes { id body createdAt user { id name } } } } } }";
	private static final int MAX_PAGES = 4;
	private static final String ISSUE_QUERY = "query($id: String!) { issue(id: $id) { identifier title url description "
			+ "state { name } labels { nodes { name } } "
			+ "comments(first: 100) { nodes { body createdAt user { name } } } } }";

	/** HTTP seam: POSTs a GraphQL body with the given {@code Authorization} value. */
	@FunctionalInterface
	interface Transport {
		Response post(String authorization, String body) throws IOException, InterruptedException;
	}

	record Response(int status, String body) {
	}

	/** {@code auth}: true for a rejected key (401/403) — worth telling the user to check it. */
	public static class LinearApiException extends RuntimeException {
		private final boolean auth;

		public LinearApiException(String message, boolean auth) {
			super(message);
			this.auth = auth;
		}

		public boolean isAuth() {
			return auth;
		}
	}

	/** {@code priority}: Linear's label ("Urgent", "High"…, "No priority" = null); everything after {@code state} is board-only detail. */
	public record Summary(String identifier, String title, String state, String url, String priority, String team, String project,
						  List<String> labels, String updatedAt) {

		public Summary(String identifier, String title, String state) {
			this(identifier, title, state, null, null, null, null, List.of(), null);
		}
	}

	public record Comment(String author, String createdAt, String body) {
	}

	/** A comment with the id of its author (so auto mode can leave its own comments out of the content hash) and its own id (to edit it). */
	public record TriageComment(String id, String authorId, String author, String createdAt, String body) {
	}

	/** An issue as auto mode sees it. {@code linearId} is the UUID the mutations need; {@code assigneeId} null = unassigned. */
	public record TriageTicket(String linearId, String identifier, String title, String description, String url, String updatedAt,
							   String stateName, String stateType, String teamId, String teamKey, String project, String assigneeId,
							   List<String> labels, List<TriageComment> comments) {
	}

	/** {@code viewerId}: the API key's owner. */
	public record Listing(String viewerId, List<TriageTicket> tickets) {
	}

	public record Issue(String identifier, String title, String state, String description,
						List<String> labels, List<Comment> comments, String url) {

		public Issue(String identifier, String title, String state, String description,
					 List<String> labels, List<Comment> comments) {
			this(identifier, title, state, description, labels, comments, null);
		}

		/** Plain-text rendering for the import prompt; description + comments capped at {@code maxChars}. */
		public String render(int maxChars) {
			StringBuilder sb = new StringBuilder();
			sb.append("Identifier: ").append(identifier).append('\n');
			sb.append("Title: ").append(title).append('\n');
			sb.append("State: ").append(state).append('\n');
			if (!labels.isEmpty()) {
				sb.append("Labels: ").append(String.join(", ", labels)).append('\n');
			}
			StringBuilder body = new StringBuilder();
			body.append("\nDescription:\n").append(description == null || description.isBlank() ? "(none)" : description.strip())
					.append('\n');
			if (!comments.isEmpty()) {
				body.append("\nComments (oldest first):\n");
				for (Comment c : comments) {
					body.append("- ").append(c.author()).append(" (").append(c.createdAt()).append("): ")
							.append(c.body().strip()).append('\n');
				}
			}
			if (body.length() > maxChars) {
				body.setLength(maxChars);
				body.append("\n…truncated");
			}
			return sb.append(body).toString();
		}
	}

	private final Transport transport;
	private final String apiKey;
	private final ObjectMapper mapper;

	@Autowired
	public LinearApiClient(AppProperties props, ObjectMapper mapper) {
		this(httpTransport(), props.linearApiKey(), mapper);
	}

	LinearApiClient(Transport transport, String apiKey, ObjectMapper mapper) {
		this.transport = transport;
		this.apiKey = apiKey;
		this.mapper = mapper;
	}

	/** True when an API key is set — OAuth-only setups have no usable credential outside the claude CLI. */
	public boolean configured() {
		return apiKey != null && !apiKey.isBlank();
	}

	public List<Summary> listAssigned() {
		JsonNode nodes = query(LIST_QUERY, null).path("viewer").path("assignedIssues").path("nodes");
		List<Summary> out = new ArrayList<>();
		for (JsonNode n : nodes) {
			String type = n.path("state").path("type").asText("");
			if (type.equals("completed") || type.equals("canceled")) {
				continue; // server-side filter should already exclude these; belt and braces
			}
			String id = n.path("identifier").asText("").strip();
			String title = n.path("title").asText("").strip();
			if (id.isBlank() || title.isBlank()) {
				continue;
			}
			List<String> labels = new ArrayList<>();
			n.path("labels").path("nodes").forEach(l -> labels.add(l.path("name").asText()));
			String priority = n.path("priority").asInt(0) == 0 ? null : n.path("priorityLabel").asText(null);
			out.add(new Summary(id, title, n.path("state").path("name").asText("").strip(), blankToNull(n.path("url").asText(null)), priority,
					blankToNull(n.path("team").path("key").asText(null)), blankToNull(n.path("project").path("name").asText(null)), labels,
					blankToNull(n.path("updatedAt").asText(null))));
		}
		return out;
	}

	/**
	 * Tickets matching one auto-mode selection: team (key or name) and/or project (name), carrying EVERY label, in one of the workflow
	 * state types. Up to {@value #MAX_PAGES} pages of 25 (newest-updated first); comments are the first 50 of each.
	 */
	public Listing listByFilter(String team, String project, List<String> labels, List<String> stateTypes) {
		var filter = mapper.createObjectNode();
		var and = filter.putArray("and");
		if (team != null) {
			var or = and.addObject().putArray("or");
			or.addObject().putObject("team").putObject("key").put("eqIgnoreCase", team);
			or.addObject().putObject("team").putObject("name").put("eqIgnoreCase", team);
		}
		if (project != null) {
			and.addObject().putObject("project").putObject("name").put("eqIgnoreCase", project);
		}
		for (String label : labels) {
			and.addObject().putObject("labels").putObject("name").put("eqIgnoreCase", label);
		}
		var types = and.addObject().putObject("state").putObject("type").putArray("in");
		stateTypes.forEach(types::add);

		List<TriageTicket> out = new ArrayList<>();
		String viewerId = null;
		String after = null;
		for (int page = 0; page < MAX_PAGES; page++) {
			var variables = mapper.createObjectNode();
			variables.set("filter", filter);
			if (after != null) {
				variables.put("after", after);
			}
			JsonNode data = query(FILTER_QUERY, variables);
			viewerId = blankToNull(data.path("viewer").path("id").asText(null));
			JsonNode issues = data.path("issues");
			for (JsonNode n : issues.path("nodes")) {
				String ref = n.path("identifier").asText("").strip();
				String title = n.path("title").asText("").strip();
				if (ref.isBlank() || title.isBlank()) {
					continue;
				}
				List<String> issueLabels = new ArrayList<>();
				n.path("labels").path("nodes").forEach(l -> issueLabels.add(l.path("name").asText()));
				List<TriageComment> comments = new ArrayList<>();
				n.path("comments").path("nodes").forEach(c -> comments.add(new TriageComment(c.path("id").asText(""),
						c.path("user").path("id").asText(""), c.path("user").path("name").asText("unknown"), c.path("createdAt").asText(""),
						c.path("body").asText(""))));
				comments.sort(Comparator.comparing(TriageComment::createdAt));
				out.add(new TriageTicket(n.path("id").asText(""), ref, title, n.path("description").asText(""), blankToNull(n.path("url").asText(null)),
						blankToNull(n.path("updatedAt").asText(null)), n.path("state").path("name").asText(""), n.path("state").path("type").asText(""),
						n.path("team").path("id").asText(""), n.path("team").path("key").asText(""), blankToNull(n.path("project").path("name").asText(null)),
						blankToNull(n.path("assignee").path("id").asText(null)), issueLabels, comments));
			}
			if (!issues.path("pageInfo").path("hasNextPage").asBoolean(false)) {
				break;
			}
			after = blankToNull(issues.path("pageInfo").path("endCursor").asText(null));
			if (after == null) {
				break;
			}
		}
		return new Listing(viewerId, out);
	}

	// ------------------------------------------------------------------ writes (phase 29 gate P: the only ones Artus makes)

	/** Linear's {@code position} orders a team's states; the first state of a type is where a ticket of that type naturally goes. */
	public String workflowStateId(String teamId, String stateType) {
		var vars = mapper.createObjectNode().put("teamId", teamId).put("type", stateType);
		JsonNode nodes = query("query($teamId: ID!, $type: String!) { workflowStates(first: 20, filter: { team: { id: { eq: $teamId } }, "
				+ "type: { eq: $type } }) { nodes { id name position } } }", vars).path("workflowStates").path("nodes");
		String best = null;
		double bestPosition = Double.MAX_VALUE;
		for (JsonNode n : nodes) {
			double position = n.path("position").asDouble(Double.MAX_VALUE);
			if (best == null || position < bestPosition) {
				best = n.path("id").asText(null);
				bestPosition = position;
			}
		}
		if (best == null) {
			throw new LinearApiException("the team has no '" + stateType + "' workflow state", false);
		}
		return best;
	}

	/** The API key owner's user id (the assignee of tickets auto mode starts). */
	public String viewerId() {
		String id = blankToNull(query("query { viewer { id } }", null).path("viewer").path("id").asText(null));
		if (id == null) {
			throw new LinearApiException("Linear did not say who the API key belongs to", false);
		}
		return id;
	}

	/** The id of the label named {@code name} for this team (a workspace label counts); created for the team when it does not exist yet. */
	public String labelId(String teamId, String name) {
		String found = findLabelId(teamId, name);
		return found != null ? found : createLabel(teamId, name);
	}

	/** Like {@link #labelId} but never creates: null when no such label exists. */
	public String findLabelId(String teamId, String name) {
		var vars = mapper.createObjectNode().put("name", name);
		JsonNode nodes = query("query($name: String!) { issueLabels(first: 25, filter: { name: { eqIgnoreCase: $name } }) "
				+ "{ nodes { id team { id } } } }", vars).path("issueLabels").path("nodes");
		String workspace = null;
		for (JsonNode n : nodes) {
			String team = n.path("team").path("id").asText("");
			if (team.equals(teamId)) {
				return n.path("id").asText();
			}
			if (team.isEmpty() && workspace == null) {
				workspace = n.path("id").asText();
			}
		}
		return workspace;
	}

	private String createLabel(String teamId, String name) {
		var input = mapper.createObjectNode();
		input.putObject("input").put("name", name).put("teamId", teamId);
		JsonNode created = query("mutation($input: IssueLabelCreateInput!) { issueLabelCreate(input: $input) { success issueLabel { id } } }", input)
				.path("issueLabelCreate");
		if (!created.path("success").asBoolean(false)) {
			throw new LinearApiException("could not create the label '" + name + "'", false);
		}
		return created.path("issueLabel").path("id").asText();
	}

	public void addLabel(String issueId, String labelId) {
		success(query("mutation($id: String!, $labelId: String!) { issueAddLabel(id: $id, labelId: $labelId) { success } }",
				mapper.createObjectNode().put("id", issueId).put("labelId", labelId)).path("issueAddLabel"), "add the label");
	}

	public void removeLabel(String issueId, String labelId) {
		success(query("mutation($id: String!, $labelId: String!) { issueRemoveLabel(id: $id, labelId: $labelId) { success } }",
				mapper.createObjectNode().put("id", issueId).put("labelId", labelId)).path("issueRemoveLabel"), "remove the label");
	}

	/** @return the new comment's id */
	public String createComment(String issueId, String body) {
		var vars = mapper.createObjectNode();
		vars.putObject("input").put("issueId", issueId).put("body", body);
		JsonNode created = query("mutation($input: CommentCreateInput!) { commentCreate(input: $input) { success comment { id } } }", vars)
				.path("commentCreate");
		success(created, "post the comment");
		return created.path("comment").path("id").asText();
	}

	public void updateComment(String commentId, String body) {
		var vars = mapper.createObjectNode().put("id", commentId);
		vars.putObject("input").put("body", body);
		success(query("mutation($id: String!, $input: CommentUpdateInput!) { commentUpdate(id: $id, input: $input) { success } }", vars)
				.path("commentUpdate"), "edit the comment");
	}

	/** Moves the ticket to {@code stateId} and/or assigns it; a null argument is left as it is. */
	public void updateIssue(String issueId, String stateId, String assigneeId) {
		var vars = mapper.createObjectNode().put("id", issueId);
		var input = vars.putObject("input");
		if (stateId != null) {
			input.put("stateId", stateId);
		}
		if (assigneeId != null) {
			input.put("assigneeId", assigneeId);
		}
		success(query("mutation($id: String!, $input: IssueUpdateInput!) { issueUpdate(id: $id, input: $input) { success } }", vars)
				.path("issueUpdate"), "update the ticket");
	}

	private static void success(JsonNode result, String what) {
		if (!result.path("success").asBoolean(false)) {
			throw new LinearApiException("Linear did not " + what, false);
		}
	}

	private static String blankToNull(String s) {
		return s == null || s.isBlank() ? null : s.strip();
	}

	/** @param ref a short identifier (ENG-123) or a Linear issue URL */
	public Issue fetchIssue(String ref) {
		Matcher m = IDENTIFIER.matcher(ref.strip());
		if (!m.find()) {
			throw new LinearApiException("not a Linear issue reference: " + ref, false);
		}
		JsonNode issue = query(ISSUE_QUERY, mapper.createObjectNode().put("id", m.group(1).toUpperCase())).path("issue");
		if (issue.isMissingNode() || issue.isNull()) {
			throw new LinearApiException("issue not found: " + m.group(1), false);
		}
		List<String> labels = new ArrayList<>();
		issue.path("labels").path("nodes").forEach(l -> labels.add(l.path("name").asText()));
		List<Comment> comments = new ArrayList<>();
		issue.path("comments").path("nodes").forEach(c -> comments.add(new Comment(
				c.path("user").path("name").asText("unknown"), c.path("createdAt").asText(""), c.path("body").asText(""))));
		comments.sort(Comparator.comparing(Comment::createdAt)); // ISO-8601, lexicographic = chronological
		return new Issue(issue.path("identifier").asText(m.group(1).toUpperCase()), issue.path("title").asText(""),
				issue.path("state").path("name").asText(""), issue.path("description").asText(""), labels, comments,
				blankToNull(issue.path("url").asText(null)));
	}

	private JsonNode query(String query, JsonNode variables) {
		var payload = mapper.createObjectNode().put("query", query);
		if (variables != null) {
			payload.set("variables", variables);
		}
		Response response;
		try {
			response = transport.post(apiKey, payload.toString());
		} catch (IOException e) {
			throw new LinearApiException("Linear API unreachable: " + e.getMessage(), false);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new LinearApiException("interrupted calling the Linear API", false);
		}
		if (response.status() == 401 || response.status() == 403) {
			throw new LinearApiException("Linear API rejected the key (HTTP " + response.status() + ")", true);
		}
		if (response.status() / 100 != 2) {
			throw new LinearApiException("Linear API returned HTTP " + response.status(), false);
		}
		JsonNode root;
		try {
			root = mapper.readTree(response.body());
		} catch (RuntimeException e) {
			throw new LinearApiException("Linear API returned unparseable JSON", false);
		}
		if (root.path("errors").isArray() && !root.path("errors").isEmpty()) {
			String msg = root.path("errors").get(0).path("message").asText("unknown error");
			boolean auth = root.path("errors").get(0).path("extensions").path("type").asText("").contains("authentication");
			throw new LinearApiException("Linear API error: " + msg, auth);
		}
		return root.path("data");
	}

	private static Transport httpTransport() {
		HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
		return (authorization, body) -> {
			HttpRequest request = HttpRequest.newBuilder(URI.create(ENDPOINT)).timeout(TIMEOUT)
					.header("Content-Type", "application/json").header("Authorization", authorization)
					.POST(HttpRequest.BodyPublishers.ofString(body)).build();
			HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
			return new Response(response.statusCode(), response.body());
		};
	}
}
