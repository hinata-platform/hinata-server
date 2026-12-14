package com.ahmadre.hinata.notification;

import com.ahmadre.hinata.common.TestMongo;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The push token is stored encrypted and still found by equality: the same token gives the same stored bytes,
 * so the unique index and every lookup by token keep working. Tokens stored in plaintext by earlier versions are
 * carried over at start.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class DeviceTokenQueryableIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired private MongoTemplate mongo;
	@Autowired private DeviceTokenRepository devices;
	@Autowired private FieldMigrator migrator;

	/** Earlier plaintext tokens go in past the application's client, which refuses plaintext in the field. */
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
		mongo.remove(new Query(), DeviceToken.class);
	}

	@Test
	void token_isStoredEncrypted_andFoundByEquality() {
		devices.save(token("d1", "u1", "fcm-token-one"));

		Object stored = raw("d1").get("token");
		assertThat(stored).isInstanceOf(Binary.class);
		assertThat(((Binary) stored).getType()).isEqualTo(Envelope.BSON_SUBTYPE);
		assertThat(devices.findByToken("fcm-token-one")).map(DeviceToken::getId).contains("d1");
		assertThat(devices.findByToken("fcm-token-other")).isEmpty();
	}

	@Test
	void sameToken_givesSameBytes_soTheUniqueIndexRefusesASecondDocument() {
		devices.save(token("d1", "u1", "fcm-token-one"));

		assertThatThrownBy(() -> devices.save(token("d2", "u2", "fcm-token-one")))
				.isInstanceOf(DuplicateKeyException.class);
	}

	@Test
	void deleteByToken_andTypedUpdateByToken_reachTheEncryptedValue() {
		devices.save(token("d1", "u1", "fcm-token-one"));
		devices.save(token("d2", "u1", "fcm-token-two"));
		Instant expires = Instant.parse("2026-12-15T10:00:00Z");

		mongo.updateFirst(Query.query(Criteria.where("token").is("fcm-token-two")),
				new Update().set("expiresAt", expires), DeviceToken.class);
		devices.deleteByToken("fcm-token-one");

		assertThat(devices.findAll()).extracting(DeviceToken::getId).containsExactly("d2");
		assertThat(devices.findById("d2").orElseThrow().getExpiresAt()).isEqualTo(expires);
	}

	@Test
	void pagedSearchOverSeveralTokens_returnsEveryMatchOnce() {
		for (int i = 1; i <= 5; i++) {
			devices.save(token("d" + i, "u1", "fcm-token-" + i));
		}
		Query query = Query.query(Criteria.where("token").in("fcm-token-1", "fcm-token-2", "fcm-token-4", "fcm-token-5"))
				.with(Sort.by("_id"));

		List<String> first = mongo.find(Query.of(query).with(PageRequest.of(0, 2)), DeviceToken.class).stream()
				.map(DeviceToken::getId).toList();
		List<String> second = mongo.find(Query.of(query).with(PageRequest.of(1, 2)), DeviceToken.class).stream()
				.map(DeviceToken::getId).toList();

		assertThat(first).containsExactly("d1", "d2");
		assertThat(second).containsExactly("d4", "d5");
		assertThat(mongo.count(Query.of(query).limit(0).skip(0), DeviceToken.class)).isEqualTo(4);
	}

	@Test
	void plaintextTokenFromAnEarlierVersion_isCarriedOver_andFoundAfterwards() {
		earlier.insert(new Document("_id", "d1").append("userId", "u1").append("token", "fcm-plain")
				.append("platform", "android"), "device_tokens");

		MigrationReport report = migrator.run();

		assertThat(report.byField().get("deviceToken.token").converted()).isEqualTo(1);
		assertThat(report.byField().get("deviceToken.token").failed()).isZero();
		assertThat(raw("d1").get("token")).isInstanceOf(Binary.class);
		assertThat(devices.findByToken("fcm-plain")).map(DeviceToken::getUserId).contains("u1");
	}

	private Document raw(String id) {
		return earlier.findById(id, Document.class, "device_tokens");
	}

	private static DeviceToken token(String id, String userId, String token) {
		return DeviceToken.builder().id(id).userId(userId).token(token).platform("android")
				.createdAt(Instant.parse("2026-12-14T10:00:00Z")).build();
	}
}
