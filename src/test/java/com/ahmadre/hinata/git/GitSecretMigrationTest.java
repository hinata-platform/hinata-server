package com.ahmadre.hinata.git;

import com.ahmadre.hinata.common.TestMongo;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * Old Git secrets are carried over into {@code v1:} in place, wherever a project keeps them,
 * values no key can open are left alone and counted, and a second run finds nothing to do.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false",
		"hinata.git-integration.token-secret=" + GitSecretMigrationTest.SECRET
})
@Testcontainers(disabledWithoutDocker = true)
class GitSecretMigrationTest {

	static final String SECRET = "migration-test-token-secret-of-48-characters!!!!";

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private GitSecretMigration migration;
	@Autowired private TokenCipher cipher;

	private String unreadable;

	@BeforeEach
	void oldValues() throws Exception {
		mongo.remove(new Query(), "projects");
		mongo.remove(new Query(), GitSecretMigration.SESSIONS);
		unreadable = TokenCipherTest.legacyEncrypt("lost", "a-secret-nobody-knows-any-more-at-all");
		String current = cipher.encrypt("ghp_current", TokenCipher.TOKEN);

		mongo.insert(new Document("_id", "p1")
				.append("key", "HP")
				.append("git", new Document("id", "r1")
						.append("encryptedToken", TokenCipherTest.legacyEncrypt("ghp_main", GitIntegrationSettings.DEFAULT_TOKEN_SECRET))
						.append("encryptedWebhookSecret", TokenCipherTest.legacyEncrypt("whsec_main", SECRET)))
				.append("extraRepos", List.of(
						new Document("id", "r2").append("encryptedToken", current),
						new Document("id", "r3")
								.append("encryptedToken", TokenCipherTest.legacyEncrypt("ghp_extra", SECRET))
								.append("encryptedWebhookSecret", unreadable))), "projects");
		mongo.insert(new Document("_id", "p2").append("key", "NOGIT"), "projects");
		mongo.insert(new Document("_id", "s1")
				.append("encryptedToken", TokenCipherTest.legacyEncrypt("gho_session", GitIntegrationSettings.DEFAULT_TOKEN_SECRET)),
				GitSecretMigration.SESSIONS);
		mongo.insert(new Document("_id", "s2").append("status", "PENDING"), GitSecretMigration.SESSIONS);
	}

	@Test
	void migrate_carriesEveryReadableOldValueOverAndLeavesTheRest() {
		GitSecretMigration.Result result = migration.migrate();

		assertThat(result).isEqualTo(new GitSecretMigration.Result(3, 1, 1, 0));
		Document project = mongo.findById("p1", Document.class, "projects");
		Document main = project.get("git", Document.class);
		List<Document> extras = project.getList("extraRepos", Document.class);
		assertThat(open(main.getString("encryptedToken"), TokenCipher.TOKEN)).isEqualTo("ghp_main");
		assertThat(open(main.getString("encryptedWebhookSecret"), TokenCipher.WEBHOOK)).isEqualTo("whsec_main");
		assertThat(open(extras.get(0).getString("encryptedToken"), TokenCipher.TOKEN)).isEqualTo("ghp_current");
		assertThat(open(extras.get(1).getString("encryptedToken"), TokenCipher.TOKEN)).isEqualTo("ghp_extra");
		assertThat(extras.get(1).getString("encryptedWebhookSecret")).isEqualTo(unreadable);
		Document session = mongo.findById("s1", Document.class, GitSecretMigration.SESSIONS);
		assertThat(open(session.getString("encryptedToken"), TokenCipher.OAUTH_SESSION)).isEqualTo("gho_session");
	}

	@Test
	void migrate_aSecondTime_changesNothing() {
		migration.migrate();
		Document before = mongo.findById("p1", Document.class, "projects");

		GitSecretMigration.Result again = migration.migrate();

		assertThat(again).isEqualTo(new GitSecretMigration.Result(0, 1, 0, 0));
		assertThat(mongo.findById("p1", Document.class, "projects")).isEqualTo(before);
	}

	@Test
	void migrate_leavesARepositoryReconnectedInTheNewFormatAlone() {
		mongo.updateFirst(new Query(where("_id").is("p1")),
				Update.update("git.encryptedToken",
						cipher.encrypt("ghp_reconnected", TokenCipher.TOKEN)), "projects");

		migration.migrate();

		Document main = mongo.findById("p1", Document.class, "projects").get("git", Document.class);
		assertThat(open(main.getString("encryptedToken"), TokenCipher.TOKEN)).isEqualTo("ghp_reconnected");
	}

	/** Asserts the value is in the current format before opening it. */
	private String open(String stored, String purpose) {
		assertThat(stored).startsWith("v1:");
		return cipher.decrypt(stored, purpose);
	}
}
