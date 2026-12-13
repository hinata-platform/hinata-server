package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.git.GitOAuthSession;
import com.ahmadre.hinata.git.TokenCipher;
import com.ahmadre.hinata.mailingest.IngestConnection;
import com.ahmadre.hinata.notification.ConnectEnrollment;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.user.User;
import com.ahmadre.openfle.core.format.Envelope;
import com.ahmadre.openfle.mongodb.FieldMigrator;
import com.ahmadre.openfle.mongodb.MigrationReport;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.bson.types.Binary;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The secret fields go through OpenFLE: stored in format 1, read back as plaintext, and
 * every older form (plaintext, {@code v1:} of {@link DataCipher}, both formats of
 * {@link TokenCipher}) is carried over by the migration. A value that is not readable
 * for its field is left exactly as it is.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false",
		"hinata.git-integration.token-secret=" + OpenFleFieldsIntegrationTest.GIT_SECRET
})
@Testcontainers(disabledWithoutDocker = true)
class OpenFleFieldsIntegrationTest {

	static final String GIT_SECRET = "a-real-token-secret-of-forty-characters!";

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private FieldMigrator migrator;
	@Autowired private DataCipher dataCipher;
	@Autowired private TokenCipher tokenCipher;

	/**
	 * Earlier values are already in the database. They go in past the application's client, which refuses
	 * anything but an OpenFLE value for an encrypted field.
	 */
	private static MongoClient rawClient;
	private MongoTemplate earlier;

	@AfterAll
	static void closeRawClient() {
		if (rawClient != null) {
			rawClient.close();
		}
	}

	@BeforeEach
	void empty() {
		if (rawClient == null) {
			rawClient = MongoClients.create(MONGO.getConnectionString());
		}
		earlier = new MongoTemplate(rawClient, mongo.getDb().getName());
		for (String collection : List.of("users", "ingest_connections", "connect_enrollment", "server_settings",
				"projects", "git_oauth_sessions")) {
			mongo.remove(new Query(), collection);
		}
	}

	@Test
	void everyField_isStoredInFormat1_andReadBackAsPlaintext() {
		saveEveryField();

		for (EncryptedFields.Field field : EncryptedFields.ALL) {
			assertThat(raw(field)).as(field.id()).isInstanceOf(Binary.class)
					.extracting(value -> ((Binary) value).getType()).isEqualTo(Envelope.BSON_SUBTYPE);
		}
		Document project = mongo.findById("p1", Document.class, "projects");
		assertThat(project.get("git", Document.class).get("encryptedToken")).isInstanceOf(Binary.class);
		assertThat(project.get("git", Document.class).get("encryptedWebhookSecret")).isInstanceOf(Binary.class);
		assertThat(project.getList("extraRepos", Document.class).get(0).get("encryptedToken")).isInstanceOf(Binary.class);
		assertThat(mongo.findById("s1", Document.class, "git_oauth_sessions").get("encryptedToken")).isInstanceOf(Binary.class);

		assertEveryFieldReadsBack();
	}

