package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.mailingest.IngestConnection;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code HINATA_KMS_ROTATE_DATA_KEYS} rotates every data key once per label: new keys, the stored values
 * encrypted again, the old keys deleted. A label that ran before changes nothing.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class DataKeyRotationIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private DataKeyRotation rotation;

	@BeforeEach
	void empty() {
		for (String collection : List.of("users", "ingest_connections", DataKeyRotation.COLLECTION)) {
			mongo.remove(new Query(), collection);
		}
	}

	@Test
	void run_rotatesEveryDataKey_encryptsTheValuesAgain_andDeletesTheOldKeys() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada")
				.totpSecret("TOTPSECRETBASE32").build());
		mongo.save(IngestConnection.builder().id("c1").name("Inbox").host("imap.example.org").password("imap-pw").build());
		Map<String, Object> before = activeKeysByScope();
		assertThat(before).isNotEmpty();

		DataKeyRotation.Result result = rotation.run("2026-12-14").orElseThrow();

		Map<String, Object> after = activeKeysByScope();
		assertThat(after.keySet()).isEqualTo(before.keySet());
		before.forEach((scope, id) -> assertThat(after.get(scope)).as(scope).isNotEqualTo(id));
		assertThat(mongo.count(new Query(), "openfle_keys")).isEqualTo(after.size());
		assertThat(result.scopes()).isEqualTo(before.size());
		assertThat(result.reencrypted()).isEqualTo(2);
		assertThat(result.retired()).isEqualTo(before.size());
		assertThat(mongo.findById("u1", User.class).getTotpSecret()).isEqualTo("TOTPSECRETBASE32");
		assertThat(mongo.findById("c1", IngestConnection.class).getPassword()).isEqualTo("imap-pw");
	}

	@Test
	void run_withALabelThatRanBefore_changesNothing() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada")
				.totpSecret("TOTPSECRETBASE32").build());
		assertThat(rotation.run("once")).isPresent();
		Map<String, Object> afterFirst = activeKeysByScope();

		assertThat(rotation.run("once")).isEmpty();

		assertThat(activeKeysByScope()).isEqualTo(afterFirst);
		assertThat(rotation.run("twice")).isPresent();
		assertThat(activeKeysByScope().values()).doesNotContainAnyElementsOf(afterFirst.values());
	}

	@Test
	void run_withoutALabel_doesNothing() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada")
				.totpSecret("TOTPSECRETBASE32").build());
		Map<String, Object> before = activeKeysByScope();

		assertThat(rotation.run("")).isEmpty();
		assertThat(rotation.run((String) null)).isEmpty();

		assertThat(activeKeysByScope()).isEqualTo(before);
		assertThat(mongo.count(new Query(), DataKeyRotation.COLLECTION)).isZero();
	}

	private Map<String, Object> activeKeysByScope() {
		return mongo.find(new Query(Criteria.where("state").is("ACTIVE")), Document.class, "openfle_keys").stream()
				.collect(Collectors.toMap(key -> key.getString("scope"), key -> key.get("_id")));
	}
}
