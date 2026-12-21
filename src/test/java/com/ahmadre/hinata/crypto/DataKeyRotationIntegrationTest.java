package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.mailingest.IngestConnection;
import com.ahmadre.hinata.notification.DeviceToken;
import com.ahmadre.hinata.notification.DeviceTokenRepository;
import com.ahmadre.hinata.user.User;
import com.ahmadre.openfle.core.key.FieldStateSeal;
import com.ahmadre.openfle.core.key.KeyChangeInProgressException;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code HINATA_KMS_ROTATE_DATA_KEYS} rotates every data key once per label: new keys, the stored values
 * encrypted again, the old keys deleted. The key of the queryable fields ({@code default/det}) is replaced in two
 * steps: the run begins it, and the scheduled finish completes it once every instance has seen the new key
 * ({@link QueryableKeyChangeIntegrationTest}). Labels that ran before: {@link DataKeyRotationLabelIntegrationTest}.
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
	@Autowired private DeviceTokenRepository devices;

	private static final String QUERYABLE = "default/det";

	@BeforeEach
	void empty() {
		for (String collection : List.of("users", "ingest_connections", "device_tokens", DataKeyRotation.COLLECTION)) {
			mongo.remove(new Query(), collection);
		}
	}

	@Test
	void run_rotatesEveryDataKey_encryptsTheValuesAgain_andDeletesTheOldKeys() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada")
				.totpSecret("TOTPSECRETBASE32").build());
		mongo.save(IngestConnection.builder().id("c1").name("Inbox").host("imap.example.org").password("imap-pw").build());
		Map<String, Object> before = activeKeysByScope();
		assertThat(before).containsKey(QUERYABLE).containsKey(FieldStateSeal.SCOPE).hasSizeGreaterThan(2);

		DataKeyRotation.Result result = rotation.run("2026-12-14").orElseThrow();

		Map<String, Object> after = activeKeysByScope();
		assertThat(after.keySet()).isEqualTo(before.keySet());
		before.forEach((scope, id) -> {
			if (scope.equals(FieldStateSeal.SCOPE)) {
				// the key of the register seals entries, not values: it is not rotated
				assertThat(after.get(scope)).as(scope).isEqualTo(id);
			}
			else {
				assertThat(after.get(scope)).as(scope).isNotEqualTo(id);
			}
		});
		// Every old key is gone but the queryable one, which stays readable until the finish.
		assertThat(mongo.count(new Query(), "openfle_keys")).isEqualTo(after.size() + 1);
		assertThat(result.scopes()).isEqualTo(before.size() - 2);
		assertThat(result.queryableScopes()).isEqualTo(1);
		assertThat(result.reencrypted()).isEqualTo(2);
		assertThat(result.retired()).isEqualTo(before.size() - 2);
		assertThat(mongo.findById("u1", User.class).getTotpSecret()).isEqualTo("TOTPSECRETBASE32");
		assertThat(mongo.findById("c1", IngestConnection.class).getPassword()).isEqualTo("imap-pw");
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

	private List<Object> keysOf(String scope) {
		return mongo.find(new Query(Criteria.where("scope").is(scope)), Document.class, "openfle_keys").stream()
				.map(key -> key.get("_id")).toList();
	}

	private static DeviceToken device(String id, String token) {
		return DeviceToken.builder().id(id).userId("u1").token(token).platform("android")
				.createdAt(Instant.parse("2026-12-14T10:00:00Z")).build();
	}

	private Map<String, Object> activeKeysByScope() {
		return mongo.find(new Query(Criteria.where("state").is("ACTIVE")), Document.class, "openfle_keys").stream()
				.collect(Collectors.toMap(key -> key.getString("scope"), key -> key.get("_id")));
	}
}
