package com.ahmadre.hinata.crypto;

import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.mailingest.IngestConnection;
import com.ahmadre.hinata.notification.DeviceToken;
import com.ahmadre.hinata.notification.DeviceTokenRepository;
import com.ahmadre.hinata.user.User;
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
 * The key of the queryable fields is replaced in two steps: the rotation begins it, and the scheduled finish
 * completes it once OpenFLE allows it. In between the push token reads but neither writes nor searches.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false",
		// The shortest wait OpenFLE allows between beginning and finishing a queryable key change: one second plus 60
		"openfle.key-cache-ttl=PT1S"
})
@Testcontainers(disabledWithoutDocker = true)
class QueryableKeyChangeIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private DataKeyRotation rotation;
	@Autowired private DeviceTokenRepository devices;

	private static final String QUERYABLE = "default/det";

	@Test
	void run_beginsReplacingTheQueryableKey_andTheFinishCompletesItOnceEveryInstanceHasSeenIt() throws Exception {
		devices.save(device("d1", "fcm-token-one"));
		Object oldQueryableKey = activeKeysByScope().get(QUERYABLE);
		Object storedBefore = storedToken("d1");

		DataKeyRotation.Result result = rotation.run("2026-12-14").orElseThrow();

		assertThat(result.queryableScopes()).isEqualTo(1);
		// No value moves to the new key before the finish: an instance that has not seen it yet still finds them all.
		assertThat(storedToken("d1")).isEqualTo(storedBefore);
		assertThat(keysOf(QUERYABLE)).hasSize(2);
		// While two keys exist, the token reads but neither writes nor searches.
		assertThat(devices.findById("d1").orElseThrow().getToken()).isEqualTo("fcm-token-one");
		assertThatThrownBy(() -> devices.save(device("d2", "fcm-token-two")))
				.isInstanceOf(KeyChangeInProgressException.class);
		assertThat(rotation.finishPendingQueryableRekeys()).as("too early").isEmpty();

		List<String> finished = List.of();
		for (int i = 0; i < 90 && finished.isEmpty(); i++) {
			Thread.sleep(1_000);
			finished = rotation.finishPendingQueryableRekeys();
		}

		assertThat(finished).containsExactly("default");
		assertThat(storedToken("d1")).isNotEqualTo(storedBefore);
		assertThat(keysOf(QUERYABLE)).hasSize(1).doesNotContain(oldQueryableKey);
		assertThat(rotation.finishPendingQueryableRekeys()).as("nothing left").isEmpty();
		assertThat(devices.findByToken("fcm-token-one")).map(DeviceToken::getId).contains("d1");
		devices.save(device("d2", "fcm-token-two"));
		assertThat(devices.findByToken("fcm-token-two")).isPresent();
	}

	private Object storedToken(String id) {
		return mongo.findById(id, Document.class, "device_tokens").get("token");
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