	@Test
	void everyOlderForm_isCarriedOver_andReadBack() throws Exception {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada").build());
		earlier.updateFirst(new Query(Criteria.where("_id").is("u1")), new Update()
				.set("totpSecret", dataCipher.encrypt("TOTPSECRETBASE32", "user.totpSecret"))
				.set("totpPendingSecret", "PENDINGBASE32"), "users");
		Document settings = new Document("_id", ServerSettings.SINGLETON_ID);
		for (EncryptedFields.Field field : EncryptedFields.ALL) {
			if (field.collection().equals("server_settings")) {
				String[] path = field.path().split("\\.");
				settings.computeIfAbsent(path[0], _ -> new Document());
				settings.get(path[0], Document.class).append(path[1], dataCipher.encrypt(plain(field.id()), field.id()));
			}
		}
		earlier.insert(settings, "server_settings");
		earlier.insert(new Document("_id", "c1").append("name", "Inbox")
				.append("password", dataCipher.encrypt("imap-pw", "ingestConnection.password")), "ingest_connections");
		earlier.insert(new Document("_id", ConnectEnrollment.SINGLETON_ID)
				.append("secret", dataCipher.encrypt("gateway-hmac-secret", "connectEnrollment.secret")), "connect_enrollment");
		mongo.save(Project.builder().id("p1").key("P1").name("P")
				.git(Project.Git.builder().id("g1").provider("github").build())
				.extraRepos(new ArrayList<>(List.of(Project.Git.builder().id("g2").provider("gitlab").build())))
				.build());
		earlier.updateFirst(new Query(Criteria.where("_id").is("p1")), new Update()
				.set("git.encryptedToken", tokenCipher.encrypt("ghp_main", TokenCipher.TOKEN))
				// The admin override in the settings above is the effective token secret.
				.set("git.encryptedWebhookSecret", beforeV1("whsec_main", plain("settings.gitIntegration.tokenSecret")))
				.set("extraRepos.0.encryptedToken", beforeV1("glpat_extra", "change-me-change-me-change-me-git-tokens")),
				"projects");
		earlier.insert(new Document("_id", "s1").append("projectId", "p1").append("provider", "github")
				.append("encryptedToken", tokenCipher.encrypt("gho_session", TokenCipher.OAUTH_SESSION)), "git_oauth_sessions");

		MigrationReport report = migrator.run();

		assertThat(report.byField().values().stream().mapToLong(MigrationReport.Counts::failed).sum()).isZero();
		assertThat(report.byField().get("user.totpPendingSecret").encrypted()).isEqualTo(1);
		assertThat(report.byField().get("user.totpSecret").converted()).isEqualTo(1);
		assertThat(report.byField().get("git.token").converted()).isEqualTo(2);
		assertThat(report.byField().get("git.webhookSecret").converted()).isEqualTo(1);
		assertThat(report.byField().get("git.oauthSessionToken").converted()).isEqualTo(1);
		assertThat(raw(EncryptedFields.ALL.get(0))).isInstanceOf(Binary.class);
		assertThat(mongo.findById("u1", User.class).getTotpSecret()).isEqualTo("TOTPSECRETBASE32");
		assertThat(mongo.findById("u1", User.class).getTotpPendingSecret()).isEqualTo("PENDINGBASE32");
		ServerSettings read = mongo.findById(ServerSettings.SINGLETON_ID, ServerSettings.class);
		assertThat(read.getSmtp().getPassword()).isEqualTo(plain("settings.smtp.password"));
		assertThat(read.getGitIntegration().getTokenSecret()).isEqualTo(plain("settings.gitIntegration.tokenSecret"));
		assertThat(mongo.findById("c1", IngestConnection.class).getPassword()).isEqualTo("imap-pw");
		assertThat(mongo.findById(ConnectEnrollment.SINGLETON_ID, ConnectEnrollment.class).getSecret())
				.isEqualTo("gateway-hmac-secret");
		Project project = mongo.findById("p1", Project.class);
		assertThat(project.getGit().getToken()).isEqualTo("ghp_main");
		assertThat(project.getGit().getWebhookSecret()).isEqualTo("whsec_main");
		assertThat(project.getExtraRepos().get(0).getToken()).isEqualTo("glpat_extra");
		assertThat(mongo.findById("s1", GitOAuthSession.class).getToken()).isEqualTo("gho_session");

		assertThat(migrator.run().remaining()).isZero();
	}

	@Test
	void aValueThatIsNotReadableForItsField_isLeftAsItIs() throws Exception {
		String dataValueInGitField = dataCipher.encrypt("TOTPSECRETBASE32", "user.totpSecret");
		String gitValueInDataField = tokenCipher.encrypt("ghp_main", TokenCipher.TOKEN);
		String otherField = dataCipher.encrypt("smtp-pw", "settings.smtp.password");
		String underAnotherSecret = beforeV1("ghp_lost", "a-secret-nobody-knows-any-more-at-all");
		earlier.insert(new Document("_id", "u1").append("username", "ada")
				.append("totpSecret", gitValueInDataField).append("totpPendingSecret", otherField), "users");
		earlier.insert(new Document("_id", "p1").append("key", "P1")
				.append("git", new Document("id", "g1").append("encryptedToken", dataValueInGitField)
						.append("encryptedWebhookSecret", underAnotherSecret)), "projects");

		MigrationReport report = migrator.run();

		assertThat(report.byField().get("user.totpSecret").failed()).isEqualTo(1);
		assertThat(report.byField().get("user.totpPendingSecret").failed()).isEqualTo(1);
		assertThat(report.byField().get("git.token").failed()).isEqualTo(1);
		assertThat(report.byField().get("git.webhookSecret").failed()).isEqualTo(1);
		Document user = mongo.findById("u1", Document.class, "users");
		assertThat(user.getString("totpSecret")).isEqualTo(gitValueInDataField);
		assertThat(user.getString("totpPendingSecret")).isEqualTo(otherField);
		Document git = mongo.findById("p1", Document.class, "projects").get("git", Document.class);
		assertThat(git.getString("encryptedToken")).isEqualTo(dataValueInGitField);
		assertThat(git.getString("encryptedWebhookSecret")).isEqualTo(underAnotherSecret);
	}

