package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.setup.ServerSettings;
import com.ahmadre.hinata.user.User;
import org.bson.Document;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Without {@code HINATA_DATA_SECRET} secrets are stored as before, and an encrypted one is refused, not guessed. */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false",
		"hinata.data-secret="
})
@Testcontainers(disabledWithoutDocker = true)
class DataEncryptionWithoutKeyIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;

	@Test
	void withoutAKey_secretsAreStoredAsBefore() {
		ServerSettings settings = new ServerSettings();
		settings.getSmtp().setPassword("smtp-pw");
		mongo.save(settings);
		mongo.save(User.builder().id("plain").username("plain").email("plain@example.org").displayName("P")
				.totpSecret("TOTPSECRETBASE32").build());

		assertThat(mongo.findById(ServerSettings.SINGLETON_ID, Document.class, "server_settings")
				.get("smtp", Document.class).getString("password")).isEqualTo("smtp-pw");
		assertThat(mongo.findById("plain", Document.class, "users").getString("totpSecret")).isEqualTo("TOTPSECRETBASE32");
		assertThat(mongo.findById("plain", User.class).getTotpSecret()).isEqualTo("TOTPSECRETBASE32");
	}

	@Test
	void withoutAKey_anEncryptedValueIsRefused() {
		String encrypted = new DataCipher(DataCipherTest.KEY).encrypt("TOTPSECRETBASE32", "user.totpSecret");
		mongo.save(User.builder().id("enc").username("enc").email("enc@example.org").displayName("E").build());
		mongo.updateFirst(new Query(Criteria.where("_id").is("enc")), Update.update("totpSecret", encrypted), "users");

		assertThatThrownBy(() -> mongo.findById("enc", User.class))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("HINATA_DATA_SECRET");
	}
}
