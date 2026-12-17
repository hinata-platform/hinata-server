package com.ahmadre.hinata.demo;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.auth.social.AppleToken;
import com.ahmadre.hinata.auth.social.SocialProfile;
import com.ahmadre.hinata.notification.ConnectEnrollment;
import com.ahmadre.hinata.notification.ConnectEnrollmentRepository;
import com.ahmadre.hinata.issue.Issue;
import com.ahmadre.hinata.issue.IssueComment;
import com.ahmadre.hinata.storage.StorageService;
import com.ahmadre.hinata.storage.TestStorage;
import com.ahmadre.hinata.storage.UploadGate;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectRepository;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.setup.SettingsService;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.SocialAccounts;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import com.ahmadre.hinata.user.UserService;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The review instance the app stores send their reviewers to (HP-82): the {@code prod} profile
 * together with {@code demo}, as it runs live, against a real MongoDB.
 *
 * <p>The methods build on each other in the order given: seed, a reviewer signing in with Apple,
 * the scheduled reset, the review accounts put back after a reviewer changed them, and last the
 * mark taken away. OpenFLE's key cache is off, so every encrypted value is read with the data keys
 * as they are stored, as after a restart.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false",
		"hinata.demo.seed=true",
		"hinata.demo.admin-password=" + DemoReviewInstanceIntegrationTest.ADMIN_PASSWORD,
		"hinata.demo.reviewer-password=" + DemoReviewInstanceIntegrationTest.REVIEWER_PASSWORD,
		"hinata.demo.moderator-password=" + DemoReviewInstanceIntegrationTest.MODERATOR_PASSWORD,
		"hinata.demo.email-domain=example.com",
		"hinata.demo.join-projects=HIN",
		"hinata.demo.reset-cron=0 0 4 * * *",
		"hinata.demo.reset-zone=Europe/Berlin",
		"hinata.demo.moderation-contact=moderation@example.org",
		"hinata.demo.imprint-url=https://example.org/imprint",
		"hinata.storage.bucket=hinata-demo",
		"hinata.ics.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
		"openfle.key-cache-ttl=0s"
})
@ActiveProfiles({"prod", "demo"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@RecordApplicationEvents
@ExtendWith(OutputCaptureExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DemoReviewInstanceIntegrationTest {

	static final String ADMIN_PASSWORD = "probe-admin-AT7k2q";
	static final String REVIEWER_PASSWORD = "probe-reviewer-Lw93xd";
	static final String MODERATOR_PASSWORD = "probe-moderator-Qe58vb";

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	/** What the store holds, by key. */
	static final Map<String, StorageService.StoredObject> OBJECTS = new ConcurrentHashMap<>();

	@TestConfiguration
	static class Store {
		@Bean
		@Primary
		StorageService demoStorage(UploadGate gate) {
			return TestStorage.inMemory(gate, OBJECTS);
		}
	}

	@Autowired
	private MongoTemplate mongo;
	@Autowired
	private UserRepository users;
	@Autowired
	private ProjectRepository projects;
	@Autowired
	private PasswordEncoder passwordEncoder;
	@Autowired
	private SettingsService settings;
	@Autowired
	private SocialAccounts socialAccounts;
	@Autowired
	private DemoSeeder seeder;
	@Autowired
	private DemoReset reset;
	@Autowired
	private ApplicationEvents events;
	@Autowired
	private ConnectEnrollmentRepository enrollments;
	@Autowired
	private MockMvc mvc;

	private User user(String username) {
		return users.findByUsernameIgnoreCase(username).orElseThrow();
	}

	private Project hin() {
		return projects.findByKeyIgnoreCase("HIN").orElseThrow();
	}

	private static SocialProfile apple(String subject, String email) {
		return new SocialProfile("apple", "https://appleid.apple.com", subject, email, true, true, "Ada Reviewer",
				null, "v1.sealed", "com.ahmadre.hinata");
	}

	@Test
	@Order(1)
	@DisplayName("the review accounts sign in with the configured passwords, as a member and a moderator")
	void reviewAccounts(CapturedOutput output) {
		User reviewer = user(DemoReviewSeed.REVIEWER);
		User moderator = user(DemoReviewSeed.MODERATOR);
		User admin = user("admin");

		assertThat(reviewer.getRoles()).containsExactly(Role.MEMBER);
		assertThat(moderator.getRoles()).containsExactlyInAnyOrder(Role.MODERATOR, Role.MEMBER);
		assertThat(passwordEncoder.matches(REVIEWER_PASSWORD, reviewer.getPasswordHash())).isTrue();
		assertThat(passwordEncoder.matches(MODERATOR_PASSWORD, moderator.getPasswordHash())).isTrue();
		assertThat(passwordEncoder.matches(ADMIN_PASSWORD, admin.getPasswordHash())).isTrue();
		// The personas nobody signs in with do not share the local demo password under prod.
		assertThat(passwordEncoder.matches(DemoSeeder.DEMO_PASSWORD, user("lena").getPasswordHash())).isFalse();

		assertThat(List.of(reviewer, moderator)).allSatisfy(account -> {
			assertThat(account.isEmailVerified()).isTrue();
			assertThat(account.isActive()).isTrue();
			assertThat(account.getNotificationPreferences().isEmailEnabled()).isFalse();
		});
		assertThat(users.findAll()).allSatisfy(account -> assertThat(account.getEmail()).endsWith("@example.com"));
		assertThat(hin().getMemberIds()).contains(reviewer.getId(), moderator.getId());

		assertThat(output.getAll()).doesNotContain(ADMIN_PASSWORD, REVIEWER_PASSWORD, MODERATOR_PASSWORD,
				DemoSeeder.DEMO_PASSWORD);
		assertThat(mongo.getCollection(DemoMarker.COLLECTION).countDocuments()).isEqualTo(1);
	}

	@Test
	@Order(2)
	@DisplayName("both review accounts sign in over HTTP in one step, with their roles")
	void reviewAccountsSignIn() throws Exception {
		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
						.content("{\"identifier\":\"reviewer\",\"password\":\"" + REVIEWER_PASSWORD + "\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.mfaRequired").value(false))
				.andExpect(jsonPath("$.user.roles", containsInAnyOrder("MEMBER")));
		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
						.content("{\"identifier\":\"moderator\",\"password\":\"" + MODERATOR_PASSWORD + "\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.user.roles", containsInAnyOrder("MODERATOR", "MEMBER")));
	}

	@Test
	@Order(3)
	@DisplayName("Apple and Google are on without approval, self-registration off, moderation contact set")
	void signInSettings() {
		ServerSettings stored = settings.get();

		assertThat(stored.getApp().getSocialAppleEnabled()).isTrue();
		assertThat(stored.getApp().getSocialGoogleEnabled()).isTrue();
		assertThat(stored.getApp().getRequireAdminApproval()).isFalse();
		assertThat(stored.getApp().getRegistrationEnabled()).isFalse();
		assertThat(stored.getApp().getLocalAuthEnabled()).isTrue();
		assertThat(stored.getApp().getSocialAllowedDomains()).isEmpty();
		assertThat(stored.getModeration().getContactEmail()).isEqualTo("moderation@example.org");
		assertThat(stored.getModeration().getImprintUrl()).isEqualTo("https://example.org/imprint");
	}

	@Test
	@Order(4)
	@DisplayName("a comment worth reporting waits on the issue")
	void aCommentToReport() {
		IssueComment spam = mongo.findOne(Query.query(
				Criteria.where("text").is(DemoReviewSeed.SPAM_COMMENT)),
				IssueComment.class);

		assertThat(spam).isNotNull();
		assertThat(spam.getAuthorId()).isEqualTo(user("jonas").getId());
	}

	@Test
	@Order(5)
	@DisplayName("a voice message and a file wait on the same issue, stored")
	void aVoiceMessageAndAFile() {
		Issue issue = mongo.findOne(Query.query(Criteria.where("title").is(DemoReviewSeed.MODERATION_ISSUE)),
				Issue.class);
		IssueComment voice = mongo.findOne(Query.query(Criteria.where("issueId").is(issue.getId())
				.and("type").is(IssueComment.Type.VOICE.name())), IssueComment.class);

		assertThat(voice).isNotNull();
		assertThat(voice.getVoice().getContentType()).isEqualTo("audio/wav");
		assertThat(OBJECTS).containsKey(voice.getVoice().getObjectKey());
		assertThat(issue.getAttachments()).singleElement().satisfies(file -> {
			assertThat(file.getFileName()).isEqualTo(DemoReviewSeed.ATTACHMENT_NAME);
			assertThat(OBJECTS).containsKey(file.getObjectKey());
		});
	}

	@Test
	@Order(6)
	@DisplayName("a first sign-in with Apple comes in without approval and joins HIN")
	void aReviewerSignsInWithApple() {
		User created = socialAccounts.signIn(apple("demo-sub-1", "ada@privaterelay.appleid.com"), null);

		assertThat(created.isActive()).isTrue();
		assertThat(created.isAwaitingApproval()).isFalse();
		assertThat(created.getRoles()).containsExactly(Role.MEMBER);
		assertThat(hin().getMemberIds()).contains(created.getId());
		assertThat(events.stream(UserService.UserJoinedEvent.class))
				.anySatisfy(event -> assertThat(event.userId()).isEqualTo(created.getId()));
	}

	@Test
	@Order(7)
	@DisplayName("the reset waits for an active reviewer, runs within a day, and leaves the instance's own state alone")
	void theScheduledReset() {
		User reviewer = socialAccounts.signIn(apple("demo-sub-1", "ada@privaterelay.appleid.com"), null);
		Instant due = reset.due().orElseThrow();
		mongo.getCollection("sessions").insertOne(new Document("userId", reviewer.getId())
				.append("lastActiveAt", Date.from(due.plus(Duration.ofMinutes(5))))
				.append("expiresAt", Date.from(due.plus(Duration.ofDays(30)))));
		// What a reset must never touch, with something in it to compare.
		mongo.getCollection("connect_enrollment").insertOne(new Document("_id", "probe").append("serverId", "probe-server"));
		mongo.getCollection("social_key").insertOne(new Document("_id", "probe").append("kid", "k1"));
		mongo.getCollection("hinata_key_rotations").insertOne(new Document("_id", "probe").append("at", 1));
		// Encrypted values in collections the reset keeps, written as the server writes them.
		ConnectEnrollment enrollment = new ConnectEnrollment();
		enrollment.setServerId("demo-server");
		enrollment.setSecret("probe-connect-secret");
		enrollments.save(enrollment);
		AppleToken grant = new AppleToken();
		grant.setUserId("kept-grant");
		grant.setClientId("com.ahmadre.hinata");
		grant.setSealed("v1.probe-sealed-grant");
		grant.setCreatedAt(Instant.now());
		String grantId = mongo.save(grant).getId();
		assertThat(mongo.getCollection("openfle_keys").countDocuments()).isPositive();
		Map<String, List<Document>> kept = snapshot();
		OBJECTS.put("attachments/left-by-a-reviewer", new StorageService.StoredObject(new byte[] {1}, "text/plain"));
		java.util.Set<String> before = java.util.Set.copyOf(OBJECTS.keySet());
		User reviewerAccount = user(DemoReviewSeed.REVIEWER);

		assertThat(reset.tick(due.minusSeconds(60))).as("not due yet").isFalse();
		assertThat(reset.tick(due.plus(Duration.ofMinutes(30)))).as("held back by the active reviewer").isFalse();
		assertThat(users.findById(reviewer.getId())).isPresent();

		assertThat(reset.tick(due.plus(Duration.ofHours(25)))).as("forced after a day").isTrue();

		assertThat(users.findById(reviewer.getId())).isEmpty();
		assertThat(users.findByUsernameIgnoreCase(DemoReviewSeed.REVIEWER)).get()
				.satisfies(account -> {
					assertThat(account.getId()).isNotEqualTo(reviewerAccount.getId());
					assertThat(passwordEncoder.matches(REVIEWER_PASSWORD, account.getPasswordHash())).isTrue();
				});
		assertThat(hin().getMemberIds()).contains(user(DemoReviewSeed.REVIEWER).getId());
		assertThat(mongo.getCollection("sessions").countDocuments()).isZero();
		assertThat(events.stream(UserService.UserDeletedEvent.class))
				.anySatisfy(event -> assertThat(event.userId()).isEqualTo(reviewer.getId()));
		assertThat(snapshot()).isEqualTo(kept);
		assertThat(enrollments.findById(ConnectEnrollment.SINGLETON_ID)).get()
				.satisfies(stored -> assertThat(stored.getSecret()).isEqualTo("probe-connect-secret"));
		assertThat(mongo.findById(grantId, AppleToken.class).getSealed()).isEqualTo("v1.probe-sealed-grant");
		assertThat(OBJECTS).as("the bucket emptied, then the sample files stored again").isNotEmpty()
				.doesNotContainKeys(before.toArray(String[]::new));
		assertThat(mongo.getCollection(DemoMarker.COLLECTION).find().first().getDate("resetAt")).isNotNull();
		// The next reset is the following night.
		assertThat(reset.due().orElseThrow()).isAfter(due.plus(Duration.ofHours(25)));
	}

	@Test
	@Order(8)
	@DisplayName("a review account a reviewer deleted, gave a new password or put behind 2FA is back on the next tick")
	void theReviewAccountsStayUsable() throws Exception {
		User reviewer = user(DemoReviewSeed.REVIEWER);
		reviewer.setPasswordHash(passwordEncoder.encode("changed-by-a-reviewer"));
		reviewer.setTotpEnabled(true);
		reviewer.setTotpEnabledAt(Instant.now());
		reviewer.setTotpSecret("JBSWY3DPEHPK3PXP");
		reviewer.setRecoveryCodeHashes(new ArrayList<>(List.of(passwordEncoder.encode("recovery-code"))));
		users.save(reviewer);
		users.deleteById(user(DemoReviewSeed.MODERATOR).getId());
		Instant due = reset.due().orElseThrow();

		reset.tick();

		assertThat(reset.due()).as("the tick did not reset").contains(due);
		User repaired = user(DemoReviewSeed.REVIEWER);
		assertThat(repaired.getId()).isEqualTo(reviewer.getId());
		assertThat(passwordEncoder.matches(REVIEWER_PASSWORD, repaired.getPasswordHash())).isTrue();
		assertThat(repaired.isTotpEnabled()).isFalse();
		assertThat(repaired.getTotpSecret()).isNull();
		assertThat(repaired.getRecoveryCodeHashes()).isEmpty();
		User moderator = user(DemoReviewSeed.MODERATOR);
		assertThat(moderator.getRoles()).containsExactlyInAnyOrder(Role.MODERATOR, Role.MEMBER);
		assertThat(moderator.isEmailVerified()).isTrue();
		assertThat(hin().getMemberIds()).contains(moderator.getId());
		reviewAccountsSignIn();
	}

	@Test
	@Order(9)
	@DisplayName("without the demo mark neither the seed nor the reset touch the database")
	void withoutTheMarkNothingHappens() {
		mongo.getCollection(DemoMarker.COLLECTION).deleteMany(new Document());
		long accounts = users.count();
		mongo.getCollection("projects").deleteMany(new Document());

		seeder.seed();
		assertThat(projects.count()).as("not seeded into a database that holds accounts").isZero();
		assertThat(reset.due()).isEmpty();
		assertThat(reset.tick(Instant.now().plus(Duration.ofDays(3)))).isFalse();
		reset.reset(Instant.now());
		assertThat(users.count()).isEqualTo(accounts);
	}

	/** Every document of the collections a reset keeps, server settings included. */
	private Map<String, List<Document>> snapshot() {
		Map<String, List<Document>> all = new LinkedHashMap<>();
		for (String name : reset.kept()) {
			if (DemoMarker.COLLECTION.equals(name)) {
				// The mark keeps its first date; the reset adds when it ran.
				all.put(name, mongo.getCollection(name).find().map(doc -> new Document("_id", doc.get("_id"))
						.append("seededAt", doc.get("seededAt"))).into(new ArrayList<>()));
				continue;
			}
			if ("server_settings".equals(name)) {
				// Saved again with the same values: only the time of the save moves.
				all.put(name, mongo.getCollection(name).find().map(doc -> {
					doc.remove("updatedAt");
					return doc;
				}).into(new ArrayList<>()));
				continue;
			}
			all.put(name, mongo.getCollection(name).find().into(new ArrayList<>()));
		}
		return all;
	}
}
