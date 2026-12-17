package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.git.GitOAuthSession;
import com.ahmadre.hinata.mailingest.IngestConnection;
import com.ahmadre.hinata.auth.social.AppleToken;
import com.ahmadre.hinata.auth.social.SocialLinkCode;
import com.ahmadre.hinata.auth.social.SocialLinkPledge;
import com.ahmadre.hinata.auth.social.SocialKey;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The secret fields go through OpenFLE: stored in format 1 and read back as plaintext.
 * Plaintext and the formats from before OpenFLE are neither read nor rewritten: every
 * installation carried them over with the previous version.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class OpenFleFieldsIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private FieldMigrator migrator;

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
				"projects", "git_oauth_sessions", "social_key", "social_apple_tokens", "social_link_codes",
				"social_link_pledges")) {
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
	void plaintextAndOlderForms_areNeitherReadNorRewritten() throws Exception {
		String olderForm = "v1:" + Base64.getEncoder().encodeToString(new byte[40]);
		String beforeV1 = beforeV1("ghp_main", "a-real-token-secret-of-forty-characters!");
		earlier.insert(new Document("_id", "u1").append("username", "ada")
				.append("totpSecret", olderForm).append("totpPendingSecret", "PENDINGBASE32"), "users");
		earlier.insert(new Document("_id", "p1").append("key", "P1")
				.append("git", new Document("id", "g1").append("encryptedToken", beforeV1)), "projects");

		MigrationReport report = migrator.run();

		assertThat(report.byField().get("user.totpSecret").failed()).isEqualTo(1);
		assertThat(report.byField().get("user.totpPendingSecret").failed()).isEqualTo(1);
		assertThat(report.byField().get("git.token").failed()).isEqualTo(1);
		assertThat(report.byField().values().stream().mapToLong(counts -> counts.encrypted() + counts.converted()).sum())
				.isZero();
		Document user = mongo.findById("u1", Document.class, "users");
		assertThat(user.getString("totpSecret")).isEqualTo(olderForm);
		assertThat(user.getString("totpPendingSecret")).isEqualTo("PENDINGBASE32");
		assertThat(mongo.findById("p1", Document.class, "projects").get("git", Document.class).getString("encryptedToken"))
				.isEqualTo(beforeV1);
		assertThatThrownBy(() -> mongo.findById("u1", User.class)).isInstanceOf(RuntimeException.class);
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
		mongo.save(settings);
		mongo.save(IngestConnection.builder().id("c1").name("Inbox").host("imap.example.org").password("imap-pw").build());
		ConnectEnrollment enrollment = new ConnectEnrollment();
		enrollment.setSecret("gateway-hmac-secret");
		mongo.save(enrollment);
		SocialKey socialKey = new SocialKey();
		socialKey.setPairwiseKey("social-pairwise-key");
		mongo.save(socialKey);
		AppleToken appleToken = new AppleToken();
		appleToken.setId("a1");
		appleToken.setUserId("u1");
		appleToken.setClientId("com.example.app");
		appleToken.setSealed("apple-sealed-grant");
		mongo.save(appleToken);
		mongo.save(SocialLinkCode.builder().code("l1").challenge("c").provider("apple").subject("pw-ada")
				.email("ada@privaterelay.appleid.com").name("Ada").appleRefreshToken("apple-link-grant")
				.createdAt(java.time.Instant.now()).build());
		mongo.save(SocialLinkPledge.builder().hash("h1").accountId("u1").provider("apple").subject("pw-ada")
				.appleRefreshToken("apple-pledge-grant").createdAt(java.time.Instant.now()).build());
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
		assertThat(mongo.findById("c1", IngestConnection.class).getPassword()).isEqualTo("imap-pw");
		assertThat(mongo.findById(ConnectEnrollment.SINGLETON_ID, ConnectEnrollment.class).getSecret())
				.isEqualTo("gateway-hmac-secret");
		assertThat(mongo.findById(SocialKey.SINGLETON_ID, SocialKey.class).getPairwiseKey())
				.isEqualTo("social-pairwise-key");
		assertThat(mongo.findById("a1", AppleToken.class).getSealed()).isEqualTo("apple-sealed-grant");
		SocialLinkCode linkCode = mongo.findById("l1", SocialLinkCode.class);
		assertThat(linkCode.getEmail()).isEqualTo("ada@privaterelay.appleid.com");
		assertThat(linkCode.getName()).isEqualTo("Ada");
		assertThat(linkCode.getAppleRefreshToken()).isEqualTo("apple-link-grant");
		assertThat(mongo.findById("h1", SocialLinkPledge.class).getAppleRefreshToken()).isEqualTo("apple-pledge-grant");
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
