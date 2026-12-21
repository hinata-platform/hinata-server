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
 * A label rotates once; a later label rotates again, but does not begin a second key change of the queryable fields
 * while the first one is still under way.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class DataKeyRotationLabelIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private DataKeyRotation rotation;
	@Autowired private DeviceTokenRepository devices;

	private static final String QUERYABLE = "default/det";

	@Test
	void run_withALabelThatRanBefore_changesNothing() {
		mongo.save(User.builder().id("u1").username("ada").email("ada@example.org").displayName("Ada")
				.totpSecret("TOTPSECRETBASE32").build());
		assertThat(rotation.run("once")).isPresent();
		Map<String, Object> afterFirst = activeKeysByScope();

		assertThat(rotation.run("once")).isEmpty();

		assertThat(activeKeysByScope()).isEqualTo(afterFirst);
		DataKeyRotation.Result twice = rotation.run("twice").orElseThrow();
		Map<String, Object> afterTwice = activeKeysByScope();
		afterFirst.forEach((scope, id) -> {
			if (!scope.equals(QUERYABLE) && !scope.equals(FieldStateSeal.SCOPE)) {
				assertThat(afterTwice.get(scope)).as(scope).isNotEqualTo(id);
			}
		});
		// The queryable key is still being replaced from the first label: not begun a second time.
		assertThat(twice.queryableScopes()).isZero();
		assertThat(afterTwice.get(QUERYABLE)).isEqualTo(afterFirst.get(QUERYABLE));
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