	private void saveEveryField() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada")
				.totpSecret("TOTPSECRETBASE32").totpPendingSecret("PENDINGBASE32").build());
		ServerSettings settings = new ServerSettings();
		settings.getSmtp().setPassword(plain("settings.smtp.password"));
		settings.getEmailIngest().setPassword(plain("settings.emailIngest.password"));
		settings.getOidc().setClientSecret(plain("settings.oidc.clientSecret"));
		settings.getOauth2().setClientSecret(plain("settings.oauth2.clientSecret"));
		settings.getLdap().setManagerPassword(plain("settings.ldap.managerPassword"));
		settings.getGitIntegration().setGithubClientSecret(plain("settings.gitIntegration.githubClientSecret"));
		settings.getGitIntegration().setGitlabClientSecret(plain("settings.gitIntegration.gitlabClientSecret"));
		settings.getGitIntegration().setBitbucketClientSecret(plain("settings.gitIntegration.bitbucketClientSecret"));
		settings.getGitIntegration().setTokenSecret(plain("settings.gitIntegration.tokenSecret"));
		mongo.save(settings);
		mongo.save(IngestConnection.builder().id("c1").name("Inbox").host("imap.example.org").password("imap-pw").build());
		ConnectEnrollment enrollment = new ConnectEnrollment();
		enrollment.setSecret("gateway-hmac-secret");
		mongo.save(enrollment);
		mongo.save(Project.builder().id("p1").key("P1").name("P")
				.git(Project.Git.builder().id("g1").provider("github").token("ghp_main").webhookSecret("whsec_main").build())
				.extraRepos(new ArrayList<>(List.of(Project.Git.builder().id("g2").provider("gitlab").token("glpat_extra").build())))
				.build());
		mongo.save(GitOAuthSession.builder().state("s1").projectId("p1").provider("github").token("gho_session").build());
	}

	private void assertEveryFieldReadsBack() {
		User user = mongo.findById("u1", User.class);
		assertThat(user.getTotpSecret()).isEqualTo("TOTPSECRETBASE32");
		assertThat(user.getTotpPendingSecret()).isEqualTo("PENDINGBASE32");
		ServerSettings settings = mongo.findById(ServerSettings.SINGLETON_ID, ServerSettings.class);
		assertThat(settings.getSmtp().getPassword()).isEqualTo(plain("settings.smtp.password"));
		assertThat(settings.getEmailIngest().getPassword()).isEqualTo(plain("settings.emailIngest.password"));
		assertThat(settings.getOidc().getClientSecret()).isEqualTo(plain("settings.oidc.clientSecret"));
		assertThat(settings.getOauth2().getClientSecret()).isEqualTo(plain("settings.oauth2.clientSecret"));
		assertThat(settings.getLdap().getManagerPassword()).isEqualTo(plain("settings.ldap.managerPassword"));
		assertThat(settings.getGitIntegration().getGithubClientSecret()).isEqualTo(plain("settings.gitIntegration.githubClientSecret"));
		assertThat(settings.getGitIntegration().getGitlabClientSecret()).isEqualTo(plain("settings.gitIntegration.gitlabClientSecret"));
		assertThat(settings.getGitIntegration().getBitbucketClientSecret()).isEqualTo(plain("settings.gitIntegration.bitbucketClientSecret"));
		assertThat(settings.getGitIntegration().getTokenSecret()).isEqualTo(plain("settings.gitIntegration.tokenSecret"));
		assertThat(mongo.findById("c1", IngestConnection.class).getPassword()).isEqualTo("imap-pw");
		assertThat(mongo.findById(ConnectEnrollment.SINGLETON_ID, ConnectEnrollment.class).getSecret())
				.isEqualTo("gateway-hmac-secret");
		Project project = mongo.findById("p1", Project.class);
		assertThat(project.getGit().getToken()).isEqualTo("ghp_main");
		assertThat(project.getGit().getWebhookSecret()).isEqualTo("whsec_main");
		assertThat(project.getExtraRepos().get(0).getToken()).isEqualTo("glpat_extra");
		assertThat(mongo.findById("s1", GitOAuthSession.class).getToken()).isEqualTo("gho_session");
	}

	private Object raw(EncryptedFields.Field field) {
		Document document = mongo.findOne(new Query(), Document.class, field.collection());
		Object value = document;
		for (String part : field.path().split("\\.")) {
			value = ((Document) value).get(part);
		}
		return value;
	}

	private static String plain(String id) {
		return id + "-plain";
	}

	/** Git secrets before {@code v1:}: Base64(iv ‖ ciphertext ‖ tag), key SHA-256 of the bare secret, no associated data. */
	private static String beforeV1(String plaintext, String secret) throws Exception {
		byte[] iv = new byte[12];
		new SecureRandom().nextBytes(iv);
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.ENCRYPT_MODE,
				new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)), "AES"),
				new GCMParameterSpec(128, iv));
		byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
		return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
	}
}
