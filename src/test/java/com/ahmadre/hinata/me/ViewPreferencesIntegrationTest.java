package com.ahmadre.hinata.me;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How a person last looked at each page (HP-39), as the app reads and writes it: over real HTTP,
 * because the shapes are Jackson's, and against a real Mongo, because the writes are field paths.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class ViewPreferencesIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	private static final String PASSWORD = "Ansicht-Test-2026!";
	private static final ObjectMapper JSON = new ObjectMapper();

	@Autowired
	private UserRepository users;
	@Autowired
	private MongoTemplate mongo;
	@Autowired
	private PasswordEncoder passwords;
	@Autowired
	private ViewPreferenceService service;
	@Autowired
	private com.ahmadre.hinata.migration.ViewPreferenceBoardTopics boardTopics;

	@LocalServerPort
	private int port;

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

	private User lea;
	private String leaToken;
	private String ottoToken;

	@BeforeEach
	void seed() throws Exception {
		for (String collection : List.of("users", "sessions", "migrations")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		lea = account("lea");
		account("otto");
		leaToken = login("lea");
		ottoToken = login("otto");
	}

	@Test
	void anAccountWithoutChoicesReadsAnEmptyMap() throws Exception {
		JsonNode me = JSON.readTree(send("GET", "/api/v1/me", leaToken, null).body());

		assertThat(me.path("viewPreferences").isObject()).isTrue();
		assertThat(me.path("viewPreferences").size()).isZero();
	}

	@Test
	void aChoiceIsKeptAndComesBackWithTheAccount() throws Exception {
		HttpResponse<String> saved = send("PATCH", "/api/v1/me/view-preferences", leaToken,
				"{\"board:grouping\":\"epic\",\"issues:sort\":\"priorityDesc\"}");

		assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
		assertThat(JSON.readTree(saved.body()).path("board:grouping").asText()).isEqualTo("epic");

		JsonNode me = JSON.readTree(send("GET", "/api/v1/me", leaToken, null).body());
		assertThat(me.path("viewPreferences").path("board:grouping").asText()).isEqualTo("epic");
		assertThat(me.path("viewPreferences").path("issues:sort").asText()).isEqualTo("priorityDesc");
		JsonNode own = JSON.readTree(send("GET", "/api/v1/me/view-preferences", leaToken, null).body());
		assertThat(own.path("issues:sort").asText()).isEqualTo("priorityDesc");
	}

	@Test
	void aWriteLeavesTheKeysItDoesNotNameAndNullForgetsOne() throws Exception {
		send("PATCH", "/api/v1/me/view-preferences", leaToken, "{\"gantt:zoom\":\"month\",\"time:view\":\"calendar\"}");

		HttpResponse<String> next = send("PATCH", "/api/v1/me/view-preferences", leaToken,
				"{\"gantt:zoom\":null,\"shifts:span\":\"month\"}");

		JsonNode body = JSON.readTree(next.body());
		assertThat(body.has("gantt:zoom")).isFalse();
		assertThat(body.path("time:view").asText()).isEqualTo("calendar");
		assertThat(body.path("shifts:span").asText()).isEqualTo("month");
	}

	@Test
	void twoDevicesWritingAtOnceKeepEachOthersChoice() throws Exception {
		// The second device read the account before the first one wrote: its write must still
		// leave the first one's key alone, which only a per-key update does.
		send("PATCH", "/api/v1/me/view-preferences", leaToken, "{\"gantt:zoom\":\"month\"}");
		send("PATCH", "/api/v1/me/view-preferences", login("lea"), "{\"issues:grouping\":\"state\"}");

		JsonNode me = JSON.readTree(send("GET", "/api/v1/me", leaToken, null).body());
		assertThat(me.path("viewPreferences").path("gantt:zoom").asText()).isEqualTo("month");
		assertThat(me.path("viewPreferences").path("issues:grouping").asText()).isEqualTo("state");
	}

	@Test
	void oneAccountsChoicesAreNobodyElses() throws Exception {
		send("PATCH", "/api/v1/me/view-preferences", leaToken, "{\"gantt:zoom\":\"month\"}");

		JsonNode otto = JSON.readTree(send("GET", "/api/v1/me", ottoToken, null).body());
		assertThat(otto.path("viewPreferences").size()).isZero();
	}

	@Test
	void aKeyThatWouldBeAFieldPathIsRefusedAndWritesNothing() throws Exception {
		for (String body : List.of("{\"a.b\":\"x\"}", "{\"$set\":\"x\"}", "{\"board:x\":\"a b\"}",
				"{\"Board\":\"x\"}", "{\"board\":\"" + "x".repeat(49) + "\"}", "{}")) {
			HttpResponse<String> refused = send("PATCH", "/api/v1/me/view-preferences", leaToken, body);
			assertThat(refused.statusCode()).as(body).isEqualTo(400);
		}
		Document stored = mongo.getCollection("users").find(new Document("_id",
				new org.bson.types.ObjectId(lea.getId()))).first();
		assertThat(stored).isNotNull();
		assertThat(stored.get("viewPreferences")).isNull();
	}

	@Test
	void newKeysPastTheBoundAreRefusedButAKnownOneStillChanges() throws Exception {
		Map<String, String> full = new HashMap<>();
		for (int i = 0; i < ViewPreferenceService.MAX_ENTRIES; i++) full.put("page" + i + ":layout", "none");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(lea.getId())),
				new Update().set("viewPreferences", full), User.class);

		HttpResponse<String> refused = send("PATCH", "/api/v1/me/view-preferences", leaToken,
				"{\"gantt:zoom\":\"month\"}");
		HttpResponse<String> changed = send("PATCH", "/api/v1/me/view-preferences", leaToken,
				"{\"page1:layout\":\"epic\"}");

		assertThat(refused.statusCode()).isEqualTo(409);
		assertThat(changed.statusCode()).isEqualTo(200);
		assertThat(JSON.readTree(changed.body()).path("page1:layout").asText()).isEqualTo("epic");
	}

	@Test
	void theBoundHoldsAgainstARequestThatReadTheAccountBeforeAnotherFilledIt() {
		// The request's own copy of the account is empty; the document filled up meanwhile.
		User stale = users.findById(lea.getId()).orElseThrow();
		Map<String, String> full = new HashMap<>();
		for (int i = 0; i < ViewPreferenceService.MAX_ENTRIES; i++) full.put("page" + i + ":layout", "none");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(lea.getId())),
				new Update().set("viewPreferences", full), User.class);

		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.apply(stale, Map.of("gantt:zoom", "month"))))
				.isInstanceOf(com.ahmadre.hinata.common.ApiException.class);
		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences())
				.hasSize(ViewPreferenceService.MAX_ENTRIES).doesNotContainKey("gantt:zoom");
	}

	@Test
	void theAnswerCarriesTheMapAlone() {
		Map<String, String> answer = service.apply(lea, Map.of("gantt:zoom", "month"));

		assertThat(answer).containsExactly(Map.entry("gantt:zoom", "month"));
		assertThat(users.findById(lea.getId()).orElseThrow().getEmail()).isEqualTo("lea@example.org");
	}

	@Test
	void theChoicesAreInThePersonsOwnDataExport() throws Exception {
		send("PATCH", "/api/v1/me/view-preferences", leaToken, "{\"gantt:zoom\":\"month\"}");

		HttpResponse<String> export = send("GET", "/api/v1/me/export", leaToken, null);

		assertThat(export.statusCode()).as(export.body()).isEqualTo(200);
		assertThat(JSON.readTree(export.body()).path("viewPreferences").path("gantt:zoom").asText())
				.isEqualTo("month");
	}

	@Test
	void anAnonymousCallerIsTurnedAway() throws Exception {
		assertThat(send("PATCH", "/api/v1/me/view-preferences", null, "{\"gantt:zoom\":\"month\"}").statusCode())
				.isEqualTo(401);
	}

	@Test
	void aRequestThatForgetsAsManyAsItAddsPassesAtTheBound() throws Exception {
		fill(lea);

		HttpResponse<String> swapped = send("PATCH", "/api/v1/me/view-preferences", leaToken,
				"{\"page0:layout\":null,\"gantt:zoom\":\"month\"}");

		assertThat(swapped.statusCode()).as(swapped.body()).isEqualTo(200);
		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences())
				.hasSize(ViewPreferenceService.MAX_ENTRIES).containsEntry("gantt:zoom", "month")
				.doesNotContainKey("page0:layout");
	}

	@Test
	void forgettingAKeyTheAccountDoesNotHoldMakesNoRoom() {
		// The request's own copy of the account is empty: only the document as it is counts.
		User stale = users.findById(lea.getId()).orElseThrow();
		fill(lea);

		Map<String, String> notHeld = new HashMap<>(Map.of("gantt:zoom", "month"));
		notHeld.put("page999:layout", null);
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> service.apply(stale, notHeld)))
				.isInstanceOf(com.ahmadre.hinata.common.ApiException.class);
		Map<String, String> swapped = new HashMap<>(Map.of("gantt:zoom", "month"));
		swapped.put("page0:layout", null);
		assertThat(service.apply(stale, swapped)).hasSize(ViewPreferenceService.MAX_ENTRIES)
				.containsEntry("gantt:zoom", "month");
	}

	@Test
	void aBoardChoiceAnOlderAppNamesByItsBoardIsKeptPerTopicAndComesBack() throws Exception {
		HttpResponse<String> chosen = send("PATCH", "/api/v1/me/view-preferences", leaToken,
				"{\"board:b1:grouping\":\"epic\"}");

		assertThat(chosen.statusCode()).as(chosen.body()).isEqualTo(200);
		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences())
				.containsExactly(Map.entry("board:grouping", "epic"));
		// The app reads the answer as what the account holds: its own key is in it.
		JsonNode answer = JSON.readTree(chosen.body());
		assertThat(answer.path("board:b1:grouping").asText()).isEqualTo("epic");
		assertThat(answer.path("board:grouping").asText()).isEqualTo("epic");

		send("PATCH", "/api/v1/me/view-preferences", leaToken, "{\"board:b2:grouping\":null}");
		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences()).isEmpty();
	}

	@Test
	void twoBoardsChoicesOfOneRequestLeaveTheLaterOne() {
		Map<String, String> burst = new java.util.LinkedHashMap<>();
		burst.put("board:b1:view", "timeline");
		burst.put("board:b2:view", null);
		burst.put("board:b3:view", "board");

		service.apply(lea, burst);

		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences())
				.containsExactly(Map.entry("board:view", "board"));
	}

	@Test
	void theUpdateKeepsTheBoardChoicesOncePerTopic() {
		Map<String, String> held = new HashMap<>();
		held.put("board:a:grouping", "epic");
		held.put("board:b:grouping", "epic");
		held.put("board:c:grouping", "assignee");
		held.put("board:a:view", "timeline");
		held.put("board:sprintTab", "planning");
		held.put("board:x:sprintTab", "insights");
		held.put("gantt:zoom", "month");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(lea.getId())),
				new Update().set("viewPreferences", held), User.class);
		User otto = users.findByUsernameIgnoreCase("otto").orElseThrow();
		service.apply(otto, Map.of("issues:sort", "keyAsc"));

		boardTopics.run(null);

		// The most boards' grouping; the view of the one board; the topic already held stays.
		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences()).isEqualTo(Map.of(
				"board:grouping", "epic", "board:view", "timeline", "board:sprintTab", "planning",
				"gantt:zoom", "month"));
		assertThat(users.findById(otto.getId()).orElseThrow().getViewPreferences())
				.isEqualTo(Map.of("issues:sort", "keyAsc"));
	}

	@Test
	void writingATopicForgetsItsEntriesPerBoardLeftOnTheAccount() {
		Map<String, String> held = new HashMap<>(Map.of("board:a:grouping", "epic", "board:b:grouping",
				"assignee", "board:a:view", "timeline"));
		mongo.updateFirst(Query.query(Criteria.where("_id").is(lea.getId())),
				new Update().set("viewPreferences", held), User.class);
		User stale = users.findById(lea.getId()).orElseThrow();

		service.apply(stale, Map.of("board:grouping", "subtask"));

		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences()).isEqualTo(Map.of(
				"board:grouping", "subtask", "board:a:view", "timeline"));
	}

	@Test
	void anAccountPastTheBoundStillChangesWhatItHoldsButAddsNothing() {
		Map<String, String> over = new HashMap<>();
		for (int i = 0; i < ViewPreferenceService.MAX_ENTRIES + 5; i++) over.put("page" + i + ":layout", "none");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(lea.getId())),
				new Update().set("viewPreferences", over), User.class);
		User held = users.findById(lea.getId()).orElseThrow();

		assertThat(service.apply(held, Map.of("page3:layout", "epic"))).containsEntry("page3:layout", "epic");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(
				() -> service.apply(held, Map.of("gantt:zoom", "month"))))
				.isInstanceOf(com.ahmadre.hinata.common.ApiException.class);
	}

	@Test
	void theUpdateBreaksATieByTheSmallerNameSkipsWhatIsNoWordAndRunsOnce() {
		Document held = new Document("board:a:grouping", "epic").append("board:b:grouping", "assignee")
				.append("board:c:view", 7).append("issues:sort", "keyAsc");
		mongo.getCollection("users").updateOne(new Document("_id", new org.bson.types.ObjectId(lea.getId())),
				new Document("$set", new Document("viewPreferences", held)));

		boardTopics.run(null);
		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences())
				.isEqualTo(Map.of("board:grouping", "assignee", "issues:sort", "keyAsc"));

		// A second start finds the marker and leaves a key per board written meanwhile alone.
		mongo.updateFirst(Query.query(Criteria.where("_id").is(lea.getId())),
				new Update().set("viewPreferences.board:d:view", "timeline"), User.class);
		boardTopics.run(null);
		assertThat(users.findById(lea.getId()).orElseThrow().getViewPreferences())
				.containsEntry("board:d:view", "timeline");
	}

	private void fill(User account) {
		Map<String, String> full = new HashMap<>();
		for (int i = 0; i < ViewPreferenceService.MAX_ENTRIES; i++) full.put("page" + i + ":layout", "none");
		mongo.updateFirst(Query.query(Criteria.where("_id").is(account.getId())),
				new Update().set("viewPreferences", full), User.class);
	}

	private User account(String name) {
		return users.save(User.builder().email(name + "@example.org").username(name).displayName(name)
				.passwordHash(passwords.encode(PASSWORD)).roles(Set.of(Role.MEMBER)).active(true).build());
	}

	private String login(String name) throws Exception {
		HttpResponse<String> response = send("POST", "/api/v1/auth/login", null,
				"{\"identifier\":\"" + name + "\",\"password\":\"" + PASSWORD + "\"}");
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return JSON.readTree(response.body()).path("accessToken").asText();
	}

	private HttpResponse<String> send(String method, String path, String bearer, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (body != null) request.header("Content-Type", "application/json");
		if (bearer != null) request.header("Authorization", "Bearer " + bearer);
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}
}
