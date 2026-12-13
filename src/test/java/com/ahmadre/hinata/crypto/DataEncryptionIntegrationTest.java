package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.mailingest.IngestConnection;
import com.ahmadre.hinata.notification.ConnectEnrollment;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.user.User;
import org.bson.Document;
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

import java.util.Arrays;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * With {@code HINATA_DATA_SECRET} set, every field in {@link EncryptedFields} lands in
 * MongoDB encrypted and comes back as plaintext, nested settings included; plaintext
 * stored before is still read and is carried over once.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false",
		"hinata.data-secret=" + DataCipherTest.KEY
})
@Testcontainers(disabledWithoutDocker = true)
class DataEncryptionIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private DataSecretMigration migration;
	@Autowired private DataCipher cipher;

	@BeforeEach
	void empty() {
		for (String collection : new String[] {"users", "ingest_connections", "connect_enrollment"}) {
			mongo.remove(new Query(), collection);
		}
		mongo.remove(new Query(), "server_settings");
	}

	@Test
	void everyField_isStoredEncrypted_andReadBackAsPlaintext() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada")
				.totpSecret("TOTPSECRETBASE32").totpPendingSecret("PENDINGBASE32").build());
		mongo.save(settingsWithEverySecret());
		mongo.save(IngestConnection.builder().id("c1").name("Inbox").host("imap.example.org").password("imap-pw").build());
		ConnectEnrollment enrollment = new ConnectEnrollment();
		enrollment.setSecret("gateway-hmac-secret");
		mongo.save(enrollment);

		for (EncryptedFields.Field field : EncryptedFields.ALL) {
			String raw = rawValue(field);
			assertThat(raw).as(field.id()).startsWith("v1:");
			assertThat(cipher.decrypt(raw, field.id())).as(field.id()).isEqualTo(expectedPlain(field));
		}
		User user = mongo.findById("u1", User.class);
		assertThat(user.getTotpSecret()).isEqualTo("TOTPSECRETBASE32");
		assertThat(user.getTotpPendingSecret()).isEqualTo("PENDINGBASE32");
		ServerSettings settings = mongo.findById(ServerSettings.SINGLETON_ID, ServerSettings.class);
		assertThat(settings.getSmtp().getPassword()).isEqualTo("settings.smtp.password-plain");
		assertThat(settings.getGitIntegration().getTokenSecret()).isEqualTo("settings.gitIntegration.tokenSecret-plain");
		assertThat(settings.getLdap().getManagerPassword()).isEqualTo("settings.ldap.managerPassword-plain");
		assertThat(mongo.findById("c1", IngestConnection.class).getPassword()).isEqualTo("imap-pw");
		assertThat(mongo.findById(ConnectEnrollment.SINGLETON_ID, ConnectEnrollment.class).getSecret())
				.isEqualTo("gateway-hmac-secret");
	}

	@Test
	void plaintextStoredBefore_isRead_andCarriedOverOnce() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada").build());
		setRaw("users", "u1", "totpSecret", "OLDTOTP");
		mongo.insert(new Document("_id", ServerSettings.SINGLETON_ID)
				.append("smtp", new Document("host", "mail.example.org").append("password", "old-smtp"))
				.append("ldap", new Document("managerPassword", "")), "server_settings");

		assertThat(mongo.findById("u1", User.class).getTotpSecret()).isEqualTo("OLDTOTP");

		Map<String, Integer> first = migration.migrate();

		assertThat(first).containsEntry("user.totpSecret", 1).containsEntry("settings.smtp.password", 1)
				.containsEntry("settings.ldap.managerPassword", 0);
		assertThat(first.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(2);
		String raw = mongo.findById("u1", Document.class, "users").getString("totpSecret");
		assertThat(raw).startsWith("v1:");
		assertThat(mongo.findById("u1", User.class).getTotpSecret()).isEqualTo("OLDTOTP");
		assertThat(mongo.findById(ServerSettings.SINGLETON_ID, ServerSettings.class).getSmtp().getPassword())
				.isEqualTo("old-smtp");
		assertThat(mongo.findById(ServerSettings.SINGLETON_ID, Document.class, "server_settings")
				.get("ldap", Document.class).getString("managerPassword")).isEmpty();

		Map<String, Integer> second = migration.migrate();

		assertThat(second.values()).containsOnly(0);
		assertThat(mongo.findById("u1", Document.class, "users").getString("totpSecret")).isEqualTo(raw);
	}

	@Test
	void aValueCopiedIntoAnotherField_doesNotDecryptThere() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada").totpSecret("TOTPSECRETBASE32").build());
		String raw = mongo.findById("u1", Document.class, "users").getString("totpSecret");
		mongo.save(User.builder().id("u2").username("eve").email("eve@example.org").displayName("Eve").build());
		setRaw("users", "u2", "totpPendingSecret", raw);

		assertThatThrownBy(() -> mongo.findById("u2", User.class))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("user.totpPendingSecret");
	}

	private static ServerSettings settingsWithEverySecret() {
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
		return settings;
	}

	private static String plain(String id) {
		return id + "-plain";
	}

	private static String expectedPlain(EncryptedFields.Field field) {
		return switch (field.id()) {
			case "user.totpSecret" -> "TOTPSECRETBASE32";
			case "user.totpPendingSecret" -> "PENDINGBASE32";
			case "ingestConnection.password" -> "imap-pw";
			case "connectEnrollment.secret" -> "gateway-hmac-secret";
			default -> plain(field.id());
		};
	}

	/** Writes [value] as it is, past the mapping, the way an older server stored it. */
	private void setRaw(String collection, String id, String path, String value) {
		mongo.updateFirst(new Query(Criteria.where("_id").is(id)), Update.update(path, value), collection);
	}

	private String rawValue(EncryptedFields.Field field) {
		Document document = mongo.findOne(new Query(), Document.class, field.collection());
		assertThat(document).as(field.collection()).isNotNull();
		return document.getEmbedded(Arrays.asList(field.path().split("\\.")), String.class);
	}
}
